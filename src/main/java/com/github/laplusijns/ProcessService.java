package com.github.laplusijns;

import com.vaadin.flow.component.dependency.NpmPackage;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinServletRequest;
import com.vaadin.flow.server.auth.AnonymousAllowed;
import com.vaadin.hilla.Endpoint;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLConnection;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks.EmitResult;

@Endpoint
@AnonymousAllowed
@NpmPackage(value = "zxing-wasm", version = "3.1.9")
public class ProcessService {

    private final ChatClient chatClient;
    private final InvoiceService invoiceService;
    private final ImageCache imageCache;
    private final InvoiceChannels invoiceChannels;
    private final PaddleXOcrClient paddleXOcrClient;
    private final InvoiceQrCodeReader invoiceQrCodeReader;
    private final UserCache userCache;
    private final ExecutorService qrQueue = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("invoice-qr").factory());
    private final ExecutorService ocrQueue = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("invoice-ocr").factory());
    private final ExecutorService aiQueue = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("invoice-ai").factory());

    private static final String AI_PROMPT = """
			你是一個專業的 OCR 與台灣發票分析 AI。
			任務：分析我提供的台灣發票圖片，準確抽取以下資訊：
			發票號碼（invoiceNumber）
			格式：兩個英文大寫字母 + 減號 + 八位數字，例如 "AB-11223344"
			發票日期（invoiceDate）
			格式：台灣民國年 + 月份區間，例如 "114年05-06月"
			請以 JSON 格式回傳結果，結構如下：
			{
			  "invoiceNumber": "抽取到的發票號碼",
			  "invoiceDate": "抽取到的發票日期"
			}
			注意事項：
			只輸出 JSON，不要額外文字。
			日期必須保持台灣民國年 + 月份區間格式。
			發票號碼必須符合兩個英文大寫字母 + 減號 + 八位數字。
			如果找不到對應欄位，請填 "N/A"。
			如果 AI 偵測到的號碼格式不正確，也請填 "N/A"。
			""";

    private static final Logger log = LoggerFactory.getLogger(ProcessService.class);

    static final String NA = "N/A";

    @NonNull
    public String jsessionId() {
        return currentSessionId();
    }

    @NonNull
    private String currentSessionId() {
        final VaadinServletRequest vaadinRequest = (VaadinServletRequest) VaadinService.getCurrentRequest();
        final HttpServletRequest request = vaadinRequest.getHttpServletRequest();
        final HttpSession vaadinSession = request.getSession();
        return vaadinSession.getId();
    }

    @NonNull
    public Flux<@NonNull List<@NonNull InvoiceDTO>> invoiceSubscription(@NonNull final String jsessionid) {
        return invoiceChannels.changes(jsessionid).map(_ -> data(jsessionid));
    }

    public ProcessService(
            final ChatClient chatClient,
            final InvoiceService invoiceService,
            final ImageCache imageCache,
            final InvoiceChannels invoiceChannels,
            final UserCache userCache,
            final PaddleXOcrClient paddleXOcrClient,
            final InvoiceQrCodeReader invoiceQrCodeReader) {
        super();
        this.chatClient = chatClient;
        this.invoiceService = invoiceService;
        this.imageCache = imageCache;
        this.invoiceChannels = invoiceChannels;
        this.userCache = userCache;
        this.paddleXOcrClient = paddleXOcrClient;
        this.invoiceQrCodeReader = invoiceQrCodeReader;
    }

    @PreDestroy
    void stopWorkers() {
        qrQueue.shutdownNow();
        ocrQueue.shutdownNow();
        aiQueue.shutdownNow();
    }

    public @NonNull List<@NonNull InvoiceDTO> data(@NonNull final String jsessionid) {
        final var result = userCache.get(jsessionid);
        if (result != null) {
            return List.copyOf(result.getData());
        }
        return List.of();
    }

    public @NonNull List<@NonNull String> invoicePeriods() {
        return invoiceService.invoicePeriods();
    }

    public @Nullable InvoiceScanResult checkScannedInvoice(@NonNull final String qrText) {
        return InvoiceQrCodeReader.extractInvoice(qrText)
                .map(invoice -> new InvoiceScanResult(
                        invoice.invoiceNumber(),
                        invoice.invoiceDate(),
                        checkInvoiceResult(invoice.invoiceNumber(), invoice.invoiceDate())))
                .orElse(null);
    }

    public void process2(
            @NonNull final String periodKey, @NonNull final String invoiceNum, @NonNull final String jsessionId) {
        invoiceChannels.createChannel(jsessionId);
        final List<InvoiceDTO> data = userCache.getOrCreate(jsessionId).getData();
        final Invoice invoice = new Invoice(invoiceNum, periodKey);

        final InvoiceResult result = invoiceService.checkInvoice(invoice.invoiceDate, invoice.invoiceNumber);
        final String key = UUID.randomUUID().toString();

        final InvoiceDTO invoiceDTO =
                new InvoiceDTO(
                        key,
                        invoice.invoiceNumber,
                        invoice.invoiceDate,
                        InvoiceRecognitionSource.MANUAL,
                        result,
                        "",
                        InvoiceProcessingStatus.PENDING_CONFIRMATION);
        data.add(invoiceDTO);
        log.info("{}", jsessionId);
        final EmitResult emitResult = invoiceChannels.invoiceChanged(jsessionId);
        log.info("emitResult {}", emitResult);
    }

    public void process(@NonNull final String base64Image, @NonNull final String jsessionId) {
        invoiceChannels.createChannel(jsessionId);
        final List<InvoiceDTO> data = userCache.getOrCreate(jsessionId).getData();
        final var job = new RecognitionJob(data, jsessionId, UUID.randomUUID().toString(), UUID.randomUUID().toString());
        data.add(new InvoiceDTO(
                job.key, "", "", null, InvoiceResult.PROGRESS, job.imageId, InvoiceProcessingStatus.QUEUED));
        publishChange(job);

        submit(qrQueue, job, () -> {
            if (updateInvoiceStatus(job, InvoiceProcessingStatus.RECOGNIZING)) {
                prepareAndScan(job, base64Image);
            }
        });
    }

    private void prepareAndScan(final RecognitionJob job, final String base64Image) {
        final String[] parts = base64Image.split(";base64,", 2);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Invalid invoice image data URL");
        }
        final byte[] imageBytes = Base64.getDecoder().decode(parts[1]);
        final MimeType mimeType = MimeTypeUtils.parseMimeType(parts[0].replace("data:", ""));
        byte[] thumbnail = new byte[0];
        try {
            thumbnail = resizePng(imageBytes, 300);
        } catch (IOException e) {
            log.warn("unable to generate thumbnail for invoice {}", job.key, e);
        }
        synchronized (job.data) {
            if (findInvoiceIndex(job.data, job.key) < 0) {
                return;
            }
            imageCache.put(job.imageId, imageBytes);
            imageCache.putThumbnail(job.imageId, thumbnail);
        }
        scanQr(job, imageBytes, mimeType);
    }

    public boolean reprocess(@NonNull final String key) {
        return reprocess(key, currentSessionId());
    }

    boolean reprocess(final String key, final String jsessionId) {
        final UserData userData = userCache.get(jsessionId);
        if (userData == null) {
            return false;
        }

        final List<InvoiceDTO> data = userData.getData();
        final RecognitionJob job;
        final byte[] imageBytes;
        synchronized (data) {
            final int index = findInvoiceIndex(data, key);
            if (index < 0) {
                return false;
            }
            final InvoiceDTO existing = data.get(index);
            if (existing.processingStatus() == InvoiceProcessingStatus.QUEUED
                    || existing.processingStatus() == InvoiceProcessingStatus.RECOGNIZING) {
                return false;
            }
            imageBytes = imageCache.get(existing.imageUrl());
            if (imageBytes == null) {
                return false;
            }
            job = new RecognitionJob(data, jsessionId, key, existing.imageUrl());
            data.set(index, withStatus(existing, InvoiceProcessingStatus.QUEUED));
        }
        publishChange(job);

        return submit(qrQueue, job, () -> {
            if (updateInvoiceStatus(job, InvoiceProcessingStatus.RECOGNIZING)) {
                scanQr(job, imageBytes, detectMimeType(imageBytes));
            }
        });
    }

    private boolean submit(final ExecutorService queue, final RecognitionJob job, final Runnable stage) {
        try {
            queue.execute(() -> {
                try {
                    synchronized (job.data) {
                        if (findInvoiceIndex(job.data, job.key) < 0) {
                            return;
                        }
                    }
                    stage.run();
                } catch (RuntimeException e) {
                    log.error("invoice {} failed in {}", job.key, Thread.currentThread().getName(), e);
                    updateInvoiceStatus(job, InvoiceProcessingStatus.FAILED);
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            log.warn("recognition queue rejected invoice {}", job.key, e);
            updateInvoiceStatus(job, InvoiceProcessingStatus.FAILED);
            return false;
        }
    }

    private void scanQr(final RecognitionJob job, final byte[] imageBytes, final MimeType mimeType) {
        final var qr = invoiceQrCodeReader.scan(imageBytes).invoice();
        if (qr.isPresent()) {
            completeRecognition(job, qr.get(), InvoiceRecognitionSource.QR_CODE);
        } else {
            submit(ocrQueue, job, () -> runPaddleOcr(job, imageBytes, mimeType));
        }
    }

    private void runPaddleOcr(final RecognitionJob job, final byte[] imageBytes, final MimeType mimeType) {
        final long started = System.nanoTime();
        log.info("invoice {} calling PaddleX OCR", job.key);
        final Optional<InvoiceOcrResult> result;
        try {
            result = paddleXOcrClient.recognize(imageBytes);
        } catch (RuntimeException e) {
            log.warn("invoice {} PaddleX OCR request failed after {} ms; using AI fallback: {}",
                    job.key, elapsedMillis(started), e.getMessage());
            submit(aiQueue, job, () -> runAi(job, imageBytes, mimeType));
            return;
        }
        if (result.isPresent()) {
            log.info("invoice {} completed PaddleX OCR after {} ms", job.key, elapsedMillis(started));
            completeRecognition(job, result.get(), InvoiceRecognitionSource.OCR);
        } else {
            log.warn("invoice {} PaddleX OCR returned incomplete invoice data after {} ms; using AI fallback",
                    job.key, elapsedMillis(started));
            submit(aiQueue, job, () -> runAi(job, imageBytes, mimeType));
        }
    }

    private void runAi(final RecognitionJob job, final byte[] imageBytes, final MimeType mimeType) {
        log.info("invoice {} calling AI fallback", job.key);
        final Resource resource = new ByteArrayResource(imageBytes);
        final UserMessage.Builder builder = UserMessage.builder().text(AI_PROMPT);
        builder.media(new Media(mimeType, resource));
        final Invoice result = chatClient.prompt(new Prompt(builder.build())).call().entity(Invoice.class);
        final Invoice invoice = result == null ? new Invoice() : result;
        final boolean complete = invoice.invoiceNumber.matches("[A-Z]{2}-[0-9]{8}") && !NA.equals(invoice.invoiceDate);
        completeRecognition(job, invoice, complete ? InvoiceRecognitionSource.AI : null);
    }

    private void completeRecognition(
            final RecognitionJob job, final InvoiceOcrResult result, final InvoiceRecognitionSource source) {
        completeRecognition(job, new Invoice(result.invoiceNumber(), result.invoiceDate()), source);
    }

    private void completeRecognition(
            final RecognitionJob job, final Invoice invoice, @Nullable final InvoiceRecognitionSource source) {
        final InvoiceResult result = checkInvoiceResult(invoice.invoiceNumber, invoice.invoiceDate);
        synchronized (job.data) {
            final int index = findInvoiceIndex(job.data, job.key);
            if (index < 0) {
                return;
            }
            job.data.set(index, new InvoiceDTO(
                    job.key, invoice.invoiceNumber, invoice.invoiceDate, source, result, job.imageId,
                    InvoiceProcessingStatus.PENDING_CONFIRMATION));
        }
        publishChange(job);
    }

    private boolean updateInvoiceStatus(final RecognitionJob job, final InvoiceProcessingStatus status) {
        synchronized (job.data) {
            final int index = findInvoiceIndex(job.data, job.key);
            if (index < 0) {
                return false;
            }
            job.data.set(index, withStatus(job.data.get(index), status));
        }
        publishChange(job);
        return true;
    }

    private static InvoiceDTO withStatus(final InvoiceDTO existing, final InvoiceProcessingStatus status) {
        return new InvoiceDTO(
                existing.key(), existing.invoiceNumber(), existing.invoiceDate(), null,
                status == InvoiceProcessingStatus.FAILED ? InvoiceResult.ERROR_RECOGNITION : existing.result(),
                existing.imageUrl(), status);
    }

    private static int findInvoiceIndex(final List<InvoiceDTO> data, final String key) {
        for (int index = 0; index < data.size(); index++) {
            if (data.get(index).key().equals(key)) {
                return index;
            }
        }
        return -1;
    }

    private void publishChange(final RecognitionJob job) {
        invoiceChannels.invoiceChanged(job.sessionId);
    }

    private static long elapsedMillis(final long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private record RecognitionJob(List<InvoiceDTO> data, String sessionId, String key, String imageId) {}

    private InvoiceResult checkInvoiceResult(final String invoiceNumber, final String invoiceDate) {
        final int separatorIndex = invoiceNumber.indexOf('-');
        final String invoiceDigits = separatorIndex >= 0 ? invoiceNumber.substring(separatorIndex + 1) : "";
        return invoiceService.checkInvoice(invoiceDate, invoiceDigits);
    }

    private MimeType detectMimeType(final byte[] imageBytes) {
        try (var input = new ByteArrayInputStream(imageBytes)) {
            final String detectedMimeType = URLConnection.guessContentTypeFromStream(input);
            if (detectedMimeType != null) {
                return MimeTypeUtils.parseMimeType(detectedMimeType);
            }
        } catch (IOException e) {
            log.warn("unable to detect cached invoice image type", e);
        }
        return MimeTypeUtils.parseMimeType("image/png");
    }

    public void deleteInvoice(final String key) {
        final String id = currentSessionId();
        final var user = userCache.get(id);
        if (user == null) {
            return;
        }
        if (user.getData().removeIf(invoice -> {
            if (!invoice.key().equals(key)) {
                return false;
            }
            imageCache.delete(invoice.imageUrl());
            return true;
        })) {
            invoiceChannels.invoiceChanged(id);
        }
    }

    public void clearInvoices() {
        clearInvoices(currentSessionId());
    }

    void clearInvoices(final String sessionId) {
        final var user = userCache.get(sessionId);
        if (user == null) {
            return;
        }

        final var data = user.getData();
        synchronized (data) {
            for (final InvoiceDTO invoice : data) {
                imageCache.delete(invoice.imageUrl());
            }
            data.clear();
        }
        invoiceChannels.invoiceChanged(sessionId);
    }

    static class Invoice {
        @NonNull
        String invoiceNumber;

        @NonNull
        String invoiceDate;

        public String getInvoiceNumber() {
            return invoiceNumber;
        }

        public void setInvoiceNumber(final String invoiceNumber) {
            this.invoiceNumber = invoiceNumber.replaceAll("\\s+", "");
        }

        public String getInvoiceDate() {
            return invoiceDate;
        }

        public void setInvoiceDate(final String invoiceDate) {
            this.invoiceDate = InvoiceTextExtractor.findInvoicePeriod(invoiceDate.replaceAll("\\s+", ""))
                    .orElse(NA);
        }

        public Invoice(@NonNull final String invoiceNumber, @NonNull final String invoiceDate) {
            super();
            this.invoiceNumber = invoiceNumber;
            this.invoiceDate = invoiceDate;
        }

        public Invoice() {
            this.invoiceNumber = NA;
            this.invoiceDate = NA;
        }
    }

    private static byte[] resizePng(final byte[] pngBytes, final int maxSize) throws IOException {
        BufferedImage original;
        try (ByteArrayInputStream bis = new ByteArrayInputStream(pngBytes)) {
            original = ImageIO.read(bis);
        }

        if (original == null) {
            throw new IllegalArgumentException("Invalid image data");
        }

        final int width = original.getWidth();
        final int height = original.getHeight();

        // 2. 計算等比例縮放
        final float scale = Math.min((float) maxSize / width, (float) maxSize / height);

        // 如果本來就 <= 300，可以直接回傳
        if (scale >= 1.0f) {
            return pngBytes;
        }

        final int newWidth = Math.round(width * scale);
        final int newHeight = Math.round(height * scale);

        // 3. 建立縮圖（保留透明背景）
        final BufferedImage resized = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_ARGB);

        final Graphics2D g2d = resized.createGraphics();
        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        g2d.drawImage(original, 0, 0, newWidth, newHeight, null);
        g2d.dispose();

        // 4. BufferedImage → byte[]
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            ImageIO.write(resized, "png", bos);
            return bos.toByteArray();
        }
    }
}
