/// <reference types="vite/client" />

import type { ViewConfig } from '@vaadin/hilla-file-router/types.js';
import { Button } from '@vaadin/react-components';
import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { prepareZXingModule, purgeZXingModule, readBarcodes } from 'zxing-wasm/reader';
import scannerWasmUrl from 'zxing-wasm/reader/zxing_reader.wasm?url';
import { ProcessService } from 'Frontend/generated/endpoints';
import type InvoiceScanResult from 'Frontend/generated/com/github/laplusijns/InvoiceScanResult';
import { getInvoiceWinningStatus } from 'Frontend/invoice-filters';
import { enableScanSound, getScanAudioContext, playScanSound } from 'Frontend/scan-sound';
import './scan.css';

export const config: ViewConfig = {
  menu: { order: 1, icon: 'line-awesome/svg/qrcode-solid.svg' },
  title: '即時掃描',
};

const SCAN_INTERVAL_MS = 200;
const RESULT_DURATION_MS = 2_500;
const MAX_SCAN_EDGE = 1280;
const SCAN_HINT = '把發票的 QR Code 對準鏡頭';
const INVOICE_HEADER = /^[A-Z]{2}-?\d{8}(?:(?:19|20)\d{6}|\d{7})/;

prepareZXingModule({
  overrides: {
    locateFile: (path, prefix) => (path.endsWith('.wasm') ? scannerWasmUrl : prefix + path),
  },
});

export default function ScanView() {
  const videoRef = useRef<HTMLVideoElement>(null);
  const [attempt, setAttempt] = useState(0);
  const [message, setMessage] = useState('正在啟動相機…');
  const [error, setError] = useState('');
  const [result, setResult] = useState<InvoiceScanResult>();
  const [soundReady, setSoundReady] = useState(() => getScanAudioContext()?.state === 'running');

  useEffect(() => {
    const audio = enableScanSound();
    if (!audio) return;

    const updateSoundReady = () => setSoundReady(audio.state === 'running');
    const resumeOnInteraction = () => {
      if (audio.state !== 'running') enableScanSound();
    };
    audio.addEventListener('statechange', updateSoundReady);
    document.addEventListener('click', resumeOnInteraction, true);
    document.addEventListener('keydown', resumeOnInteraction, true);
    updateSoundReady();
    return () => {
      audio.removeEventListener('statechange', updateSoundReady);
      document.removeEventListener('click', resumeOnInteraction, true);
      document.removeEventListener('keydown', resumeOnInteraction, true);
    };
  }, []);

  useEffect(() => {
    const video = videoRef.current!;
    const canvas = document.createElement('canvas');
    const context = canvas.getContext('2d', { willReadFrequently: true });
    const abort = new AbortController();
    const checkedHeaders = new Set<string>();
    const shownInvoices = new Set<string>();
    let stream: MediaStream | undefined;
    let timer: number | undefined;

    function stopCamera() {
      stream?.getTracks().forEach((track) => track.stop());
      if (video.srcObject === stream) {
        video.srcObject = null;
      }
    }

    function scheduleScan(delay = SCAN_INTERVAL_MS) {
      timer = window.setTimeout(() => void scanFrame(), delay);
    }

    async function scanFrame() {
      if (!context || abort.signal.aborted) return;
      if (document.hidden || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA || !video.videoWidth) {
        scheduleScan();
        return;
      }

      const scale = Math.min(1, MAX_SCAN_EDGE / Math.max(video.videoWidth, video.videoHeight));
      const width = Math.round(video.videoWidth * scale);
      const height = Math.round(video.videoHeight * scale);
      let codes;
      try {
        if (canvas.width !== width || canvas.height !== height) {
          canvas.width = width;
          canvas.height = height;
        }
        context.drawImage(video, 0, 0, width, height);
        codes = await readBarcodes(context.getImageData(0, 0, width, height), {
          formats: ['QRCode'],
          maxNumberOfSymbols: 4,
        });
      } catch {
        if (!abort.signal.aborted) {
          purgeZXingModule();
          stopCamera();
          setError('無法啟動 QR Code 掃描，請再試一次。');
        }
        return;
      }
      if (abort.signal.aborted) return;

      for (const { text } of codes) {
        // The product details code starts with **. Only send the invoice number and issue date to the server.
        const header = text.normalize('NFKC').trimStart().toUpperCase().match(INVOICE_HEADER)?.[0];
        if (!header || checkedHeaders.has(header)) continue;

        setMessage('正在對獎…');
        let invoice;
        try {
          invoice = await ProcessService.checkScannedInvoice(header, { mute: true, signal: abort.signal });
        } catch {
          if (!abort.signal.aborted) {
            setMessage('對獎連線失敗，正在重試…');
            scheduleScan(1_500);
          }
          return;
        }
        if (abort.signal.aborted) return;

        checkedHeaders.add(header);
        setMessage(SCAN_HINT);
        if (!invoice) continue;

        const key = `${invoice.invoiceDate}/${invoice.invoiceNumber}`;
        if (shownInvoices.has(key)) continue;

        shownInvoices.add(key);
        setResult(invoice);
        if (invoice.result && invoice.result !== '未中獎') {
          playScanSound();
        }
        timer = window.setTimeout(() => {
          setResult(undefined);
          scheduleScan(0);
        }, RESULT_DURATION_MS);
        return;
      }

      scheduleScan();
    }

    async function startCamera() {
      if (!navigator.mediaDevices?.getUserMedia || !context) {
        setError('無法使用相機，請透過 HTTPS 開啟頁面，並確認瀏覽器支援相機。');
        return;
      }

      try {
        stream = await navigator.mediaDevices.getUserMedia({
          audio: false,
          video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } },
        });
        if (abort.signal.aborted) {
          stopCamera();
          return;
        }
        video.srcObject = stream;
        await video.play();
        if (!abort.signal.aborted) {
          setMessage(SCAN_HINT);
          scheduleScan(0);
        }
      } catch {
        if (!abort.signal.aborted) {
          stopCamera();
          setError('無法開啟相機，請確認相機權限後重試。');
        }
      }
    }

    void startCamera();
    return () => {
      abort.abort();
      window.clearTimeout(timer);
      stopCamera();
    };
  }, [attempt]);

  const winningStatus = getInvoiceWinningStatus(result?.result);

  return (
    <section className="invoice-scan" aria-label="即時掃描">
      <video ref={videoRef} autoPlay muted playsInline aria-label="相機預覽" />
      <div className="invoice-scan__instructions">
        <p role="status">{error || message}</p>
        {!error && !soundReady && typeof AudioContext !== 'undefined' && (
          <p className="invoice-scan__sound-hint">點一下畫面即可啟用提示音</p>
        )}
        {error && (
          <Button
            theme="primary"
            onClick={() => {
              setError('');
              setMessage('正在啟動相機…');
              setAttempt((previous) => previous + 1);
            }}>
            重新開啟相機
          </Button>
        )}
      </div>
      {result &&
        createPortal(
          <div className={`invoice-scan-result invoice-scan-result--${winningStatus}`} role="status">
            <div className="invoice-scan-result__text">
              <p className="invoice-scan-result__period">{result.invoiceDate}</p>
              <p className="invoice-scan-result__number">{result.invoiceNumber}</p>
              <p className="invoice-scan-result__outcome">
                {winningStatus === 'won' ? `中獎・${result.result}` : result.result}
              </p>
            </div>
          </div>,
          document.body,
        )}
    </section>
  );
}
