# NetWatch

**Watch your internet while the app is open — by Mhtidap**

NetWatch is an Android app that monitors your internet connection, records
disconnections (when they started and how long they lasted), measures your
speed, and turns it all into statistics and a PDF report you can show your
provider. It is built for Morocco first: full English, French, formal Arabic
and Moroccan Darija (الدارجة المغربية) interfaces, with right-to-left layout
for Arabic and Darija.

![NetWatch icon](docs/icon-512.png)

> ## ⚠️ Important: foreground-only monitoring
>
> **Monitoring works only while NetWatch is open on screen. It stops when you
> close the app.**
>
> There is no background service and no persistent notification. Nothing is
> measured or recorded while the app is closed, and daily/weekly summaries
> are shown when you open the app — no notification is sent while it is
> closed. Keep NetWatch open during the period you want to measure (for
> example, while you work, study, or wait for a technician). Statistics and
> uptime only ever count time when monitoring was on **and** the app was
> open, so the numbers never pretend to cover time nobody measured.

## Features

- **Live connection status** — online, offline, "WiFi connected, no
  internet", or no network, with connection type (WiFi / mobile data /
  Ethernet) and last-check time.
- **Outage recording** — start/stop monitoring with one tap; every detected
  disconnection is saved with its start, end, duration and network type.
- **Statistics** — outages, total downtime, average and longest outage,
  uptime percentage and a 0–100 stability score for today, 7 days or
  30 days, with a downtime chart.
- **Speed test** — download, upload, ping and jitter, with a gauge, test
  history, and latest/average/best comparison.
- **Connection quality check** — availability, latency, jitter, packet loss
  and WiFi signal (SSID, band, strength) with a plain-language verdict.
- **Outage history** — filter by period, search, delete single records, and
  export as JSON or CSV.
- **My provider** — save your subscription (provider, advertised speed,
  price, type) and compare it with your measured speeds.
- **PDF reports** — create a report of outages and stability for the last
  7, 30 or 90 days to share with your provider.
- **Assistant** — step-by-step fixes for common problems: disconnections,
  high ping, frequent drops, slow internet, "WiFi but no internet", and DNS
  problems.
- **Alerts** — optional notifications when the internet cuts, when it
  returns (with the outage duration), or when an outage runs long — while
  the app is open. Daily and weekly summaries appear when you open the app.
- **Four complete languages** — English, Français, العربية, الدارجة
  المغربية (295 UI strings each, exact key parity, RTL where needed).
