jest.mock('react-native-webview', () => ({
  __esModule: true,
  default: () => null,
}));
jest.mock('@components', () => ({
  Appbar: () => null,
}));
jest.mock('@hooks/persisted', () => ({
  useTheme: () => ({
    background: '#000',
    onSurfaceVariant: '#ccc',
    primary: '#00f',
  }),
}));
jest.mock('@hooks/persisted/useUserAgent', () => ({
  getUserAgent: () => 'TestAgent/1.0',
}));
jest.mock('@i18n/translations', () => ({
  getString: (key: string) => key,
}));

import { buildStateScript } from '../ChallengeVerificationHost';

type ReportedState = {
  id: number;
  url: string;
  ready: boolean;
  challenge: boolean;
};

const runWatcher = (
  script: string,
  options: {
    title: string;
    readyState?: string;
    href?: string;
    hasInterstitial?: boolean;
    selectorMatches?: { textContent: string }[] | Error;
  },
): ReportedState[] => {
  const messages: ReportedState[] = [];
  const win = {
    location: { href: options.href ?? 'https://site.test/chapter/1' },
    ReactNativeWebView: {
      postMessage: (raw: string) => {
        messages.push(JSON.parse(raw));
      },
    },
  };
  const doc = {
    title: options.title,
    readyState: options.readyState ?? 'complete',
    querySelector: (selector: string) =>
      options.hasInterstitial && selector.includes('#challenge-form')
        ? {}
        : null,
    querySelectorAll: () => {
      if (options.selectorMatches instanceof Error) {
        throw options.selectorMatches;
      }
      return options.selectorMatches ?? [];
    },
  };
  const fakeSetInterval = jest.fn();
  const fn = new Function('window', 'document', 'setInterval', script);
  fn(win, doc, fakeSetInterval);
  return messages;
};

describe('ChallengeVerificationHost buildStateScript', () => {
  it('marks ordinary complete page as ready when no waitForSelector is set', () => {
    const messages = runWatcher(buildStateScript(1), {
      title: 'Chapter 1',
      readyState: 'complete',
    });
    expect(messages).toEqual([
      {
        id: 1,
        url: 'https://site.test/chapter/1',
        ready: true,
        challenge: false,
      },
    ]);
  });

  it('marks Cloudflare title as challenge even without waitForSelector', () => {
    const messages = runWatcher(buildStateScript(2), {
      title: 'Just a moment...',
      readyState: 'complete',
    });
    expect(messages[0].challenge).toBe(true);
  });

  it('keeps challenge true when waitForSelector is missing or empty', () => {
    const missing = runWatcher(buildStateScript(3, '.reader p'), {
      title: 'Chapter 1',
      selectorMatches: [],
    });
    expect(missing[0].challenge).toBe(true);

    const empty = runWatcher(buildStateScript(3, '.reader p'), {
      title: 'Chapter 1',
      selectorMatches: [{ textContent: '   \n\t  ' }],
    });
    expect(empty[0].challenge).toBe(true);
  });

  it('clears challenge once waitForSelector has non-empty text and no interstitial', () => {
    const messages = runWatcher(buildStateScript(4, '.reader p'), {
      title: 'Chapter 1',
      selectorMatches: [{ textContent: 'Hello reader' }],
    });
    expect(messages[0]).toEqual({
      id: 4,
      url: 'https://site.test/chapter/1',
      ready: true,
      challenge: false,
    });
  });

  it('does not throw on invalid selector and keeps challenge true', () => {
    const messages = runWatcher(buildStateScript(5, '[invalid'), {
      title: 'Chapter 1',
      selectorMatches: new SyntaxError('invalid selector'),
    });
    expect(messages[0].challenge).toBe(true);
  });

  it('keeps challenge true on Cloudflare title even if waitForSelector has text', () => {
    const messages = runWatcher(buildStateScript(6, '.reader p'), {
      title: 'Attention Required! | Cloudflare',
      selectorMatches: [{ textContent: 'Decoy text' }],
    });
    expect(messages[0].challenge).toBe(true);
  });
});
