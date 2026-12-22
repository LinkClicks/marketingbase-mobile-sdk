/**
 * MarketingBase for React Native and Expo (SPEC.md).
 *
 *   import MarketingBase from '@marketingbase/react-native';
 *   MarketingBase.start({ pixelKey: '<your pixel key>' });
 *
 * No native code. App id and version come from expo-application when it is installed (every
 * Expo app), otherwise from `start`'s `appId` / `appVersion`.
 */
import { AppState, Linking, Platform } from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';

import { AppInfo, Client, Env, Options, SDK_VERSION } from './core';

export type { Options } from './core';
export { SDK_VERSION } from './core';

export interface StartOptions extends Options {
  pixelKey: string;
  /** Bundle id / package name, when expo-application is not installed. */
  appId?: string;
  appVersion?: string;
  appBuild?: string;
}

function randomHex(bytes: number): string {
  const out = new Uint8Array(bytes);
  const c = (globalThis as { crypto?: { getRandomValues?: (a: Uint8Array) => Uint8Array } }).crypto;
  if (c && typeof c.getRandomValues === 'function') {
    c.getRandomValues(out);
  } else {
    for (let i = 0; i < bytes; i++) out[i] = Math.floor(Math.random() * 256);
  }
  return Array.from(out, (b) => b.toString(16).padStart(2, '0')).join('');
}

// Optional peers: Metro treats a require inside try/catch as optional.
function optional(name: 'expo-application' | 'expo-device'): any {
  try {
    if (name === 'expo-application') return require('expo-application');
    return require('expo-device');
  } catch {
    return null;
  }
}

function appInfo(opts: StartOptions): AppInfo | null {
  const application = optional('expo-application');
  const device = optional('expo-device');
  const id = opts.appId || application?.applicationId || '';
  if (!id) return null;
  return {
    platform: Platform.OS === 'ios' ? 'ios' : 'android',
    id,
    version: opts.appVersion || application?.nativeApplicationVersion || undefined,
    build: opts.appBuild || application?.nativeBuildVersion || undefined,
    os_version: String(Platform.Version ?? ''),
    model: device?.modelId || device?.modelName || undefined,
  };
}

const env: Env = {
  storage: {
    get: (k) => AsyncStorage.getItem(k),
    set: (k, v) => AsyncStorage.setItem(k, v),
    remove: (k) => AsyncStorage.removeItem(k),
  },
  transport: {
    async post(url, body, headers) {
      const res = await fetch(url, { method: 'POST', body, headers });
      return res.status;
    },
  },
  now: () => Date.now(),
  randomHex,
  log: (m) => console.log(m),
  setTimer: (fn, ms) => setTimeout(fn, ms),
  clearTimer: (h) => {
    if (h) clearTimeout(h as ReturnType<typeof setTimeout>);
  },
};

const client = new Client(env);
let wired = false;

function wire() {
  if (wired) return;
  wired = true;
  AppState.addEventListener('change', (state) => {
    if (state === 'active') client.onForeground();
    else if (state === 'background') client.onBackground();
  });
  Linking.getInitialURL().then((url) => client.handleDeepLink(url)).catch(() => {});
  Linking.addEventListener('url', ({ url }) => client.handleDeepLink(url));
}

export const MarketingBase = {
  /** Once, as the app starts. */
  start(options: StartOptions): Promise<void> {
    const info = appInfo(options);
    if (!info) {
      console.warn('[MarketingBase] start: install expo-application or pass appId.');
      return Promise.resolve();
    }
    env.userAgent = `MarketingBase-SDK/${SDK_VERSION} (${info.platform} ${info.os_version || ''}; `
      + `${info.id}/${info.version || ''})`;
    const { pixelKey, appId, appVersion, appBuild, ...rest } = options;
    const ready = client.start(pixelKey, info, rest);
    wire();
    return ready;
  },
  /** One screen view. `path` is the route pattern, e.g. /products/[id]. */
  screen(name: string, path?: string) {
    client.screen(name, path);
  },
  /** A conversion or custom event, with the website's event names. */
  track(event: string, params?: { value?: number; currency?: string; [key: string]: unknown }) {
    const { value, currency, ...rest } = params || {};
    client.track(event, typeof value === 'number' ? value : undefined,
      typeof currency === 'string' ? currency : undefined, rest);
  },
  /** Read automatically from Linking; call it yourself only for links that arrive another way. */
  handleDeepLink(url: string | null | undefined) {
    client.handleDeepLink(url);
  },
  /** true when the person signs in, false when they sign out, null when unknown. Remembered
   * across launches; splits Analytics into signed-in people and everyone else. */
  setSignedIn(signedIn: boolean | null) {
    client.setSignedIn(signedIn);
  },
  /** false stops collection and deletes queued events (consent). Remembered across launches. */
  setEnabled(enabled: boolean): Promise<void> {
    return client.setEnabled(enabled);
  },
  flush(): Promise<void> {
    return client.flush();
  },
};

/** React Navigation: <NavigationContainer onStateChange={trackNavigationState}>. */
export function trackNavigationState(state: unknown) {
  let route: any = state;
  while (route && route.routes && typeof route.index === 'number') {
    route = route.routes[route.index];
    if (route && route.state) route = route.state;
  }
  const name = route && typeof route.name === 'string' ? route.name : '';
  if (name) client.screen(name, '/' + name);
}

export default MarketingBase;
