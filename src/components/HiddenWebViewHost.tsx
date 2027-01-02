import { useEffect, useMemo, useState } from 'react';

import { getUserAgent } from '@hooks/persisted/useUserAgent';
import NativeHiddenWebView from '@modules/native-hidden-webview';
import {
  completeHiddenWebviewRequest,
  failHiddenWebviewRequest,
  HiddenWebviewRequest,
  resultAfterHttpError,
  subscribeHiddenWebview,
  validateSameOriginUrl,
} from '@plugins/helpers/hiddenWebview';

const HiddenWebViewHost = () => {
  const [activeRequest, setActiveRequest] =
    useState<HiddenWebviewRequest | null>(null);
  const defaultUserAgent = useMemo(() => getUserAgent(), []);

  useEffect(() => {
    return subscribeHiddenWebview(req => {
      setActiveRequest(req);
    });
  }, []);

  useEffect(() => {
    if (!activeRequest) {
      return;
    }

    const req = activeRequest;
    const nativeHiddenWebView = NativeHiddenWebView;
    if (!nativeHiddenWebView) {
      failHiddenWebviewRequest(
        req.id,
        new Error('fetchViaWebview: NativeHiddenWebView module is unavailable'),
      );
      return;
    }

    let cancelled = false;
    nativeHiddenWebView
      .fetchPage(
        req.id,
        req.url,
        req.allowedOrigin,
        req.userAgent || defaultUserAgent,
        req.waitForSelector ?? null,
        req.timeoutMs,
        Math.max(0, req.settleMs),
      )
      .then(
        result => {
          if (cancelled) {
            return;
          }
          try {
            const finalUrl = validateSameOriginUrl(
              String(result.url || req.url),
              req.allowedOrigin,
            );
            const res = {
              ok: Boolean(result.ok),
              url: finalUrl,
              html: String(result.html || ''),
              title: String(result.title || ''),
              ...(result.challengeDetected ? { challengeDetected: true } : {}),
            };
            const outcome = result.heldHttpError
              ? resultAfterHttpError(res, new Error(result.heldHttpError))
              : res;
            if (outcome instanceof Error) {
              failHiddenWebviewRequest(req.id, outcome);
            } else {
              completeHiddenWebviewRequest(req.id, outcome);
            }
          } catch (err) {
            failHiddenWebviewRequest(
              req.id,
              err instanceof Error ? err : new Error(String(err)),
            );
          }
        },
        err => {
          if (cancelled) {
            return;
          }
          failHiddenWebviewRequest(
            req.id,
            err instanceof Error ? err : new Error(String(err)),
          );
        },
      );

    return () => {
      cancelled = true;
      nativeHiddenWebView.cancelRequest(req.id);
    };
  }, [activeRequest, defaultUserAgent]);

  return null;
};

export default HiddenWebViewHost;
