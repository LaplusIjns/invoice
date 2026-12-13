package com.github.laplusijns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.client.ResourceAccessException;

class ProcessServiceTest {

    private static final String SESSION = "queue-test";
    private static final String PERIOD = "115年05-06月";

    @Test
    void liveScanChecksOnlyTheInvoiceMainCodeWithoutSavingIt() {
        final var prizes = mock(InvoiceService.class);
        when(prizes.checkInvoice(PERIOD, "12345678")).thenReturn(InvoiceResult.SIXTH_PRIZE);
        final var userCache = mock(UserCache.class);
        final var service = new ProcessService(
                mock(ChatClient.class), prizes, new ImageCache(), new InvoiceChannels(), userCache,
                mock(PaddleXOcrClient.class), new InvoiceQrCodeReader());
        try {
            assertThat(service.checkScannedInvoice("**AB123456781150501:商品明細")).isNull();
            assertThat(service.checkScannedInvoice("AB123456781150531")).isEqualTo(
                    new InvoiceScanResult("AB-12345678", PERIOD, InvoiceResult.SIXTH_PRIZE));
            assertThat(service.checkScannedInvoice("AB1234567820260531")).isEqualTo(
                    new InvoiceScanResult("AB-12345678", PERIOD, InvoiceResult.SIXTH_PRIZE));
            assertThat(service.checkScannedInvoice("AB123456781150532")).isNull();
            verify(prizes, times(2)).checkInvoice(PERIOD, "12345678");
            verifyNoMoreInteractions(prizes, userCache);
        } finally {
            service.stopWorkers();
        }
    }

    @Test
    void clearingInvoicesRemovesSessionImagesAndDiscardsPendingRecognition() throws Exception {
        final byte[] runningImage = png(1);
        final byte[] queuedImage = png(2);
        final byte[] otherImage = png(3);
        final var qrStarted = new CountDownLatch(1);
        final var releaseQr = new CountDownLatch(1);
        final var qr = mock(InvoiceQrCodeReader.class);
        final var recognized = new InvoiceQrCodeReader.Scan(
                List.of("AT-00000001"), Optional.of(new InvoiceOcrResult("AT-00000001", PERIOD)));
        when(qr.scan(any(byte[].class))).thenReturn(recognized);
        when(qr.scan(aryEq(runningImage))).thenAnswer(_ -> {
            qrStarted.countDown();
            assertThat(releaseQr.await(10, TimeUnit.SECONDS)).isTrue();
            return recognized;
        });
        final var prizes = mock(InvoiceService.class);
        when(prizes.checkInvoice(any(), any())).thenReturn(InvoiceResult.NO_PRIZE);
        final var images = new ImageCache();
        final var service = new ProcessService(
                mock(ChatClient.class), prizes, images, new InvoiceChannels(), new UserCache(),
                mock(PaddleXOcrClient.class), qr);
        final var snapshot = new AtomicReference<List<InvoiceDTO>>();
        final var subscription = service.invoiceSubscription(SESSION).subscribe(snapshot::set);
        final String otherSession = "other-session";
        try {
            service.process("data:image/png;base64," + Base64.getEncoder().encodeToString(otherImage), otherSession);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(service.data(otherSession).getFirst().processingStatus())
                        .isEqualTo(InvoiceProcessingStatus.PENDING_CONFIRMATION);
            });
            final String otherImageId = service.data(otherSession).getFirst().imageUrl();
            service.process2(PERIOD, "AT-00000002", SESSION);
            upload(service, runningImage);
            assertThat(qrStarted.await(5, TimeUnit.SECONDS)).isTrue();
            upload(service, queuedImage);
            final String runningImageId = service.data(SESSION).get(1).imageUrl();
            final String queuedImageId = service.data(SESSION).get(2).imageUrl();
            assertThat(images.get(runningImageId)).isNotNull();
            assertThat(images.getThumbnail(runningImageId)).isNotNull();

            service.clearInvoices(SESSION);
            service.clearInvoices(SESSION);

            assertThat(snapshot.get()).isEmpty();
            assertThat(service.data(SESSION)).isEmpty();
            assertThat(images.get(runningImageId)).isNull();
            assertThat(images.getThumbnail(runningImageId)).isNull();
            assertThat(service.data(otherSession)).hasSize(1);
            assertThat(images.get(otherImageId)).isNotNull();

