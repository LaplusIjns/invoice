package com.github.laplusijns;

import java.io.Serializable;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

public record InvoiceDTO(
        @NonNull String key,
        @NonNull String invoiceNumber,
        @NonNull String invoiceDate,
        @Nullable InvoiceRecognitionSource recognitionSource,
        @NonNull InvoiceResult result,
        @NonNull String imageUrl,
        @NonNull InvoiceProcessingStatus processingStatus)
        implements Serializable {}
