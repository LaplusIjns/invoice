import { ViewConfig } from '@vaadin/hilla-file-router/types.js';
import {
  Grid,
  GridColumn,
  Dialog,
  Button,
  Notification,
  TextField,
  Select,
  FormLayout,
  FormRow,
  Icon,
  MenuBar,
  type MenuBarItem,
  TextFieldElement,
} from '@vaadin/react-components';
import { useState, useEffect, useRef, useCallback, useMemo, memo } from 'react';
import { ActionOnLostSubscription, type Subscription } from '@vaadin/hilla-frontend';
import { ProcessService } from 'Frontend/generated/endpoints';
import InvoiceDTO from 'Frontend/generated/com/github/laplusijns/InvoiceDTO';
import { useSignal } from '@vaadin/hilla-react-signals';
import {
  filterInvoices,
  getInvoicePeriods,
  type InvoiceWinningFilter,
} from 'Frontend/invoice-filters';
import './result.css';

type InvoiceProcessingStatus = '排隊中' | '辨識中' | '失敗' | '待確認';
type InvoiceAction = MenuBarItem<{ action?: 'download' | 'reprocess' | 'delete' }>;

const compactResultsQuery = '(max-width: 767px)';
const invoiceFallbackInterval = 2_000;

const recognitionSourceLabels = {
  QR_CODE: 'QR Code',
  OCR: 'OCR',
  AI: 'AI',
  MANUAL: '手動輸入',
};

function getProcessingStatus(item: InvoiceDTO): InvoiceProcessingStatus {
  return (
    item as InvoiceDTO & {
      processingStatus?: InvoiceProcessingStatus;
    }
  ).processingStatus ?? '待確認';
}

export const config: ViewConfig = {
  menu: { order: 2, icon: 'line-awesome/svg/money-bill-solid.svg' },
  title: '結果',
};

const InvoiceForm = memo(function InvoiceForm({
  onSubmit,
}: {
  onSubmit: (invoiceNumber: string, period: string) => void;
}) {
  const [invoiceNumber, setInvoiceNumber] = useState('');
  const [period, setPeriod] = useState('');
  const errorMessage = useSignal('');
  const invoicePeriods = useRef<Array<{ label: string; value: string }>>([]);

  useEffect(() => {
    ProcessService.invoicePeriods()
      .then((periods: string[]) => {
        const formatted = periods.map((item) => ({ label: item, value: item }));
        invoicePeriods.current = formatted;
        setPeriod(formatted[0]?.value ?? '');
        if (formatted.length === 0) {
          Notification.show('中獎期別暫時無法取得，請稍後再試', {
            theme: 'warning',
            position: 'top-center',
          });
        }
      })
      .catch((error) => {
        console.error(error);
        Notification.show('中獎期別暫時無法取得，請稍後再試', {
          theme: 'warning',
          position: 'top-center',
        });
      });
  }, []);

  const handleSubmit = useCallback(() => {
    const trimmedInvoiceNumber = invoiceNumber.trim();
    const trimmedPeriod = period.trim();

    if (!/^\d{8}$/.test(trimmedInvoiceNumber)) {
      Notification.show('發票號碼必須為8位數字', {
        theme: 'error',
        position: 'top-center',
      });
      return;
    }

    if (!trimmedPeriod) {
      Notification.show('請選擇期別', {
        theme: 'error',
        position: 'top-center',
      });
      return;
    }

    onSubmit(trimmedInvoiceNumber, trimmedPeriod);
    setInvoiceNumber('');
  }, [invoiceNumber, period, onSubmit]);

  return (
    <FormLayout maxColumns={3} autoResponsive>
      <FormRow>
        <TextField
          label="發票號碼(純數字)"
          value={invoiceNumber}
          maxlength={8}
          minlength={8}
          allowedCharPattern="[0-9]"
          pattern="[0-9]{8}"
          onValueChanged={(event) => setInvoiceNumber(event.detail.value)}
          onValidated={(event) => {
            const field = event.target as TextFieldElement;
            const { validity } = field.inputElement as HTMLInputElement;
            if (validity.valueMissing) {
              errorMessage.value = '必填欄位';
            } else if (validity.tooShort || validity.tooLong) {
              errorMessage.value = '發票固定8碼';
            } else if (validity.patternMismatch) {
              errorMessage.value = '固定8碼、只能數字';
            } else {
              errorMessage.value = '';
            }
          }}
          errorMessage={errorMessage.value}
          clearButtonVisible
        />
        <Select
          label="期別"
          items={invoicePeriods.current}
          value={period}
          required
          onValueChanged={(event) => setPeriod(event.detail.value)}
        />
        <Button theme="primary" onClick={handleSubmit}>
          提交
        </Button>
      </FormRow>
    </FormLayout>
  );
});