            releaseQr.countDown();
            upload(service, otherImage);
            assertCompleted(service, 0, "AT-00000001", InvoiceRecognitionSource.QR_CODE);
            assertThat(service.data(SESSION)).hasSize(1);
            assertThat(images.get(queuedImageId)).isNull();
            assertThat(images.getThumbnail(queuedImageId)).isNull();
            verify(qr, never()).scan(aryEq(queuedImage));
        } finally {
            releaseQr.countDown();
            subscription.dispose();
            service.stopWorkers();
        }
    }

    @Test
    void slowOcrDoesNotBlockQrAndSlowAiDoesNotBlockOcrOrQr() throws Exception {
        final byte[] ocrImage = png(1);
        final byte[] qrImage = png(2);
        final byte[] aiImage = png(3);
        final var qr = mock(InvoiceQrCodeReader.class);
        when(qr.scan(any(byte[].class))).thenReturn(new InvoiceQrCodeReader.Scan(List.of(), Optional.empty()));
        when(qr.scan(aryEq(qrImage))).thenReturn(new InvoiceQrCodeReader.Scan(
                List.of("AT-00000002"), Optional.of(new InvoiceOcrResult("AT-00000002", PERIOD))));

        final var paddle = mock(PaddleXOcrClient.class);
        final var ocrStarted = new CountDownLatch(1);
        final var releaseOcr = new CountDownLatch(1);
        when(paddle.recognize(aryEq(ocrImage))).thenAnswer(_ -> {
            ocrStarted.countDown();
            assertThat(releaseOcr.await(10, TimeUnit.SECONDS)).isTrue();
            return Optional.of(new InvoiceOcrResult("AT-00000001", PERIOD));
        });
        when(paddle.recognize(aryEq(aiImage))).thenThrow(new ResourceAccessException("PaddleX unavailable"));

        final var chat = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        final var aiStarted = new CountDownLatch(1);
        final var releaseAi = new CountDownLatch(1);
        when(chat.prompt(any(Prompt.class)).call().entity(ProcessService.Invoice.class)).thenAnswer(_ -> {
            aiStarted.countDown();
            assertThat(releaseAi.await(10, TimeUnit.SECONDS)).isTrue();
            return new ProcessService.Invoice("AT-00000003", PERIOD);
        });

        final var prizes = mock(InvoiceService.class);
        when(prizes.checkInvoice(any(), any())).thenReturn(InvoiceResult.NO_PRIZE);
        final var service = new ProcessService(
                chat, prizes, new ImageCache(), new InvoiceChannels(), new UserCache(), paddle, qr);
        try {
            upload(service, ocrImage);
            assertThat(ocrStarted.await(5, TimeUnit.SECONDS)).isTrue();
            upload(service, qrImage);
            assertCompleted(service, 1, "AT-00000002", InvoiceRecognitionSource.QR_CODE);
            assertThat(service.data(SESSION).getFirst().processingStatus()).isEqualTo(InvoiceProcessingStatus.RECOGNIZING);
            verify(paddle, never()).recognize(aryEq(qrImage));

            releaseOcr.countDown();
            assertCompleted(service, 0, "AT-00000001", InvoiceRecognitionSource.OCR);
            upload(service, aiImage);
            assertThat(aiStarted.await(5, TimeUnit.SECONDS)).isTrue();
            verify(paddle).recognize(aryEq(aiImage));
            final String activeAiKey = service.data(SESSION).get(2).key();
            assertThat(service.reprocess(activeAiKey, SESSION)).isFalse();

            final InvoiceDTO original = service.data(SESSION).getFirst();
            assertThat(service.reprocess(original.key(), SESSION)).isTrue();
            assertCompleted(service, 0, "AT-00000001", InvoiceRecognitionSource.OCR);
            assertThat(service.data(SESSION).getFirst().key()).isEqualTo(original.key());
            assertThat(service.data(SESSION).getFirst().imageUrl()).isEqualTo(original.imageUrl());
            upload(service, qrImage);
            assertCompleted(service, 3, "AT-00000002", InvoiceRecognitionSource.QR_CODE);
            assertThat(service.data(SESSION).get(2).processingStatus()).isEqualTo(InvoiceProcessingStatus.RECOGNIZING);

            releaseAi.countDown();
            assertCompleted(service, 2, "AT-00000003", InvoiceRecognitionSource.AI);
        } finally {
            releaseOcr.countDown();
            releaseAi.countDown();
            service.stopWorkers();
        }
    }

    private static void upload(final ProcessService service, final byte[] image) {
        service.process("data:image/png;base64," + Base64.getEncoder().encodeToString(image), SESSION);
    }

    private static void assertCompleted(
            final ProcessService service, final int index, final String number, final InvoiceRecognitionSource source) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            final InvoiceDTO invoice = service.data(SESSION).get(index);
            assertThat(invoice.processingStatus()).isEqualTo(InvoiceProcessingStatus.PENDING_CONFIRMATION);
            assertThat(invoice.recognitionSource()).isEqualTo(source);
            assertThat(invoice.invoiceNumber()).isEqualTo(number);
            assertThat(invoice.invoiceDate()).isEqualTo(PERIOD);
        });
    }

    private static byte[] png(final int color) throws IOException {
        final var image = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, color);
        try (var output = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", output);
            return output.toByteArray();
        }
    }
}