- **Light, dark and system themes**, soft-blue design.
- **Private by design** — no accounts, no WiFi passwords, data stored only
  on your device. See [Privacy](#privacy).

## Screenshots

| Dashboard | Statistics | Speed test |
|---|---|---|
| ![Dashboard](docs/screenshots/01-dashboard.png) | ![Statistics](docs/screenshots/02-statistics.png) | ![Speed test](docs/screenshots/03-speed.png) |

| Quality & history | Darija (RTL) | Dark mode |
|---|---|---|
| ![Quality and history](docs/screenshots/04-quality-history.png) | ![Moroccan Darija RTL](docs/screenshots/05-darija-rtl.png) | ![Dark mode](docs/screenshots/06-dark-mode.png) |

Sample values are shown in the screenshots. The Google Play feature graphic
is at [`docs/feature-graphic-1024x500.png`](docs/feature-graphic-1024x500.png).

## Install the APK

1. Download the latest `NetWatch-*.apk` from this repository's
   [Releases](../../releases) page.
2. Open it on your Android phone. If Android asks, allow installs from your
   browser or file manager ("Install unknown apps") for that one app.
3. Open NetWatch, pick your language, and tap **Start monitoring** — then
   keep the app open while you want it to watch your connection.

No account is needed. NetWatch never asks for your WiFi password.

## Build from source

### Web UI + logic tests (no Android toolchain needed)

The interface and all measurement logic live in `web/` as plain HTML, CSS
and JavaScript modules — no build step, no dependencies.

```bash
npm test          # Node's built-in test runner, tests/logic.test.mjs
```

You can also open `web/index.html` in a desktop browser to preview the UI.
Live monitoring needs the Android app, so the browser preview shows an
honest "open in the Android app" state instead of invented values.

### Android app (Gradle)

The Android shell in `android/` is a Kotlin WebView wrapper around `web/`
with a native bridge for real measurements. With Android Studio, open the
`android/` folder and run the `app` configuration. From the command line,
with a JDK and the Android SDK installed:

```bash
cd android
gradle assembleDebug      # debug APK (or use Android Studio)
gradle assembleRelease    # release APK (sign with your own key)
```

The debug APK is written to
`android/app/build/outputs/apk/debug/app-debug.apk`.

### Manual build (no Gradle)

If Gradle cannot run in your environment, use the included manual pipeline
(dependency resolution, manifest merging, `aapt2`, Kotlin, `d8`, `zipalign`,
`apksigner`):

```bash
python3 android/scripts/build-manual.py
# -> android/build/outputs/NetWatch-1.0.0-TEST-ads.apk
```

It produces a debug-signed APK suitable
for direct installation and testing; use a proper release keystore for any
store submission, and keep that keystore out of this repository.

## Ads (AdMob) and Premium

The free version shows Google AdMob ads. **This repository only contains
Google's official TEST ad IDs** — never real ones:

| Unit | Google test ID |
|---|---|
| App ID | `ca-app-pub-3940256099942544~3347511713` |
| Banner | `ca-app-pub-3940256099942544/6300978111` |
| Interstitial | `ca-app-pub-3940256099942544/1033173712` |

Test ads are clearly labelled "Test Ad" by Google and earn nothing. To ship
with real ads:

1. Create the app and ad units in your own AdMob account.
2. Pass the real IDs at build time only — Gradle:
   `gradle assembleRelease -PadmobAppId=... -PadmobBannerId=... -PadmobInterstitialId=...`,
   or manual build env vars `ADMOB_APP_ID` / `ADMOB_BANNER_ID` /
   `ADMOB_INTERSTITIAL_ID`. Without them the build falls back to test IDs.
3. Never commit real ad IDs, and never click real ads in your own app.

A Premium "remove ads" screen is included, but **billing is deferred**: the
screen honestly states that purchases will be handled by Google Play and
takes no payment. No purchase flow is active in this build.

## Permissions

| Permission | Why |
|---|---|
| Internet / network state | Check connectivity, run speed and quality tests |
| WiFi state | Show connection type, band and signal strength |
| Notifications | Alert you (while the app is open) when the internet cuts or returns |
| Location (optional) | Android requires it to reveal the WiFi network name (SSID). NetWatch does not track or store your location; deny it and everything else still works |

## Privacy

- No accounts, and NetWatch never asks for or stores WiFi passwords.
- Outage history, speed tests, provider details and settings are stored
  **only on your device** and can be deleted at any time.
- Monitoring only checks whether the internet is reachable, only while the
  app is open. It does not read your messages, files or browsing.
- Speed tests exchange test data with Cloudflare's measurement servers to
  measure download, upload and ping; no personal files are sent.
- Reports and exports are created on your device and shared only when you
  choose to share them.
- The free version shows AdMob ads, which may use your advertising ID; you
  can reset or limit this in Android settings.

Full policy: [`docs/privacy-policy.html`](docs/privacy-policy.html).

## Languages

English, Français, العربية (formal Arabic) and الدارجة المغربية
(Moroccan Darija in Arabic script). All four have identical key sets
(295 strings), enforced by the test suite, and Arabic/Darija use a full
right-to-left layout.

## Architecture

```
web/            UI: 12 screens (onboarding + dashboard, statistics, speed,
                quality, history, provider, reports, assistant, more,
                settings, premium, privacy)
  index.html    Screen markup, data-i18n attributes
  css/style.css Soft-blue design system, light + dark themes, RTL support
  js/app.js     Screen logic; talks to Android only via the native bridge
  js/logic.js   Pure measurement/statistics logic (unit-tested)
  js/i18n.js    en / fr / ar / ary translations (295 keys each)
  js/native.js  Bridge contract: NetWatchNative.call(action, json, callbackId)
  js/store.js   localStorage: language, theme, onboarding flag only
android/        Kotlin WebView shell + native bridge (real measurements,
                local storage of outages/tests/provider/settings, ads)
tests/          Node tests for logic, i18n parity and static wiring
docs/           Privacy policy, icon, feature graphic, screenshots
```

The web UI never fakes data: when the native bridge is absent (desktop
browser), native-only actions show an "open in the Android app" state.
All monitoring data lives on the native side, on the device.

## Limitations

- **Foreground-only monitoring** (see the box at the top): closing the app
  stops monitoring; outages that happen while it is closed are not
  recorded, and summaries are shown on app open rather than pushed.
- Short cuts between checks can be missed; a shorter check interval
  (15/30/60 s) catches shorter cuts at a small battery cost.
- Speed results depend on WiFi signal, distance, time of day and other
  devices; compare several tests near the router before concluding your
  provider is at fault.
- Ads use Google TEST IDs in this repository, and Premium billing is not
  active yet (see above).

## License

[MIT](LICENSE) © Mhtidap (Farok).
