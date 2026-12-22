// The SDK's behaviour against SPEC.md, with fake storage, network and clock.
const test = require('node:test');
const assert = require('node:assert/strict');

const { Client, SESSION_MS, QUEUE_CAP } = require('../build-test/core');
const { parseDeepLink, attributionParams } = require('../build-test/attribution');

const KEY = '11111111-2222-4333-8444-555555555555';
const APP = { platform: 'android', id: 'com.example.shop', version: '1.2.0', build: '7', os_version: '14' };

function makeEnv({ statuses = [], store = {} } = {}) {
  let clock = 1_766_000_000_000;
  let counter = 0;
  const sent = [];
  const timers = [];
  const env = {
    storage: {
      get: async (k) => (k in store ? store[k] : null),
      set: async (k, v) => { store[k] = v; },
      remove: async (k) => { delete store[k]; },
    },
    transport: {
      post: async (url, body, headers) => {
        sent.push({ url, body: JSON.parse(body), headers });
        const next = statuses.length ? statuses.shift() : 200;
        if (next === 'offline') throw new Error('offline');
        return next;
      },
    },
    now: () => clock,
    randomHex: (bytes) => (++counter).toString(16).padStart(bytes * 2, '0'),
    setTimer: (fn, ms) => { timers.push({ fn, ms }); return timers.length; },
    clearTimer: () => {},
  };
  return { env, sent, store, timers, advance: (ms) => { clock += ms; } };
}

async function started(opts = {}, setup = {}) {
  const t = makeEnv(setup);
  const client = new Client(t.env);
  await client.start(KEY, APP, { maxBatchSize: 50, ...opts });
  return { ...t, client };
}

test('first start sends first_open then app_open, with a lasting install id', async () => {
  const { client, sent, store } = await started();
  await client.flush();
  const body = sent[0].body;
  assert.equal(body.pixel_key, KEY);
  assert.deepEqual(body.events.map((e) => e.name), ['first_open', 'app_open']);
  assert.match(body.app.install_id, /^i_[0-9a-f]{32}$/);
  assert.equal(body.app.first_open, true);
  assert.equal(body.app.sdk, 'rn/0.2.0');
  assert.equal(body.app.platform, 'android');

  // A second launch on the same storage: same install, no first_open.
  const again = makeEnv({ store });
  const client2 = new Client(again.env);
  await client2.start(KEY, APP, {});
  await client2.flush();
  assert.equal(again.sent[0].body.app.install_id, body.app.install_id);
  assert.deepEqual(again.sent[0].body.events.map((e) => e.name), ['app_open']);
  assert.equal(again.sent[0].body.app.first_open, undefined);
});

test('a bad pixel key starts nothing', async () => {
  const t = makeEnv();
  const client = new Client(t.env);
  await client.start('not-a-key', APP, {});
  client.screen('Home');
  await client.flush();
  assert.equal(t.sent.length, 0);
});

