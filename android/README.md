# NetWatch — Android

Native Android shell (brand: Mhtidap). Package `com.yazid882.netwatch`,
version 1.0.0 (versionCode 1), minSdk 26, target/compile SDK 36.

## Foreground-only monitoring (by design)

There is **no foreground service, no boot receiver and no background
scheduling**. Monitoring runs only while the Activity is alive:
`ConnectivityManager.NetworkCallback` + periodic HTTPS `generate_204`
probes (Google, Cloudflare fallback) at the configured interval, with a
2-failure debounce before an outage is recorded. If the app is closed or
Android kills the process, monitoring stops and outages in that time are
**not** recorded — the UI, notifications, exports and PDF report all say
so. Daily/weekly summaries are checked on app open and on monitoring
start, never in the background.

## How it works

- Single Kotlin `MainActivity` hosting a WebView. The web app in `../web`
  is copied to `app/src/main/assets/` by `scripts/sync-assets.sh` and
  served by a custom `shouldInterceptRequest` handler over
  `https://appassets.androidplatform.net/assets/` — **no androidx.webkit**
  (that dependency crashed Calcul-crypto v1.0.0 on launch in the
  manually-built APK).
- Edge-to-edge insets padding, adaptive icon (radar/WiFi arcs + pulse on
  blue), crash-log recorder dialog on next launch after a crash.
- Native bridge `window.NetWatchNative.call(action, paramsJson, callbackId)`
  → `window.__nwCallback(callbackId, jsonString)` with
  `{ok:true,data}` / `{ok:false,error,message}`; events via
  `window.__nwEvent(jsonString)` (`{type:"status",...}`,
  `{type:"speed",phase,progress,currentMbps}`).
- Actions: `getStatus`, `startMonitoring`, `stopMonitoring`,
  `getOutages`, `deleteOutage`, `clearHistory`, `getSpeedHistory`,
  `deleteSpeedTest`, `clearSpeedHistory`, `speedTest`,
  `cancelSpeedTest`, `qualityCheck`, `getProvider`, `saveProvider`,
  `deleteProvider`, `exportData` (JSON/CSV), `generatePdfReport`,
  `getSettings`, `saveSettings`, `requestPermissions`
  (`notifications`|`wifi`), `showInterstitial`, `openWifiSettings`,
  `openAppSettings`, `appInfo`.
- Storage: SQLite (`netwatch.db`: outages, speed_tests, provider, meta
  monitoringSince/lastCheck/summary bookkeeping) + SharedPreferences
  settings. Everything stays on-device.
- Speed test = real measurements against `speed.cloudflare.com`
  (`__down`/`__up`, adaptive sizes) + TCP-connect ping to 1.1.1.1:443,
  saved to history. Quality check = 10 TCP pings (latency/jitter/loss)
  + Wi-Fi RSSI/band/SSID.
- Notifications (while running): disconnect / recovery / long-outage /
  daily+weekly summary channels, localized en/fr/ar/ary (Moroccan
  Darija) from `settings.language`.
- Export/PDF: saved to Downloads (MediaStore API 29+, app Downloads dir
  below) and shared via the system share sheet through the app's own
  read-only `ShareProvider` (no AndroidX FileProvider). PDF is rendered
  with `PdfDocument`, localized labels, foreground-only limitation note.

## Permissions

INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE (probes/monitoring/
Wi-Fi info), POST_NOTIFICATIONS (alerts, API 33+ runtime),
NEARBY_WIFI_DEVICES (`neverForLocation`, API 33+, unlocks SSID),
ACCESS_FINE_LOCATION with `maxSdkVersion=32` (SSID on older Android only;
no location permission at all on Android 13+), AD_ID (AdMob). Nothing is
requested at startup — only via the bridge after the web UI explains why.
No FOREGROUND_SERVICE / RECEIVE_BOOT_COMPLETED / WAKE_LOCK / exact-alarm
permission, matching the foreground-only design: the WorkManager/Room
components and permissions that the AdMob dependency graph would merge
in (SystemForegroundService, boot RescheduleReceiver, …) are stripped
with `tools:node="remove"` in the app manifest. The only service left
in the merged manifest is the AdMob SDK's own `AdService`, which is not
a foreground service. ACCESS_ADSERVICES_* / AD_ID come from AdMob.

## Ads (AdMob) — TEST IDs only in this build

- SDK `com.google.android.gms:play-services-ads:25.5.0`; adaptive banner
  below the WebView (collapses on no-fill, retry with backoff), preloaded
  interstitial shown only via bridge request, max once per 3 minutes,
  never during a speed test, never for premium. Init is try/catch guarded.
- **Current IDs are Google's sample/test IDs** (app
  `ca-app-pub-3940256099942544~3347511713`, banner `…/6300978111`,
  interstitial `…/1033173712`). Safe to click; no revenue.
- Real release: create the NetWatch app + banner + interstitial units in
  AdMob, then build with real IDs — Gradle:
  `-PadmobAppId=… -PadmobBannerId=… -PadmobInterstitialId=…`, or manual:
  `ADMOB_APP_ID=… ADMOB_BANNER_ID=… ADMOB_INTERSTITIAL_ID=… python3 scripts/build-manual.py`.
  Real IDs are never committed to source. Never click ads in a real-ads
  build (invalid clicks can suspend AdMob).
- Premium flag: `settings.premium` (SharedPreferences); when true, banner
  hidden and interstitials skipped, applied live on save. **Play Billing
  is deliberately deferred to the Play release** to reduce launch risk —
  it will set this flag; ad gating already honours it.

## Build

Gradle (Android Studio): open `android/`, run `bash scripts/sync-assets.sh`
after web changes, then `assembleDebug` (AGP 8.13.2, Kotlin 2.3.21, JDK 17).

Manual (no Gradle daemon, as in this VM):

```bash
bash android/scripts/sync-assets.sh
python3 android/scripts/build-manual.py
# → android/build/outputs/NetWatch-1.0.0-TEST-ads.apk (debug-signed)
```

Manual pipeline resolves the ads dependency graph from Google Maven/Maven
Central, merges manifests, aapt2, Kotlin 2.3.21, d8 multidex, zipalign,
debug-signs with `~/workspace/.toolchains/debug.keystore` (override with
`DEBUG_KEYSTORE`). Debug-signed APKs install directly but are **not**
Play-uploadable; Play needs Farok's own upload key.
