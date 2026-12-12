package com.github.laplusijns;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
class InvoiceTextExtractor {

    private static final Pattern INVOICE_NUMBER = Pattern.compile(
            "(?<![A-Z0-9])([A-Z]{2})\\s*[-‐‑‒–—]?\\s*((?:\\d\\s*){7}\\d)(?![A-Z0-9])");
    private static final Pattern PERIOD = Pattern.compile(
            "(?<!\\d)(\\d{2,3})\\s*年\\s*(\\d{1,2})\\s*[-~～至到]\\s*(\\d{1,2})\\s*月");
    private static final Pattern CHINESE_DATE =
            Pattern.compile("(?<!\\d)(\\d{2,4})\\s*年\\s*(\\d{1,2})\\s*月(?:\\s*(\\d{1,2})\\s*日)?");
    private static final Pattern NUMERIC_DATE = Pattern.compile(
            "(?<!\\d)(\\d{3,4})\\s*[/.-]\\s*(\\d{1,2})\\s*[/.-]\\s*(\\d{1,2})(?!\\d)");

    Optional<InvoiceOcrResult> extract(final List<String> recognizedTexts) {
        final String text = Normalizer.normalize(
                        recognizedTexts.stream()
                                .filter(value -> value != null && !value.isBlank())
                                .collect(Collectors.joining("\n")),
                        Normalizer.Form.NFKC)
                .toUpperCase(Locale.ROOT);

        final Optional<String> invoiceNumber = findInvoiceNumber(text);
        final Optional<String> invoicePeriod = findInvoicePeriod(text);
        if (invoiceNumber.isEmpty() || invoicePeriod.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new InvoiceOcrResult(invoiceNumber.get(), invoicePeriod.get()));
    }

    private Optional<String> findInvoiceNumber(final String text) {
        final Matcher matcher = INVOICE_NUMBER.matcher(text);
        if (!matcher.find()) {
            return Optional.empty();
        }
        return Optional.of(matcher.group(1) + "-" + matcher.group(2).replaceAll("\\s+", ""));
    }

    static Optional<String> findInvoicePeriod(final String text) {
        final Matcher periodMatcher = PERIOD.matcher(text);
        while (periodMatcher.find()) {
            final int year = Integer.parseInt(periodMatcher.group(1));
            final int startMonth = Integer.parseInt(periodMatcher.group(2));
            final int endMonth = Integer.parseInt(periodMatcher.group(3));
            if (isValidYear(year) && startMonth >= 1 && startMonth <= 11 && startMonth % 2 == 1
                    && endMonth == startMonth + 1) {
                return Optional.of(formatPeriod(year, startMonth));
            }
        }

        final Optional<String> chineseDatePeriod = findPeriodFromDate(CHINESE_DATE.matcher(text));
        if (chineseDatePeriod.isPresent()) {
            return chineseDatePeriod;
        }
        return findPeriodFromDate(NUMERIC_DATE.matcher(text));
    }

    private static Optional<String> findPeriodFromDate(final Matcher matcher) {
        while (matcher.find()) {
            final var period = periodFromDate(matcher.group(1), matcher.group(2), matcher.group(3));
            if (period.isPresent()) {
                return period;
            }
        }
        return Optional.empty();
    }

    static Optional<String> periodFromDate(final String yearText, final String monthText, final String dayText) {
        final int year = Integer.parseInt(yearText);
        final int rocYear = yearText.length() == 4 ? year - 1911 : year;
        if (!isValidYear(rocYear)) {
            return Optional.empty();
        }
        final int month = Integer.parseInt(monthText);
        try {
            LocalDate.of(rocYear + 1911, month, dayText == null ? 1 : Integer.parseInt(dayText));
        } catch (DateTimeException e) {
            return Optional.empty();
        }
        return Optional.of(formatPeriod(rocYear, month % 2 == 0 ? month - 1 : month));
    }

    private static boolean isValidYear(final int year) {
        return year > 0 && year <= 999;
    }

    private static String formatPeriod(final int year, final int startMonth) {
        return "%d年%02d-%02d月".formatted(year, startMonth, startMonth + 1);
    }
}
