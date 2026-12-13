package com.github.laplusijns;

import org.jspecify.annotations.NonNull;

public record InvoiceScanResult(
        @NonNull String invoiceNumber, @NonNull String invoiceDate, @NonNull InvoiceResult result) {}
