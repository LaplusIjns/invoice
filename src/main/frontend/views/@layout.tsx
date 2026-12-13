import { createMenuItems, useViewConfig } from '@vaadin/hilla-file-router/runtime.js';
import { effect, signal } from '@vaadin/hilla-react-signals';
import {
  AppLayout,
  DrawerToggle,
  Icon,
  SideNav,
  SideNavItem,
  Button,
  Notification,
  type AppLayoutElement,
  HorizontalLayout,
} from '@vaadin/react-components';
import { Suspense, useEffect, useState, useRef, type RefObject } from 'react';
import { Outlet, useLocation, useMatch, useNavigate } from 'react-router';
import { ProcessService } from 'Frontend/generated/endpoints';
import { closeScanSound, enableScanSound } from 'Frontend/scan-sound';
import './layout.css';

export type InvoiceLayoutContext = {
  clearCameraCache: RefObject<((clearInvoices: () => Promise<void>) => Promise<void>) | null>;
  isMobile: boolean;
};

const documentTitleSignal = signal('');
const savedTheme = localStorage.getItem('darkMode');
const darkModeSignal = signal(savedTheme === 'true');
const SCAN_PATH = '/scan';
effect(() => {
  document.title = documentTitleSignal.value;
  document.documentElement.setAttribute('theme', darkModeSignal.value ? 'dark' : 'light');
  localStorage.setItem('darkMode', darkModeSignal.value ? 'true' : 'false');
});

// Publish for Vaadin to use
(globalThis as any).Vaadin.documentTitleSignal = documentTitleSignal;

export default function MainLayout() {
  const currentTitle = useViewConfig()?.title;
  const navigate = useNavigate();
  const location = useLocation();
  const isScanPage = useMatch(SCAN_PATH) !== null;
  const [isMobile, setIsMobile] = useState(false);
  const [clearingInvoices, setClearingInvoices] = useState(false);
  const appLayoutRef = useRef<AppLayoutElement>(null);
  const clearCameraCache = useRef<InvoiceLayoutContext['clearCameraCache']['current']>(null);

  useEffect(() => {
    const query = `(max-width: 767px)`;
    const media = globalThis.matchMedia(query);
    const handleChange = () => setIsMobile(media.matches);

    setIsMobile(media.matches);
    media.addEventListener('change', handleChange);
    return () => media.removeEventListener('change', handleChange); // 清理監聽
  }, []);

  useEffect(() => {
    const savedTheme = localStorage.getItem('darkMode');
    darkModeSignal.value = savedTheme === 'true';
    if (currentTitle) {
      documentTitleSignal.value = currentTitle;
    }
  }, [currentTitle]);

  useEffect(() => {
    const appLayout = appLayoutRef.current;
    if (appLayout && isMobile) {
      appLayout.style.setProperty('--vaadin-app-layout-touch-optimized', 'true');
      (appLayout as any)._updateTouchOptimizedMode();
    }
  }, [appLayoutRef.current]);

  useEffect(() => (isScanPage ? closeScanSound : undefined), [isScanPage]);

  function navigateFromMenu({ path }: { path?: string | null }) {
    if (!path) return;
    // Unlock Web Audio while the navigation click still counts as a user gesture.
    if (path === SCAN_PATH) enableScanSound();
    void navigate(path);
  }

  const toggleDarkMode = () => {
    darkModeSignal.value = !darkModeSignal.value;
  };

  async function clearAllInvoices() {
    if (clearingInvoices || !window.confirm('確定要刪除所有暫存發票和照片嗎？刪除後無法復原。')) {
      return;
    }

    setClearingInvoices(true);
    try {
      const clearInvoices = () => ProcessService.clearInvoices({ mute: true });
      if (clearCameraCache.current) {
        await clearCameraCache.current(clearInvoices);
      } else {
        await clearInvoices();
      }
      Notification.show('已清空所有暫存', { theme: 'success', position: 'top-center' });
    } catch (error) {
      console.error(error);
      Notification.show('清空暫存失敗，請再試一次', { theme: 'error', position: 'top-center' });
    } finally {
      setClearingInvoices(false);
    }
  }

  const clearButton = (
    <Button theme="error" disabled={clearingInvoices} onClick={clearAllInvoices} aria-label="清空所有列表">
      {isMobile ? '清空' : '清空所有列表'}
    </Button>
  );

  return (
    <AppLayout primarySection="drawer">
      {isMobile ? (
        <HorizontalLayout
          slot="navbar touch-optimized"
          className="flex-row invoice-mobile-nav"
          style={{ width: '100%' }}>
          {createMenuItems().map(({ to, title }) => (
            <SideNav key={to} onNavigate={navigateFromMenu} location={location}>
              <SideNavItem path={to}>{title}</SideNavItem>
            </SideNav>
          ))}
          <Button
            theme="contrast icon"
            aria-label={darkModeSignal.value ? '切換到明亮模式' : '切換到黑暗模式'}
            onClick={toggleDarkMode}>
            <Icon src={darkModeSignal.value ? 'line-awesome/svg/sun-solid.svg' : 'line-awesome/svg/moon-solid.svg'} />
          </Button>
          {clearButton}
        </HorizontalLayout>
      ) : (
        <>
          <div slot="drawer" className="flex flex-col justify-between h-full p-m">
            <header className="flex flex-col gap-m">
              <span className="font-semibold text-l">invoice</span>
              <Button theme="contrast" onClick={toggleDarkMode}>
                <Icon
                  src={darkModeSignal.value ? 'line-awesome/svg/sun-solid.svg' : 'line-awesome/svg/moon-solid.svg'}
                />
                {darkModeSignal.value ? '明亮模式' : '黑暗模式'}
              </Button>
              <SideNav onNavigate={navigateFromMenu} location={location}>
                {createMenuItems().map(({ to, title, icon }) => (
                  <SideNavItem path={to} key={to}>
                    {icon ? <Icon src={icon} slot="prefix"></Icon> : <></>}
                    {title}
                  </SideNavItem>
                ))}
              </SideNav>
            </header>
            {clearButton}
          </div>
          <DrawerToggle slot="navbar" aria-label="Menu toggle"></DrawerToggle>
          <h1 slot="navbar" className="text-l m-0">
            {documentTitleSignal}
          </h1>
        </>
      )}

      <Suspense>
        <Outlet context={{ clearCameraCache, isMobile } satisfies InvoiceLayoutContext} />
      </Suspense>
    </AppLayout>
  );
}