test('screens are page_views with app:// urls, the previous screen as referrer', async () => {
  const { client, sent } = await started({ trackAppOpens: false });
  client.screen('Home');
  client.screen('Product', '/products/[id]?x=1');
  client.track('purchase', 19.99, 'usd', { order_id: 'A-1', session_id: 'mine' });
  await client.flush();
  const events = sent[0].body.events.filter((e) => e.name !== 'first_open');
  assert.deepEqual(events.map((e) => [e.name, e.url]), [
    ['page_view', 'app://com.example.shop/Home'],
    ['page_view', 'app://com.example.shop/products/[id]'],
    ['purchase', 'app://com.example.shop/products/[id]'],
  ]);
  assert.equal(events[1].referrer, 'app://com.example.shop/Home');
  assert.equal(events[1].params.screen, 'Product');
  assert.equal(events[2].value, 19.99);
  assert.equal(events[2].currency, 'USD');
  assert.equal(events[2].params.order_id, 'A-1');
  // The caller cannot overwrite the session.
  assert.match(events[2].params.session_id, /^s_[0-9a-f]{32}$/);
  assert.equal(new Set(events.map((e) => e.dedupe_id)).size, 3);
  assert.match(events[0].dedupe_id, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
});

test('calls made before loading finished are kept, in order', async () => {
  const t = makeEnv();
  const client = new Client(t.env);
  const ready = client.start(KEY, APP, { trackAppOpens: false, maxBatchSize: 50 });
  client.screen('Home');
  client.track('lead');
  await ready;
  await client.flush();
  const names = t.sent[0].body.events.map((e) => e.name);
  assert.deepEqual(names, ['first_open', 'page_view', 'lead']);
  const installs = new Set(t.sent.map((s) => s.body.app.install_id));
  assert.equal(installs.size, 1);
});

test('the session lasts 24 hours, then a new one starts', async () => {
  const { client, sent, advance } = await started({ trackAppOpens: false });
  client.screen('A');
  advance(SESSION_MS - 1000);
  client.screen('B');
  advance(2000);
  client.screen('C');
  await client.flush();
  const ids = sent[0].body.events.filter((e) => e.name === 'page_view').map((e) => e.params.session_id);
  assert.equal(ids[0], ids[1]);
  assert.notEqual(ids[1], ids[2]);
});

test('a deep link keeps its click and UTMs for 30 days and drops everything else', async () => {
  const { client, sent, advance } = await started({ trackAppOpens: false });
  client.handleDeepLink('https://shop.example.com/products/42?utm_source=tiktok&utm_campaign=xmas&ttclid=E.C.P.abc&token=SECRET');
  client.screen('Product', '/products/[id]');
  advance(31 * 86400000);
  client.screen('Home');
  await client.flush();
  const events = sent[0].body.events.filter((e) => e.name !== 'first_open');
  const open = events[0];
  assert.equal(open.name, 'app_open');
  assert.equal(open.url, 'app://com.example.shop/products/42?utm_source=tiktok&utm_campaign=xmas&ttclid=E.C.P.abc');
  assert.ok(!JSON.stringify(sent).includes('SECRET'));
  assert.equal(events[1].params.click_id, 'E.C.P.abc');
  assert.equal(events[1].params.click_src, 'ttclid');
  assert.equal(events[1].params.utm_source, 'tiktok');
  assert.equal(events[2].params.click_id, undefined);
});

test('a link without attribution changes nothing', async () => {
  const { client, sent } = await started({ trackAppOpens: false });
  client.handleDeepLink('myapp://settings?tab=billing');
  await client.flush();
  assert.deepEqual(sent[0].body.events.map((e) => e.name), ['first_open']);
});

test('parseDeepLink: custom schemes, case-insensitive keys, Snapchat', () => {
  const p = parseDeepLink('myapp://products/42?ScCid=abc&UTM_SOURCE=snap');
  assert.equal(p.path, '/products/42');
  assert.equal(p.click.click_id, 'abc');
  assert.equal(p.click.click_src, 'sccid');
  assert.equal(p.click.utm_source, 'snap');
  assert.equal(parseDeepLink('https://x.com/'), null);
  assert.deepEqual(attributionParams(null, 0), {});
});

test('5xx and no network keep the batch and back off; 400 drops it', async () => {
  const { client, sent, advance } = await started({ trackAppOpens: false }, { statuses: [503, 'offline', 400, 200] });
  client.screen('Home');
  await client.flush();                 // 503: kept
  assert.equal(client._state().queue.length, 2);
  await client.flush();                 // inside the 2s backoff: not sent
  assert.equal(sent.length, 1);
  advance(2001);
  await client.flush();                 // offline: kept, backoff 4s
  assert.equal(client._state().queue.length, 2);
  advance(4001);
  await client.flush();                 // 400: dropped
  assert.equal(client._state().queue.length, 0);
  assert.equal(sent.length, 3);
  // The same events, the same dedupe ids, on every retry.
  assert.deepEqual(sent[0].body.events.map((e) => e.dedupe_id), sent[2].body.events.map((e) => e.dedupe_id));
});

test('the queue survives a restart and is capped', async () => {
  const { client, store } = await started({ trackAppOpens: false }, { statuses: Array(5).fill(503) });
  for (let i = 0; i < QUEUE_CAP + 10; i++) client.track('custom_tap');
  await new Promise((r) => setImmediate(r));
  const saved = JSON.parse(store.mb_queue_v1);
  assert.equal(saved.length, QUEUE_CAP);
  const next = new Client(makeEnv({ store }).env);
  await next.start(KEY, APP, { trackAppOpens: false });
  assert.equal(next._state().queue.length, QUEUE_CAP);
});

test('setEnabled(false) deletes the queue, sends nothing and is remembered', async () => {
  const { client, sent, store } = await started({ trackAppOpens: false });
  client.screen('Home');
  await client.setEnabled(false);
  client.screen('Other');
  await client.flush();
  assert.equal(sent.length, 0);
  assert.equal(store.mb_queue_v1, undefined);
  const next = makeEnv({ store });
  const c2 = new Client(next.env);
  await c2.start(KEY, APP, {});
  c2.screen('X');
  await c2.flush();
  assert.equal(next.sent.length, 0);
});

test('app_open again only after 30 seconds in the background', async () => {
  const { client, sent, advance } = await started();
  client.onBackground();
  advance(10_000);
  client.onForeground();
  client.onBackground();
  advance(31_000);
  client.onForeground();
  await client.flush();
  const opens = sent.flatMap((s) => s.body.events).filter((e) => e.name === 'app_open');
  assert.equal(opens.length, 2);
});

test('a batch never mixes installs and is never bigger than maxBatchSize', async () => {
  const { client, sent } = await started({ trackAppOpens: false, maxBatchSize: 3 });
  for (let i = 0; i < 7; i++) client.track('custom_tap');
  await client.flush();
  assert.ok(sent.every((s) => s.body.events.length <= 3));
  assert.equal(sent.flatMap((s) => s.body.events).length, 8);
});

test('setSignedIn puts lc_signed_in on every later event and is remembered', async () => {
  const { client, sent, store } = await started();
  client.screen('Home');                        // not said yet: no flag
  client.setSignedIn(true);
  client.screen('Account');
  client.track('purchase', 5, 'USD', { lc_signed_in: '0' });  // the caller's own value wins
  await client.flush();
  const events = sent[0].body.events;
  const home = events.find((e) => e.url.endsWith('/Home'));
  const account = events.find((e) => e.url.endsWith('/Account') && e.name === 'page_view');
  const purchase = events.find((e) => e.name === 'purchase');
  assert.equal('lc_signed_in' in home.params, false);
  assert.equal(account.params.lc_signed_in, '1');
  assert.equal(purchase.params.lc_signed_in, '0');

  // Next launch: still signed in, from the first event on.
  const again = makeEnv({ store });
  const client2 = new Client(again.env);
  await client2.start(KEY, APP, {});
  await client2.flush();
  assert.equal(again.sent[0].body.events[0].params.lc_signed_in, '1');

  // Signed out, then unknown.
  client2.setSignedIn(false);
  client2.screen('Home');
  client2.setSignedIn(null);
  client2.screen('About');
  await client2.flush();
  const [out, unknown] = again.sent[1].body.events;
  assert.equal(out.params.lc_signed_in, '0');
  assert.equal('lc_signed_in' in unknown.params, false);
  assert.equal(store.mb_signed_in_v1, undefined);
});

test('setSignedIn before start applies from the first event', async () => {
  const t = makeEnv({ store: { mb_signed_in_v1: '0' } });
  const client = new Client(t.env);
  client.setSignedIn(true);                     // beats what was stored
  await client.start(KEY, APP, {});
  await client.flush();
  assert.deepEqual(t.sent[0].body.events.map((e) => e.params.lc_signed_in), ['1', '1']);
});
