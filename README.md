# Custom project from Hilla

This project can be used as a starting point to create your own Hilla application with Spring Boot.
It contains all the necessary configuration and some placeholder files to get you started.

## Running the application

The project is a standard Maven project. To run it from the command line,
type `mvnw` (Windows), or `./mvnw` (Mac & Linux), then open
http://localhost:8080 in your browser.

You can also import the project to your IDE of choice as you would with any
Maven project.

## Invoice OCR

### OCR 辨識流程

```mermaid
flowchart TD
    capture["拍攝發票，依相機畫面裁切成 PNG"] --> preview["暫存拍照預覽"]
    preview -->|刪除預覽| discard["捨棄照片"]
    preview -->|等待 5 秒、再次拍照或切換頁面| upload["前端依序上傳 Base64 影像"]
    upload -->|上傳失敗| uploadError["顯示上傳失敗通知"]
    upload -->|上傳成功| queued["後端加入 OCR 佇列，狀態為排隊中"]

    queued --> worker["單一背景工作執行緒取件，狀態為辨識中"]
    queued -->|入列失敗| failed["更新狀態為失敗"]
    worker --> input{"首次辨識？"}
    input -->|是| prepare["解碼 Base64，快取原圖並嘗試產生縮圖"]
    input -->|重新辨識| qr
    prepare --> qr["ZXing 掃描多個 QR Code，逐一解析並保留去重後的號碼"]
    qr --> qrValid{"能從同一個碼取得有效號碼與開立日期<br/>且只有一組號碼與期別？"}
    qrValid -->|是| prize
    qrValid -->|否或掃描失敗| paddle["呼叫 PaddleOCR（PaddleX /ocr）<br/>從 rec_texts 擷取號碼與期別"]
    paddle --> valid{"取得有效號碼及期別？"}
    valid -->|是| prize
    valid -->|缺漏、格式錯誤、服務異常或逾時| ai["以原圖呼叫多模態 AI<br/>將 JSON 轉為號碼及期別，空回應使用 N/A"]
    ai --> prize["用民國雙月期別及號碼末 8 碼<br/>依財政部 RSS 中獎號碼快照對獎"]
    prize --> pending["儲存發票號碼、期別、QR 號碼及對獎結果<br/>更新狀態為待確認"]
    worker -.->|辨識工作發生例外，例如 AI 呼叫失敗| failed

    pending --> results["結果頁透過工作階段訂閱更新列表"]
    failed --> results
    results -->|待確認| verify{"比對採用的號碼與 QR 號碼"}
    verify -->|所有 QR 號碼均與採用的號碼一致| passed["通過"]
    verify -->|至少一個 QR 號碼與採用的號碼不符| suspicious["可疑"]
    verify -->|未取得 QR 號碼| noQr["無 QR"]
    results -->|選擇重新辨識| retry{"快取中有原圖？"}
    retry -->|有，沿用同一筆紀錄| queued
    retry -->|無| missing["顯示找不到原始發票圖片"]
```

結果頁先載入目前工作階段的紀錄，再透過訂閱接收「排隊中」、「辨識中」及最終狀態。

掃描時會嘗試解讀左右兩個 QR Code，不依位置或解碼順序選擇。主碼的發票號碼後緊接開立日期（西元 YYYYMMDD 或民國 YYYMMDD），其後還可有隨機碼、金額等資料。例如 `AB1234567820261116…` 會得到 `AB-12345678` 和 `115年11-12月`。以 `**` 開頭的商品明細不參與對獎。只有號碼而缺少有效日期的碼仍可供結果頁比對。

「通過」表示所有讀到的 QR 號碼都與採用的號碼一致。直接採用 QR 資料時，不會另外呼叫 OCR 交叉驗證。

### PaddleX setup

Start a PaddleX general OCR serving pipeline on port `16601`:

```shell
paddlex --install serving
paddlex --serve --pipeline OCR --host 127.0.0.1 --port 16601
```

If QR recognition is inconclusive, the application calls `POST http://127.0.0.1:16601/ocr`. If the service is
unavailable, times out, or does not return both a valid invoice number and
invoice period, multimodal AI OCR is used as a fallback.

The connection can be changed with environment variables:

- `PADDLEX_BASE_URL` (default: `http://127.0.0.1:16601`)
- `PADDLEX_ENDPOINT` (default: `/ocr`)
- `PADDLEX_CONNECT_TIMEOUT` (default: `2s`)
- `PADDLEX_READ_TIMEOUT` (default: `60s`)

## Winning invoice numbers

Winning numbers are loaded from the Ministry of Finance's official RSS feed at
`https://invoice.etax.nat.gov.tw/invoice.xml`; no AppID is required. A validated
snapshot is cached in memory for six hours. If a refresh fails, known periods
remain available, while an unknown period is reported as temporarily
unavailable instead of being treated as a losing invoice.

The connection can be changed with environment variables:

- `INVOICE_PRIZES_RSS_URL`
- `INVOICE_PRIZES_CONNECT_TIMEOUT` (default: `5s`)
- `INVOICE_PRIZES_READ_TIMEOUT` (default: `15s`)
- `INVOICE_PRIZES_REFRESH_INTERVAL` (default: `6h`)
- `INVOICE_PRIZES_FAILURE_RETRY_INTERVAL` (default: `5m`)

## Deploying to Production

To create a production build, call `mvnw clean package -Pproduction` (Windows),
or `./mvnw clean package -Pproduction` (Mac & Linux).
This will build a JAR file with all the dependencies and front-end resources,
ready to be deployed. The file can be found in the `target` folder after the build completes.

Once the JAR file is built, you can run it using
`java -jar target/myapp-1.0-SNAPSHOT.jar` (NOTE, replace
`myapp-1.0-SNAPSHOT.jar` with the name of your jar).

## Project structure

<table style="width:100%; text-align: left;">
  <tr><th>Directory</th><th>Description</th></tr>
  <tr><td><code>src/main/frontend/</code></td><td>Client-side source directory</td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>index.html</code></td><td>HTML template</td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>index.ts</code></td><td>Frontend 
entrypoint, bootstraps a React application</td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>routes.tsx</code></td><td>React Router routes definition</td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>MainLayout.tsx</code></td><td>Main 
layout component, contains the navigation menu, uses <a href="https://hilla.dev/docs/react/components/app-layout">
App Layout</a></td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>views/</code></td><td>UI view 
components</td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>themes/</code></td><td>Custom  
CSS styles</td></tr>
  <tr><td><code>src/main/java/&lt;groupId&gt;/</code></td><td>Server-side 
source directory, contains the server-side Java views</td></tr>
  <tr><td>&nbsp;&nbsp;&nbsp;&nbsp;<code>Application.java</code></td><td>Server entry-point</td></tr>
</table>

## Useful links

- Read the documentation at [hilla.dev/docs](https://hilla.dev/docs/).
- Ask questions on [Stack Overflow](https://stackoverflow.com/questions/tagged/vaadin) or join our [Forum](https://vaadin.com/forum).
- Report issues, create pull requests in [GitHub](https://github.com/vaadin/hilla).


## Deploying using Docker

To build the Dockerized version of the project, run

```
mvn clean package -Pproduction
docker build . -t invoice:latest
```

Once the Docker image is correctly built, you can test it locally using

```
docker run -p 8080:8080 invoice:latest
```
