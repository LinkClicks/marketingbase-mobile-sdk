/**
 * The SDK's behaviour with nothing React Native in it (SPEC.md). Storage, the network, the
 * clock and randomness are passed in, so the same code runs in the app and in the tests.
 */
import { attributionParams, parseDeepLink, StoredClick } from './attribution';

export const SDK_VERSION = '0.2.0';
export const DEFAULT_ENDPOINT = 'https://pixel.marketingbase.app/c/';
export const SESSION_MS = 24 * 60 * 60 * 1000;
export const QUEUE_CAP = 1000;
export const REOPEN_AFTER_MS = 30 * 1000;
export const MAX_BACKOFF_MS = 5 * 60 * 1000;

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export interface AppInfo {
  platform: 'ios' | 'android';
  id: string;
  version?: string;
  build?: string;
  os_version?: string;
  model?: string;
}

export interface Options {
  endpoint?: string;
  flushIntervalSeconds?: number;
  maxBatchSize?: number;
  trackAppOpens?: boolean;
  debug?: boolean;
}

export interface Storage {
  get(key: string): Promise<string | null>;
  set(key: string, value: string): Promise<void>;
  remove(key: string): Promise<void>;
}

export interface Transport {
  /** Resolves to the HTTP status; rejects when there is no network. */
  post(url: string, body: string, headers: Record<string, string>): Promise<number>;
}

export interface Env {
  storage: Storage;
  transport: Transport;
  now(): number;
  randomHex(bytes: number): string;
  log?(message: string): void;
  setTimer(fn: () => void, ms: number): unknown;
  clearTimer(handle: unknown): void;
  userAgent?: string;
}

export interface QueuedEvent {
  name: string;
  ts: number;
  url: string;
  referrer?: string;
  dedupe_id: string;
  value?: number;
  currency?: string;
  params: Record<string, unknown>;
  /** Internal: which install made it, so a batch never mixes installs. */
  _install: string;
}

interface Session {
  id: string;
  created: number;
}

const KEYS = {
  install: 'mb_install_v1',
  session: 'mb_session_v1',
  click: 'mb_click_v1',
  queue: 'mb_queue_v1',
  disabled: 'mb_disabled_v1',
  firstOpenPending: 'mb_first_open_v1',
  signedIn: 'mb_signed_in_v1',
};

/** The param the website's loader uses for lk('visitor', {signed_in}); the server reads it. */
export const SIGNED_IN_PARAM = 'lc_signed_in';

export class Client {
  private env: Env;
  private app: AppInfo | null = null;
  private pixelKey = '';
  private opts: Required<Options> = {
    endpoint: DEFAULT_ENDPOINT,
    flushIntervalSeconds: 10,
    maxBatchSize: 20,
    trackAppOpens: true,
    debug: false,
  };
  private started = false;
  private disabled = false;
  /** true / false once the app has said; null while it has not (SPEC.md, setSignedIn). */
  private signedIn: boolean | null = null;
  private signedInSet = false;
  private installId = '';
  private session: Session | null = null;
  private click: StoredClick | null = null;
  private queue: QueuedEvent[] = [];
  private currentPath = '';
  private lastPath = '';
  private sending = false;
  private inflight: Promise<void> | null = null;
  private backoffMs = 0;
  private retryAt = 0;
  private timer: unknown = null;
  private backgroundedAt = 0;
  private ready: Promise<void> = Promise.resolve();
  private loaded = false;
  /** Calls made before the stored state finished loading, replayed in order after it. */
  private early: Array<() => void> = [];

  constructor(env: Env) {
    this.env = env;
  }

  /** Once, as the app launches. Calls before it are dropped; a second call is ignored. */
  start(pixelKey: string, app: AppInfo, options: Options = {}): Promise<void> {
    if (this.started) return this.ready;
    if (!UUID_RE.test(pixelKey || '')) {
      this.log('start: pixelKey must be the pixel key from MarketingBase (a UUID).');
      return Promise.resolve();
    }
    this.started = true;
    this.pixelKey = pixelKey;
    this.app = app;
    this.opts = { ...this.opts, ...stripUndefined(options) };
    this.opts.maxBatchSize = Math.max(1, Math.min(100, Math.floor(this.opts.maxBatchSize)));
    this.ready = this.load().then(() => this.afterLoad());
    return this.ready;
  }

  private async load() {
    const s = this.env.storage;
    this.disabled = (await s.get(KEYS.disabled)) === '1';
    let install = await s.get(KEYS.install);
    let firstOpen = (await s.get(KEYS.firstOpenPending)) === '1';
    if (!install || !/^i_[0-9a-f]{32}$/.test(install)) {
      install = 'i_' + this.env.randomHex(16);
      await s.set(KEYS.install, install);
      firstOpen = true;
      await s.set(KEYS.firstOpenPending, '1');
    }
    this.installId = install;
    this.session = parseJson<Session>(await s.get(KEYS.session));
    this.click = parseJson<StoredClick>(await s.get(KEYS.click));
    if (!this.signedInSet) {
      const stored = await s.get(KEYS.signedIn);
      if (!this.signedInSet) this.signedIn = stored === '1' ? true : stored === '0' ? false : null;
    }
    const queued = parseJson<QueuedEvent[]>(await s.get(KEYS.queue));
    this.queue = Array.isArray(queued) ? queued : [];
    this.loaded = true;
    if (firstOpen && !this.disabled) {
      this.enqueue('first_open', {});
      await s.remove(KEYS.firstOpenPending);
    }
  }