export default function ResultView() {
  const [invoices, setInvoices] = useState<InvoiceDTO[]>([]);
  const [compactResults, setCompactResults] = useState(() => window.matchMedia(compactResultsQuery).matches);
  const [formOpened, setFormOpened] = useState<boolean | null>(null);
  const [filtersOpened, setFiltersOpened] = useState(false);
  const [invoiceNumberFilter, setInvoiceNumberFilter] = useState('');
  const [periodFilter, setPeriodFilter] = useState('');
  const [winningFilter, setWinningFilter] = useState<InvoiceWinningFilter>('all');
  const [selectedPreview, setSelectedPreview] = useState<string | null>(null);
  const [reprocessingKeys, setReprocessingKeys] = useState<Set<string>>(() => new Set());
  const jsessionidRef = useRef<string>('');

  const periodFilterItems = useMemo(
    () => [
      { label: '全部期別', value: '' },
      ...getInvoicePeriods(invoices).map((period) => ({ label: period, value: period })),
    ],
    [invoices],
  );
  const filteredInvoices = useMemo(
    () =>
      filterInvoices(invoices, {
        invoiceNumber: invoiceNumberFilter,
        period: periodFilter,
        winningStatus: winningFilter,
      }),
    [invoices, invoiceNumberFilter, periodFilter, winningFilter],
  );
  const hasActiveFilters = Boolean(invoiceNumberFilter || periodFilter || winningFilter !== 'all');

  useEffect(() => {
    const media = window.matchMedia(compactResultsQuery);
    const update = () => setCompactResults(media.matches);
    media.addEventListener('change', update);
    update();
    return () => media.removeEventListener('change', update);
  }, []);

  useEffect(() => {
    let active = true;
    let connected = false;
    let subscription: Subscription<InvoiceDTO[]> | undefined;
    let fallbackRequest: AbortController | undefined;

    async function syncWhileDisconnected() {
      if (!active || connected || fallbackRequest || !jsessionidRef.current) {
        return;
      }

      const request = new AbortController();
      fallbackRequest = request;
      try {
        const snapshot = await ProcessService.data(jsessionidRef.current, { signal: request.signal, mute: true });
        if (!request.signal.aborted) {
          setInvoices(snapshot);
        }
      } catch (error) {
        if (!request.signal.aborted) {
          console.error(error);
        }
      } finally {
        fallbackRequest = undefined;
      }
    }

    ProcessService.jsessionId()
      .then((jsessionid) => {
        if (!active) {
          return;
        }

        jsessionidRef.current = jsessionid;
        subscription = ProcessService.invoiceSubscription(jsessionid)
          .onNext((snapshot) => {
            fallbackRequest?.abort();
            setInvoices(snapshot);
          })
          .onSubscriptionLost(() => ActionOnLostSubscription.RESUBSCRIBE)
          .onConnectionStateChange(({ detail }) => {
            connected = detail.state === 'connected';
            void syncWhileDisconnected();
          })
          .onError((error) => console.error(error));
      })
      .catch((error) => console.error(error));

    const fallbackTimer = window.setInterval(syncWhileDisconnected, invoiceFallbackInterval);

    return () => {
      active = false;
      window.clearInterval(fallbackTimer);
      fallbackRequest?.abort();
      subscription?.cancel();
    };
  }, []);

  const handleSubmit = useCallback(async (invoiceNumber: string, period: string) => {
    try {
      await ProcessService.process2(period, invoiceNumber, jsessionidRef.current);
      Notification.show('提交成功', { theme: 'success', position: 'top-center' });
    } catch (error) {
      console.error(error);
      Notification.show('提交失敗', { theme: 'error', position: 'top-center' });
    }
  }, []);

  function ImageRenderer({ item }: Readonly<{ item: InvoiceDTO }>) {
    if (!item.imageUrl) {
      return <span aria-label="沒有發票圖片">—</span>;
    }

    return (
      <button
        type="button"
        className="invoice-thumbnail"
        aria-label="預覽發票圖片"
        onClick={() => setSelectedPreview(item.imageUrl)}>
        <img src={'thumbnail/' + item.imageUrl} alt="" />
      </button>
    );
  }

  function ProcessingStatusRenderer({ item }: Readonly<{ item: InvoiceDTO }>) {
    const status = getProcessingStatus(item);
    const statusClassNames: Record<InvoiceProcessingStatus, string> = {
      排隊中: 'invoice-status invoice-status--queued',
      辨識中: 'invoice-status invoice-status--recognizing',
      失敗: 'invoice-status invoice-status--failed',
      待確認: 'invoice-status invoice-status--pending',
    };

    return (
      <span className={statusClassNames[status] ?? 'invoice-status'} role="status" aria-label={`辨識狀態：${status}`}>
        {status}
      </span>
    );
  }

  function RecognitionSourceRenderer({ item }: Readonly<{ item: InvoiceDTO }>) {
    const source = item.recognitionSource && recognitionSourceLabels[item.recognitionSource];
    return source ? <span>{source}</span> : <span aria-label="沒有辨識來源">—</span>;
  }

  function CompactInvoiceRenderer({ item }: Readonly<{ item: InvoiceDTO }>) {
    return (
      <>
        <div>{item.invoiceNumber || '—'}</div>
        <div className="invoice-row-detail">
          {item.imageUrl && <ImageRenderer item={item} />}
          <span>{item.invoiceDate || '—'}</span>
        </div>
      </>
    );
  }

  function CompactResultRenderer({ item }: Readonly<{ item: InvoiceDTO }>) {
    return getProcessingStatus(item) === '待確認' ? (
      <>
        <div>{item.result || '—'}</div>
        <div className="invoice-row-detail">
          <RecognitionSourceRenderer item={item} />
        </div>
      </>
    ) : (
      <ProcessingStatusRenderer item={item} />
    );
  }

  async function downloadOriginalPhoto(item: InvoiceDTO) {
    try {
      const response = await fetch('blob/' + item.imageUrl);
      if (response.status === 404) {
        Notification.show('找不到原始發票照片，照片可能已過期', {
          duration: 3000,
          theme: 'warning',
          position: 'top-center',
        });
        return;
      }
      if (!response.ok) {
        throw new Error(`Photo download failed with status ${response.status}`);
      }

      const photo = await response.blob();
      const filename = /^[A-Z]{2}-\d{8}$/.test(item.invoiceNumber) ? item.invoiceNumber : item.imageUrl;
      const url = URL.createObjectURL(photo);
      const link = document.createElement('a');
      link.href = url;
      link.download = `invoice-${filename}.png`;
      document.body.append(link);
      link.click();
      link.remove();
      setTimeout(() => URL.revokeObjectURL(url), 30_000);
    } catch (error) {
      console.error(error);
      Notification.show('原始照片下載失敗', {
        duration: 3000,
        theme: 'error',
        position: 'top-center',
      });
    }
  }

  async function reprocessInvoice(key: string) {
    setReprocessingKeys((previous) => new Set(previous).add(key));
    try {
      const accepted = await ProcessService.reprocess(key);
      Notification.show(accepted ? '已加入重新辨識' : '找不到原始發票圖片', {
        duration: 2000,
        theme: accepted ? 'success' : 'warning',
        position: 'top-center',
      });
    } catch (error) {
      console.error(error);
      Notification.show('無法重新辨識', {
        duration: 2000,
        theme: 'error',
        position: 'top-center',
      });
    } finally {
      setReprocessingKeys((previous) => {
        const next = new Set(previous);
        next.delete(key);
        return next;
      });
    }
  }

  async function deleteInvoice(item: InvoiceDTO) {
    if (!confirm(`確定要刪除發票 ${item.invoiceNumber} 嗎？`)) {
      return;
    }
    try {
      await ProcessService.deleteInvoice(item.key);
      setInvoices((previous) => previous.filter((invoice) => invoice.key !== item.key));
      Notification.show('成功移除', {
        duration: 2000,
        theme: 'success',
        position: 'top-center',
      });
    } catch (error) {
      console.error('刪除失敗', error);
      Notification.show('刪除失敗', {
        duration: 5000,
        theme: 'error',
        position: 'top-center',
      });
    }
  }

  function ActionRenderer({ item }: Readonly<{ item: InvoiceDTO }>) {
    const isReprocessing = reprocessingKeys.has(item.key);
    const processingStatus = getProcessingStatus(item);
    const isProcessing = processingStatus === '排隊中' || processingStatus === '辨識中';

    return (
      <MenuBar<InvoiceAction>
        className="invoice-actions"
        theme="small dropdown-indicators"
        items={[
          {
            text: '操作',
            children: [
              { action: 'download', text: '下載原始照片', disabled: isProcessing || !item.imageUrl },
              {
                action: 'reprocess',
                text: isReprocessing ? '送出中…' : '重新辨識',
                disabled: isReprocessing || isProcessing || !item.imageUrl,
              },
              { action: 'delete', text: '刪除' },
            ],
          },
        ]}
        onItemSelected={({ detail: { value } }) => {
          if (value.action === 'download') void downloadOriginalPhoto(item);
          if (value.action === 'reprocess') void reprocessInvoice(item.key);
          if (value.action === 'delete') void deleteInvoice(item);
        }}
      />
    );
  }

  return (
    <section className="invoice-results" aria-labelledby="invoice-results-title">
      <div className="invoice-results-toolbar">
        <h2 id="invoice-results-title">發票結果列表</h2>
        <div className="invoice-panel-controls">
          <Button
            theme="small"
            aria-expanded={formOpened === true}
            aria-controls="invoice-entry-panel"
            onClick={() => setFormOpened((opened) => !opened)}>
            <span className="invoice-disclosure-icon" aria-hidden="true" />
            手動輸入
          </Button>
          <Button
            theme="small"
            aria-expanded={filtersOpened}
            aria-controls="invoice-filters-panel"
            onClick={() => setFiltersOpened((opened) => !opened)}>
            <span className="invoice-disclosure-icon" aria-hidden="true" />
            {hasActiveFilters ? '篩選中' : '篩選'}
          </Button>
        </div>
        <div className="invoice-filter-summary" role="status">
          顯示 {filteredInvoices.length} 筆，共 {invoices.length} 筆
        </div>
      </div>
      <div id="invoice-entry-panel" className="invoice-panel" hidden={!formOpened}>
        {formOpened !== null && <InvoiceForm onSubmit={handleSubmit} />}
      </div>
      <div id="invoice-filters-panel" className="invoice-panel" hidden={!filtersOpened}>
        <div className="invoice-filters" role="search" aria-label="發票列表篩選">
          <TextField
            label="發票號碼"
            placeholder="輸入部分號碼"
            value={invoiceNumberFilter}
            clearButtonVisible
            onValueChanged={(event) => setInvoiceNumberFilter(event.detail.value)}
          />
          <Select
            label="期別"
            placeholder="全部期別"
            items={periodFilterItems}
            value={periodFilter}
            onValueChanged={(event) => setPeriodFilter(event.detail.value)}
          />
          <Select
            label="中獎狀態"
            items={[
              { label: '全部狀態', value: 'all' },
              { label: '中獎', value: 'won' },
              { label: '未中獎', value: 'not-won' },
              { label: '尚未判定', value: 'undetermined' },
            ]}
            value={winningFilter}
            onValueChanged={(event) => setWinningFilter(event.detail.value as InvoiceWinningFilter)}
          />
          <Button
            disabled={!hasActiveFilters}
            onClick={() => {
              setInvoiceNumberFilter('');
              setPeriodFilter('');
              setWinningFilter('all');
            }}>
            清除篩選
          </Button>
        </div>
      </div>
      <Grid items={filteredInvoices} className="invoice-grid" theme="row-stripes wrap-cell-content compact">
        <GridColumn
          header="發票"
          renderer={CompactInvoiceRenderer}
          hidden={!compactResults}
          width="7rem"
          flexGrow={2}
        />
        <GridColumn
          header="辨識／結果"
          renderer={CompactResultRenderer}
          hidden={!compactResults}
          width="5.75rem"
          flexGrow={1}
        />
        <GridColumn header="操作" renderer={ActionRenderer} width="5rem" flexGrow={0} />
        <GridColumn header="圖片" renderer={ImageRenderer} flexGrow={0} autoWidth hidden={compactResults} />
        <GridColumn header="狀態" renderer={ProcessingStatusRenderer} autoWidth flexGrow={0} hidden={compactResults} />
        <GridColumn header="發票號碼" path="invoiceNumber" width="8rem" flexGrow={1} hidden={compactResults} />
        <GridColumn header="辨識來源" renderer={RecognitionSourceRenderer} autoWidth flexGrow={0} hidden={compactResults} />
        <GridColumn header="發票日期" path="invoiceDate" width="8rem" flexGrow={1} hidden={compactResults} />
        <GridColumn header="結果" path="result" width="7rem" flexGrow={2} hidden={compactResults} />
      </Grid>
      {selectedPreview && (
        <Dialog
          headerTitle="發票圖片預覽"
          header={
            <Button
              theme="tertiary-inline icon"
              aria-label="關閉圖片預覽"
              title="關閉"
              onClick={() => setSelectedPreview(null)}>
              <Icon src="line-awesome/svg/times-solid.svg" aria-hidden="true" />
            </Button>
          }
          opened={true}
          onOpenedChanged={(event: any) => {
            if (!event.detail.value) setSelectedPreview(null);
          }}>
          <img
            src={'blob/' + selectedPreview}
            alt="發票圖片預覽"
            style={{ width: '100%', height: 'auto', borderRadius: 8 }}
          />
        </Dialog>
      )}
    </section>
  );
}
