import React from 'react';
import { act, render } from '@test-utils';
import HiddenWebViewHost from '../HiddenWebViewHost';
import {
  fetchViaWebviewForSite,
  subscribeHiddenWebview,
} from '@plugins/helpers/hiddenWebview';
import type { NativeHiddenWebViewFetchResult } from '@modules/native-hidden-webview';

const mockFetchPage = jest.fn<
  Promise<NativeHiddenWebViewFetchResult>,
  [number, string, string, string, string | null, number, number]
>();
const mockCancelRequest = jest.fn<void, [number]>();

const mockTheme = {
  primary: '#6750a4',
  onPrimary: '#ffffff',
  secondary: '#625b71',
  tertiary: '#7d5260',
  onTertiary: '#ffffff',
  onSecondary: '#ffffff',
  surface: '#fffbfe',
  onSurface: '#1d1b20',
  surfaceVariant: '#e7e0ec',
  onSurfaceVariant: '#49454f',
  outline: '#79747e',
  outlineVariant: '#cac4d0',
  rippleColor: 'rgba(0,0,0,0.1)',
};

jest.mock('@modules/native-hidden-webview', () => ({
  __esModule: true,
  default: {
    fetchPage: (...args: Parameters<typeof mockFetchPage>) =>
      mockFetchPage(...args),
    cancelRequest: (requestId: number) => mockCancelRequest(requestId),
  },
}));

jest.mock(
  'react-native-safe-area-context',
  () => jest.requireActual('react-native-safe-area-context/jest/mock').default,
);

jest.mock('@hooks/persisted/useUserAgent', () => ({
  getUserAgent: () => 'TestAgent/1.0',
}));

jest.mock('@components/AppErrorBoundary/AppErrorBoundary', () => ({
  __esModule: true,
  default: ({ children }: { children: React.ReactNode }) => children,
}));

jest.mock('@hooks/persisted', () => ({
  useAppSettings: () => ({ reduceAppAnimations: false }),
  useTheme: () => mockTheme,
}));

jest.mock('@hooks/persisted/useTheme', () => ({
  ThemeProvider: ({ children }: { children: React.ReactNode }) => children,
  useTheme: () => mockTheme,
}));

jest.mock('@screens/novel/NovelContext', () => ({
  NovelContextProvider: ({ children }: { children: React.ReactNode }) =>
    children,
}));

const createDeferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
};

const openRequestWithId = (
  url: string,
  options?: {
    waitForSelector?: string;
    timeoutMs?: number;
    settleMs?: number;
    userAgent?: string;
  },
) => {
  let requestId: number | null = null;
  const unsubscribe = subscribeHiddenWebview(req => {
    if (req) {
      requestId = req.id;
    }
  });
  let pending!: ReturnType<typeof fetchViaWebviewForSite>;
  try {
    act(() => {
      pending = fetchViaWebviewForSite(url, 'https://fenrirealm.com', {
        timeoutMs: 5000,
        ...options,
      });
    });
  } finally {
    unsubscribe();
  }
  if (requestId === null) {
    throw new Error('Expected active hidden WebView request ID');
  }
  return { pending, requestId };
};