  private afterLoad() {
    if (this.disabled) return;
    if (this.opts.trackAppOpens) this.enqueue('app_open', {});
    for (const call of this.early.splice(0)) call();
    this.schedule(this.opts.flushIntervalSeconds * 1000);
  }

  screen(name: string, path?: string) {
    if (!this.started || this.disabled) return;
    if (!this.loaded) {
      this.early.push(() => this.screen(name, path));
      return;
    }
    const clean = (name || '').trim().slice(0, 120);
    if (!clean) return;
    const p = normalisePath(path || '/' + clean);
    if (this.currentPath) this.lastPath = this.currentPath;
    this.currentPath = p;
    this.enqueue('page_view', { screen: clean });
  }

  track(event: string, value?: number, currency?: string, params?: Record<string, unknown>) {
    if (!this.started || this.disabled) return;
    if (!this.loaded) {
      this.early.push(() => this.track(event, value, currency, params));
      return;
    }
    const name = (event || '').trim().slice(0, 120);
    if (!name) return;
    const extra: Partial<QueuedEvent> = {};
    if (typeof value === 'number' && isFinite(value)) extra.value = value;
    if (currency) extra.currency = String(currency).slice(0, 10).toUpperCase();
    this.enqueue(name, { ...(params || {}) }, extra);
  }

  handleDeepLink(url: string | null | undefined) {
    if (!url || !this.started) return;
    if (!this.loaded) {
      this.early.push(() => this.applyDeepLink(url));
      return;
    }
    this.applyDeepLink(url);
  }

  private applyDeepLink(url: string) {
    if (this.disabled || !this.app) return;
    const parsed = parseDeepLink(url);
    if (!parsed) return;
    const landing = `app://${this.app.id}${normalisePath(parsed.path)}${parsed.query ? '?' + parsed.query : ''}`;
    this.click = { ...parsed.click, landing_url: landing, ts: this.env.now() };
    this.env.storage.set(KEYS.click, JSON.stringify(this.click)).catch(() => {});
    this.enqueue('app_open', {}, { url: landing });
  }

  async setEnabled(enabled: boolean) {
    this.disabled = !enabled;
    if (this.disabled) {
      this.queue = [];
      this.env.clearTimer(this.timer);
      this.timer = null;
      await this.env.storage.set(KEYS.disabled, '1');
      await this.env.storage.remove(KEYS.queue);
    } else {
      await this.env.storage.remove(KEYS.disabled);
      if (this.started) this.schedule(this.opts.flushIntervalSeconds * 1000);
    }
  }

  /** Whether the person is signed in to the app: true at sign-in, false at sign-out, null when
   * the app cannot tell. Remembered across launches and put on every event after it, so
   * Analytics can split signed-in people from everyone else. May be called before start. */
  setSignedIn(signedIn: boolean | null) {
    const value = signedIn === true ? true : signedIn === false ? false : null;
    this.signedIn = value;
    this.signedInSet = true;
    const s = this.env.storage;
    (value === null ? s.remove(KEYS.signedIn) : s.set(KEYS.signedIn, value ? '1' : '0')).catch(() => {});
  }

  /** The app went to the background: send now. */
  onBackground() {
    this.backgroundedAt = this.env.now();
    this.flush();
  }

  /** The app came back: a new app_open after 30 seconds away. */
  onForeground() {
    if (!this.started || this.disabled) return;
    if (this.backgroundedAt && this.env.now() - this.backgroundedAt >= REOPEN_AFTER_MS
        && this.opts.trackAppOpens) {
      this.enqueue('app_open', {});
    }
    this.backgroundedAt = 0;
  }

  private sessionId(): string {
    const now = this.env.now();
    if (!this.session || now - this.session.created >= SESSION_MS || now < this.session.created) {
      this.session = { id: 's_' + this.env.randomHex(16), created: now };
      this.env.storage.set(KEYS.session, JSON.stringify(this.session)).catch(() => {});
    }
    return this.session.id;
  }

  private enqueue(name: string, params: Record<string, unknown>, extra: Partial<QueuedEvent> = {}) {
    if (!this.app) return;
    const now = this.env.now();
    const signed: Record<string, unknown> = this.signedIn === null ? {} : { [SIGNED_IN_PARAM]: this.signedIn ? '1' : '0' };
    const merged: Record<string, unknown> = { ...attributionParams(this.click, now), ...signed, ...params };
    merged.session_id = this.sessionId();
    const event: QueuedEvent = {
      name,
      ts: now,
      url: `app://${this.app.id}${this.currentPath || '/'}`,
      dedupe_id: uuid4(this.env.randomHex(16)),
      params: merged,
      _install: this.installId,
      ...extra,
    };
    if (name === 'page_view' && this.lastPath) event.referrer = `app://${this.app.id}${this.lastPath}`;
    this.queue.push(event);
    if (this.queue.length > QUEUE_CAP) this.queue.splice(0, this.queue.length - QUEUE_CAP);
    this.persist();
    if (this.opts.debug) this.log(`queued ${name} ${event.url}`);
    if (this.queue.length >= this.opts.maxBatchSize) this.flush();
  }

