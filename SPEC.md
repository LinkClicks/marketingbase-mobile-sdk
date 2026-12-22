# MarketingBase mobile SDK: the contract

Every SDK in this repo (React Native, iOS, Android) behaves as written here. The server side is
`api/conversions/app_events.py` and `context_docs/APP_ANALYTICS.md` in the API repo. Change
both together.

## Public API

The names and arguments are the same in each language, written the way that language writes
them.

| Call | What it does |
|---|---|
| `start(pixelKey, options?)` | Once, as the app launches. Loads or creates the install id and the session, sends `first_open` the first time ever, `app_open` every launch, and starts sending. Calling it again is ignored. |
| `screen(name, path?)` | One screen view (`page_view`). `path` is the route pattern, e.g. `/products/[id]`; without one it is `/` + `name`. |
| `track(event, value?, currency?, params?)` | A conversion or custom event. Use the website's names: `purchase`, `lead`, `add_to_cart`, `initiate_checkout`, `complete_registration`, `subscribe`, `start_trial`, `search`, `view_content`. |
| `handleDeepLink(url)` | Call with each URL that opens the app. Keeps its UTMs and ad click id (see Attribution). React Native does this on its own. |
| `setSignedIn(bool?)` | Whether the person is signed in to the app: `true` at sign-in, `false` at sign-out, `null`/`nil` when the app cannot tell. Remembered across launches and added to the params of every later event as `lc_signed_in: "1"` or `"0"` (the website loader's key), without overwriting a value the caller set. Not sent while unknown. May be called before `start`. |
| `setEnabled(bool)` | `false` stops collection, deletes queued events and is remembered across launches. Use it for consent. |
| `flush()` | Sends what is queued now. Rarely needed: the SDK flushes on its own. |

**Options:**

| Option | Default |
|---|---|
| `endpoint` | `https://pixel.marketingbase.app/c/` |
| `flushIntervalSeconds` | `10` |
| `maxBatchSize` | `20` (events per request; the server takes up to 100) |
| `trackAppOpens` | `true` |
| `debug` | `false` (logs what is sent) |

## Request

`POST <endpoint>`, `Content-Type: application/json`, and
`User-Agent: MarketingBase-SDK/<sdk version> (<platform> <os version>; <app id>/<app version>)`
where the platform allows setting it.

```json
{
  "pixel_key": "<uuid>",
  "app": {
    "platform": "ios",            // "ios" | "android"; required
    "id": "com.example.shop",     // bundle id / package name; required
    "version": "2.3.1",           // CFBundleShortVersionString / versionName
    "build": "45",                // CFBundleVersion / versionCode
    "os_version": "18.2",
    "model": "iPhone15,2",        // hardware model identifier, never a device name
    "sdk": "ios/0.2.0",           // "<sdk>/<version>": rn, ios, android
    "install_id": "i_<32 hex>",
    "first_open": true            // only on the batch that carries the first_open event
  },
  "events": [
    {
      "name": "page_view",
      "ts": 1766000000000,        // ms since epoch, when it happened on the device
      "url": "app://com.example.shop/products/[id]",
      "referrer": "app://com.example.shop/home",   // the previous screen; the server keeps it as params.previous_screen ("/home"), never as a traffic source
      "dedupe_id": "<uuid v4>",   // made once per event, sent unchanged on every retry
      "value": 19.99,             // conversions only
      "currency": "USD",          // conversions only
      "params": { "session_id": "s_<32 hex>", "screen": "Product", "...": "..." }
    }
  ]
}
```

**Event names the SDK sends on its own:**
- `first_open`: once per install.
- `app_open`: at `start`, and when the app returns from the background after 30 seconds or
  more.
- `page_view`: for `screen`.

**`url`** is always `app://<app id><path>`.
- **Screen views:** the screen's path.
- **`track` events:** the current screen's path, or `/` when there is none.
- **The `app_open` a deep link causes:** the link's path, plus only its UTM and click-id
  parameters (see Attribution).

**`params`:**
- `session_id` on every event.
- `screen` on screen views.
- The caller's `params` on `track`, which never overwrite `session_id`.
- The stored attribution keys (see Attribution).

## Ids

- **`install_id`:** `i_` plus 32 random hex characters, made the first time `start` runs and
  stored for good. It is not an advertising id: no IDFA, no GAID, no ATT prompt.
- **`session_id`:** `s_` plus 32 random hex characters, stored with the time it was made and
  replaced after 24 hours. Same rule as the web loader's `lc_sess_v1`, so visitor counts mean
  the same on web and app.
- **`dedupe_id`:** a UUID v4 per event. The server keeps one row per pixel and `dedupe_id`,
  so a retried batch never counts twice.

## Attribution (what a deep link carries)

`handleDeepLink(url)` reads the link's query string, matching keys case-insensitively.

**Click ids**, first match in this order: `gclid`, `gbraid`, `wbraid`, `fbclid`, `ttclid`,
`msclkid`, `li_fat_id`, `li_click_id`, `liclid`, `epik`, `pinclid`, `pclid`, `twclid`,
`ScCid`, `rdt_cid`.

**UTMs:** `utm_source`, `utm_medium`, `utm_campaign`, `utm_term`, `utm_content`.

When the link has any of these, the SDK:
1. Stores `{click_id, click_src, utm_*, landing_url, ts}` for 30 days, replacing an older one.
   `click_src` is the parameter's lower-case name.
2. Sends an `app_open` whose `url` is `app://<app id><link path>?<those parameters only>`.
   Every other parameter is dropped, because deep links can carry tokens.
3. Adds `click_id`, `click_src`, `utm_*` and `landing_url` to the params of every event until
   the 30 days are up, without overwriting params the caller set.

A link with none of them changes nothing.

## Sending

- **Queue:** events are saved on the device as soon as they are made, in a queue capped at
  1,000. The oldest are dropped first.
- **When it sends:** every `flushIntervalSeconds`, when the queue reaches `maxBatchSize`, and
  when the app goes to the background.
- **One request at a time.** A request holds at most `maxBatchSize` events, all from one
  `install_id`.
- **Answers:**
  - **2xx:** delete the batch.
  - **400 or 413:** delete the batch. It will never be accepted, and retrying it forever
    would block the queue.
  - **429, 5xx or no network:** keep the batch and wait 2s, 4s, 8s… up to 5 minutes.
- **Never on the main thread.** An error never reaches the app.

## Privacy

- No advertising id, no IDFV, no device name, no contacts or location. The IP address is the
  connection's, as on the web.
- **iOS** ships `PrivacyInfo.xcprivacy`:
  - collected data: product interaction and purchase history, for analytics, not linked to
    identity, not used for tracking;
  - required-reason API: UserDefaults (`CA92.1`).
- **Android** needs only `INTERNET`.
- `setEnabled(false)` is the consent switch. Nothing is sent while it is off.
