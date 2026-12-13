package com.github.laplusijns;

import com.google.zxing.Binarizer;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.NotFoundException;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.qrcode.QRCodeMultiReader;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class InvoiceQrCodeReader {

    private static final Logger log = LoggerFactory.getLogger(InvoiceQrCodeReader.class);
    private static final Pattern INVOICE_NUMBER_PREFIX = Pattern.compile("^\\s*([A-Z]{2})-?([0-9]{8})");
    private static final Pattern ISSUE_DATE = Pattern.compile("((?:19|20)\\d{2}|(?!19|20)\\d{3})(\\d{2})(\\d{2})");
    private static final int SCAN_SIZE = 800;
    private static final double[] UPSCALE_FACTORS = {1.5, 2};
    private static final Map<DecodeHintType, Object> DECODE_HINTS = Map.of(DecodeHintType.TRY_HARDER, true);

    record Scan(List<String> numbers, Optional<InvoiceOcrResult> invoice) {}

    List<String> readInvoiceNumbers(final byte[] imageBytes) {
        return scan(imageBytes).numbers();
    }

    Scan scan(final byte[] imageBytes) {
        final var payloads = new LinkedHashSet<String>();
        try (var input = new ByteArrayInputStream(imageBytes)) {
            final BufferedImage image = ImageIO.read(input);
            if (image != null) {
                final int size = Math.max(image.getWidth(), image.getHeight());
                if (size > SCAN_SIZE) {
                    // Large, slightly blurred photos can lose finder patterns under local thresholding.
                    decode(resize(image, (double) SCAN_SIZE / size), payloads);
                }
                if (payloads.size() < 2) {
                    decode(image, payloads);
                }
                if (size <= SCAN_SIZE && payloads.stream().noneMatch(InvoiceQrCodeReader::hasInvoicePeriod)) {
                    for (final double scale : UPSCALE_FACTORS) {
                        decode(resize(image, scale), payloads);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log.warn("unable to scan invoice QR codes", e);
        }

        final var numbers = new LinkedHashSet<String>();
        final var invoices = new LinkedHashSet<InvoiceOcrResult>();
        for (final String payload : payloads) {
            parse(payload).ifPresent(code -> {
                numbers.add(code.number());
                code.invoice().ifPresent(invoices::add);
            });
        }
        return new Scan(List.copyOf(numbers), invoices.size() == 1 ? Optional.of(invoices.getFirst()) : Optional.empty());
    }

    private static boolean hasInvoicePeriod(final String payload) {
        return parse(payload).flatMap(QrData::period).isPresent();
    }

    private BufferedImage resize(final BufferedImage image, final double scale) {
        final int width = Math.max(1, (int) (image.getWidth() * scale));
        final int height = Math.max(1, (int) (image.getHeight() * scale));
        final var resized = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        final var graphics = resized.createGraphics();
        try {
            graphics.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    scale > 1 ? RenderingHints.VALUE_INTERPOLATION_BICUBIC : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(image, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return resized;
    }

    private void decode(final BufferedImage image, final Set<String> payloads) {
        final int width = image.getWidth();
        final int height = image.getHeight();
        final int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        final var source = new RGBLuminanceSource(width, height, pixels);
        decodeMultiple(new GlobalHistogramBinarizer(source), payloads);
        decodeMultiple(new HybridBinarizer(source), payloads);
    }

    private void decodeMultiple(final Binarizer binarizer, final Set<String> payloads) {
        try {
            final Result[] codes = new QRCodeMultiReader().decodeMultiple(new BinaryBitmap(binarizer), DECODE_HINTS);
            for (final Result code : codes) {
                payloads.add(code.getText());
            }
        } catch (NotFoundException ignored) {
            // Keep any codes found by the other passes.
        }
    }

    static Optional<String> extractInvoiceNumber(final String qrText) {
        return parse(qrText).map(QrData::number);
    }

    static Optional<InvoiceOcrResult> extractInvoice(final String qrText) {
        return parse(qrText).flatMap(QrData::invoice);
    }

    private record QrData(String number, Optional<String> period) {
        Optional<InvoiceOcrResult> invoice() {
            return period.map(value -> new InvoiceOcrResult(number, value));
        }
    }

    private static Optional<QrData> parse(final String qrText) {
        if (qrText == null || qrText.isBlank()) {
            return Optional.empty();
        }
        final String normalized = Normalizer.normalize(qrText, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
        final Matcher number = INVOICE_NUMBER_PREFIX.matcher(normalized);
        if (!number.find()) {
            return Optional.empty();
        }
        final String formatted = number.group(1) + "-" + number.group(2);
        final Matcher date = ISSUE_DATE.matcher(normalized).region(number.end(), normalized.length());
        final Optional<String> period = date.lookingAt()
                ? InvoiceTextExtractor.periodFromDate(date.group(1), date.group(2), date.group(3))
                : Optional.empty();
        return Optional.of(new QrData(formatted, period));
    }
}