  private persist() {
    this.env.storage.set(KEYS.queue, JSON.stringify(this.queue)).catch(() => {});
  }

  private schedule(ms: number) {
    this.env.clearTimer(this.timer);
    this.timer = this.env.setTimer(() => {
      this.timer = null;
      this.flush().finally(() => {
        if (this.started && !this.disabled) this.schedule(this.opts.flushIntervalSeconds * 1000);
      });
    }, ms);
  }

  /** Send what is queued, one request at a time. Never throws. A call while a send is in
   * flight waits for it, then sends what was queued meanwhile. */
  flush(): Promise<void> {
    if (this.inflight) return this.inflight.then(() => this.flush());
    if (!this.started || this.disabled || !this.app || !this.installId) return Promise.resolve();
    if (this.env.now() < this.retryAt || !this.queue.length) return Promise.resolve();
    this.inflight = this.drain().finally(() => {
      this.inflight = null;
    });
    return this.inflight;
  }

  private async drain(): Promise<void> {
    this.sending = true;
    try {
      while (this.queue.length && !this.disabled) {
        const install = this.queue[0]._install;
        const batch: QueuedEvent[] = [];
        for (const e of this.queue) {
          if (e._install !== install) break;
          batch.push(e);
          if (batch.length >= this.opts.maxBatchSize) break;
        }
        const status = await this.send(batch, install);
        if (status === 'keep') {
          this.backoffMs = this.backoffMs ? Math.min(this.backoffMs * 2, MAX_BACKOFF_MS) : 2000;
          this.retryAt = this.env.now() + this.backoffMs;
          return;
        }
        this.backoffMs = 0;
        this.retryAt = 0;
        const sent = new Set(batch.map((e) => e.dedupe_id));
        this.queue = this.queue.filter((e) => !sent.has(e.dedupe_id));
        this.persist();
      }
    } finally {
      this.sending = false;
    }
  }

  private async send(batch: QueuedEvent[], install: string): Promise<'done' | 'keep'> {
    const app = this.app as AppInfo;
    const appBody: Record<string, unknown> = {
      ...stripUndefined(app),
      sdk: `rn/${SDK_VERSION}`,
      install_id: install,
    };
    if (batch.some((e) => e.name === 'first_open')) appBody.first_open = true;
    const body = JSON.stringify({
      pixel_key: this.pixelKey,
      app: appBody,
      events: batch.map(({ _install, ...rest }) => rest),
    });
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (this.env.userAgent) headers['User-Agent'] = this.env.userAgent;
    try {
      const status = await this.env.transport.post(this.opts.endpoint, body, headers);
      if (this.opts.debug) this.log(`sent ${batch.length} event(s): HTTP ${status}`);
      if (status >= 200 && status < 300) return 'done';
      if (status === 400 || status === 413) {
        this.log(`dropped ${batch.length} event(s) the server refused (HTTP ${status})`);
        return 'done';
      }
      return 'keep';
    } catch {
      return 'keep';
    }
  }

  private log(message: string) {
    if (this.env.log) this.env.log(`[MarketingBase] ${message}`);
  }

  /** For tests. */
  _state() {
    return { installId: this.installId, session: this.session, click: this.click, queue: this.queue,
      disabled: this.disabled, retryAt: this.retryAt };
  }
}

export function normalisePath(path: string): string {
  let p = (path || '/').trim();
  const q = p.search(/[?#]/);
  if (q >= 0) p = p.slice(0, q);
  if (!p.startsWith('/')) p = '/' + p;
  p = p.replace(/\/{2,}/g, '/');
  if (p.length > 1 && p.endsWith('/')) p = p.slice(0, -1);
  return p.slice(0, 500) || '/';
}

function uuid4(hex32: string): string {
  const h = hex32.padEnd(32, '0').slice(0, 32).split('');
  h[12] = '4';
  h[16] = '89ab'[parseInt(h[16], 16) % 4];
  const s = h.join('');
  return `${s.slice(0, 8)}-${s.slice(8, 12)}-${s.slice(12, 16)}-${s.slice(16, 20)}-${s.slice(20)}`;
}

function parseJson<T>(raw: string | null): T | null {
  if (!raw) return null;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return null;
  }
}

function stripUndefined<T extends object>(obj: T): Partial<T> {
  const out: Partial<T> = {};
  for (const [k, v] of Object.entries(obj)) {
    if (v !== undefined && v !== null && v !== '') (out as Record<string, unknown>)[k] = v;
  }
  return out;
}
