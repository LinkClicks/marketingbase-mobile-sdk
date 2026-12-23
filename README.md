# MarketingBase mobile SDK

Send your app's screens, events and deep-link attribution to your MarketingBase pixel, so app
users show up in Analytics beside your website visitors: installs, active users, retention,
top screens and revenue.

| Package | Folder | Install |
|---|---|---|
| React Native / Expo | [`react-native/`](react-native/) | `npx expo install @marketingbase/react-native @react-native-async-storage/async-storage` |
| iOS (Swift) | [`ios/`](ios/) | Swift Package Manager: this repository, product `MarketingBase` |
| Android (Kotlin) | [`android/`](android/) | `implementation("app.marketingbase:sdk:0.2.0")` |

Every package follows [SPEC.md](SPEC.md): the same calls, ids, attribution rules and wire format.

- **No advertising id.** No IDFA, no GAID, no App Tracking Transparency prompt.
- **Small and dependency-free:** URLSession on iOS, HttpURLConnection on Android, `fetch` in React Native.
- **Signed in or not:** `setSignedIn(true)` at sign-in and `false` at sign-out split Analytics
  into signed-in people and everyone else, as `lk('visitor', {signed_in})` does on a website.
- **Consent:** `setEnabled(false)` stops collection and deletes anything queued.

Your pixel key is on the pixel's Code tab in MarketingBase.

## Development

```bash
swift test                                   # iOS (runs on macOS)
cd react-native && npm test                  # React Native core
cd android && gradle testDebugUnitTest      # Android
```

## Releasing

A version number lives in five places; change them together:
- `Client.sdkVersion` (Swift);
- `Client.SDK_VERSION` and `version` in `android/build.gradle.kts`;
- `react-native/package.json`;
- `app_sdk.SDK_VERSION` in the API and `SDK_VERSION` in the website's `appSdkSnippets.js`.

**React Native (npm):** `cd react-native && npm publish --access public`. Add `--tag next` for
a beta.

**iOS (Swift Package Manager):** SwiftPM installs straight from this repository's git tags.
1. Push to `github.com/LinkClicks/marketingbase-mobile-sdk`, which must be public.
2. Tag the release with the plain version, no `v`: `git tag 0.2.0 && git push origin 0.2.0`.

**Android (Maven Central, `app.marketingbase:sdk`):**

One-time setup:
1. Sign in at central.sonatype.com and add the namespace `app.marketingbase`. Verify it with the
   DNS TXT record the Portal shows, on `marketingbase.app`.
2. Make a signing key and publish its public half:
   ```bash
   brew install gnupg
   gpg --quick-gen-key "MarketingBase <sdk@marketingbase.app>" ed25519 sign 3y
   gpg --keyserver hkps://keyserver.ubuntu.com --send-keys <KEY_ID>
   ```
3. Keep the key out of this repository: gpg keeps it, and signs for the build.

Each release:
1. Build the bundle:
   ```bash
   cd android
   export GPG_TTY=$(tty)
   echo ok | gpg --clearsign --local-user <KEY_ID> > /dev/null   # asks for the passphrase once
   gradle centralBundle -Psigning.gnupg.keyName=<KEY_ID>          # → build/central-bundle/marketingbase-android-<version>.zip
   ```
   The `echo` line unlocks the key in gpg's agent for a few minutes, so the build can sign
   without a prompt of its own. `centralBundle` refuses to build unsigned files, because
   Central rejects them. (On CI, pass the exported key as `ORG_GRADLE_PROJECT_signingInMemoryKey`
   and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword` instead.)
2. Upload the zip at central.sonatype.com → Publish Component.
3. Press Publish once it validates. Then wait until Maven Central serves it (the Portal shows the
   status) before switching the platform on below.

**After a platform is out,** add it to the API's `APP_SDK_PLATFORMS`, e.g.
`APP_SDK_PLATFORMS=react_native,ios,android`, and restart Daphne and the MCP server. The app
offers only the platforms listed there.

MIT licensed.
