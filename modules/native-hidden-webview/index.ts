import { requireOptionalNativeModule } from 'expo-modules-core';

export interface NativeHiddenWebViewFetchResult {
  ok: boolean;
  url: string;
  html: string;
  title: string;
  heldHttpError?: string;
  challengeDetected?: boolean;
}

export type NativeHiddenWebViewModule = {
  fetchPage(
    requestId: number,
    url: string,
    allowedOrigin: string,
    userAgent: string,
    waitForSelector: string | null,
    timeoutMs: number,
    settleMs: number,
  ): Promise<NativeHiddenWebViewFetchResult>;
  cancelRequest(requestId: number): void;
};

export default requireOptionalNativeModule<NativeHiddenWebViewModule>(
  'NativeHiddenWebView',
);