describe('HiddenWebViewHost', () => {
  beforeEach(() => {
    mockFetchPage.mockReset();
    mockCancelRequest.mockReset();
  });

  it('renders nothing and delegates requests to NativeHiddenWebView.fetchPage', async () => {
    const url = 'https://fenrirealm.com/series/test/1';
    const deferred = createDeferred<NativeHiddenWebViewFetchResult>();
    mockFetchPage.mockReturnValue(deferred.promise);

    const view = render(<HiddenWebViewHost />);
    let leaf = view.toJSON();
    while (
      leaf &&
      !Array.isArray(leaf) &&
      leaf.children &&
      leaf.children.length === 1 &&
      typeof leaf.children[0] === 'object'
    ) {
      leaf = leaf.children[0];
    }
    expect(leaf && !Array.isArray(leaf) ? leaf.children : null).toBeNull();

    const { pending, requestId } = openRequestWithId(url, {
      waitForSelector: '.chapter-view p',
      timeoutMs: 7000,
      settleMs: 450,
    });

    expect(mockFetchPage).toHaveBeenCalledTimes(1);
    expect(mockFetchPage).toHaveBeenCalledWith(
      requestId,
      url,
      'https://fenrirealm.com',
      'TestAgent/1.0',
      '.chapter-view p',
      7000,
      450,
    );

    await act(async () => {
      deferred.resolve({
        ok: true,
        url,
        title: 'Chapter 1',
        html: '<html><body><p>Hello</p></body></html>',
      });
      await deferred.promise;
    });

    await expect(pending).resolves.toEqual({
      ok: true,
      url,
      title: 'Chapter 1',
      html: '<html><body><p>Hello</p></body></html>',
    });
  });

  it('passes request userAgent override and null selector when omitted', async () => {
    const url = 'https://fenrirealm.com/series/test/2';
    mockFetchPage.mockResolvedValue({
      ok: true,
      url,
      title: 'Chapter 2',
      html: '<html><body><p>Text</p></body></html>',
    });

    render(<HiddenWebViewHost />);
    const { pending, requestId } = openRequestWithId(url, {
      userAgent: 'CustomAgent/2.0',
    });

    expect(mockFetchPage).toHaveBeenCalledWith(
      requestId,
      url,
      'https://fenrirealm.com',
      'CustomAgent/2.0',
      null,
      5000,
      300,
    );

    await act(async () => {
      await expect(pending).resolves.toMatchObject({
        ok: true,
        title: 'Chapter 2',
      });
    });
  });

  it('returns challenge HTML when heldHttpError is present on a challenge page', async () => {
    const url = 'https://fenrirealm.com/series/test/3';
    const challengeHtml =
      '<html><head><title>Just a moment...</title></head><body></body></html>';
    mockFetchPage.mockResolvedValue({
      ok: true,
      url,
      title: 'Just a moment...',
      html: challengeHtml,
      heldHttpError: 'fetchViaWebview: HTTP 403',
    });

    render(<HiddenWebViewHost />);
    const { pending } = openRequestWithId(url);

    await act(async () => {
      await expect(pending).resolves.toEqual({
        ok: true,
        url,
        title: 'Just a moment...',
        html: challengeHtml,
      });
    });
  });

  it('rejects with heldHttpError when the page is not a challenge page', async () => {
    const url = 'https://fenrirealm.com/series/test/4';
    mockFetchPage.mockResolvedValue({
      ok: true,
      url,
      title: 'Forbidden',
      html: '<html><body><p>Access denied</p></body></html>',
      heldHttpError: 'fetchViaWebview: HTTP 403',
    });

    render(<HiddenWebViewHost />);
    const { pending } = openRequestWithId(url);

    await act(async () => {
      await expect(pending).rejects.toThrow('fetchViaWebview: HTTP 403');
    });
  });

  it('rejects when native returns a cross-origin final URL', async () => {
    const url = 'https://fenrirealm.com/series/test/5';
    mockFetchPage.mockResolvedValue({
      ok: true,
      url: 'https://evil.example/phish',
      title: 'Evil',
      html: '<html><body>nope</body></html>',
    });

    render(<HiddenWebViewHost />);
    const { pending } = openRequestWithId(url);

    await act(async () => {
      await expect(pending).rejects.toThrow('cross-origin URL');
    });
  });

  it('rejects when NativeHiddenWebView.fetchPage rejects', async () => {
    const url = 'https://fenrirealm.com/series/test/6';
    mockFetchPage.mockRejectedValue(new Error('fetchViaWebview: HTTP 500'));

    render(<HiddenWebViewHost />);
    const { pending } = openRequestWithId(url);

    await act(async () => {
      await expect(pending).rejects.toThrow('fetchViaWebview: HTTP 500');
    });
  });

  it('forwards challengeDetected when native reports an active challenge', async () => {
    const url = 'https://fenrirealm.com/series/test/8';
    const turnstileHtml =
      '<html><head><title>Chapter 8</title></head><body><div class="cf-turnstile"></div></body></html>';
    mockFetchPage.mockResolvedValue({
      ok: false,
      url,
      title: 'Chapter 8',
      html: turnstileHtml,
      challengeDetected: true,
    });

    render(<HiddenWebViewHost />);
    const { pending } = openRequestWithId(url, {
      waitForSelector: '.reader p',
    });

    await act(async () => {
      await expect(pending).resolves.toEqual({
        ok: false,
        url,
        title: 'Chapter 8',
        html: turnstileHtml,
        challengeDetected: true,
      });
    });
  });

  it('cancels the native request on unmount and ignores late settlement', async () => {
    const url = 'https://fenrirealm.com/series/test/7';
    const deferred = createDeferred<NativeHiddenWebViewFetchResult>();
    mockFetchPage.mockReturnValue(deferred.promise);

    const view = render(<HiddenWebViewHost />);
    const { pending, requestId } = openRequestWithId(url);

    view.unmount();

    expect(mockCancelRequest).toHaveBeenCalledWith(requestId);
    await expect(pending).rejects.toThrow('HiddenWebViewHost unmounted');

    await act(async () => {
      deferred.resolve({
        ok: true,
        url,
        title: 'Late',
        html: '<html><body>late</body></html>',
      });
      await deferred.promise;
    });
  });
});
