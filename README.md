<div align="center">

<img src="usageDirectPlus.svg" width="96" alt="UsageDirectPlus icon" />

# UsageDirectPlus Webhook

**Incremental, battery-friendly Android screen-time logging with opt-in HTTPS webhook sync.**

[![CI](https://github.com/linkdev2/UsageDirectPlus-Webhook/actions/workflows/ci.yml/badge.svg)](https://github.com/linkdev2/UsageDirectPlus-Webhook/actions/workflows/ci.yml)
[![License: GPL-3.0+](https://img.shields.io/badge/License-GPL--3.0%2B-blue.svg)](LICENSE)
[![Android API 26–34](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--34)-3DDC84.svg?logo=android&logoColor=white)](Application/build.gradle.kts)
[![Kotlin 2.0](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF.svg?logo=kotlin&logoColor=white)](gradle/libs.versions.toml)

</div>

A clean, modular fork of [colossalcap/UsageDirectPlus](https://github.com/colossalcap/UsageDirectPlus) that adds **opt-in incremental HTTPS webhook delivery** for exact foreground sessions (`usageIntervals`) and screen/unlock events (`screenEvents`), authenticated with `HMAC-SHA256` signatures and/or `Bearer` tokens.

> **Package identity:** `io.github.linkdev2.usagedirectplus` (debug: `io.github.linkdev2.usagedirectplus.debug`) — installs cleanly side-by-side with the upstream offline app.

---

## Quick Start

1. **Install the APK** — grab a signed build from **Releases** (or run the manual **Build APK** workflow in GitHub Actions).
2. **Grant permissions** — enable **Usage Access** when prompted, then open **Menu → Auto-export & Health** and set battery optimization to **Unrestricted** (especially important on Samsung One UI and ColorOS).
3. **Configure your webhook** — under **HTTPS Webhook Sync**, enter your `https://` endpoint, provide an **HMAC-SHA256 secret** (recommended), a **Bearer token**, or both, choose an interval (`6h`–`48h`), optionally enable **Wi-Fi only**, and toggle it on.
4. **Stand up a receiver** — follow **[docs/WEBHOOK_PROTOCOL.md](docs/WEBHOOK_PROTOCOL.md)** for the full specification, idempotent SQLite schema, and minimal Node.js / Python verification examples.

---

## Why This Fork Adds `INTERNET` Permission

The upstream projects intentionally omit network permissions for strict offline operation. This fork adds `INTERNET` and `ACCESS_NETWORK_STATE` solely to support **user-configured, opt-in HTTPS webhooks**:

| Guarantee | How It Is Enforced |
| :--- | :--- |
| **Opt-in by default** | Disabled on fresh installs; zero network traffic until you configure an endpoint and enable sync. |
| **HTTPS only in release** | `android:usesCleartextTraffic="false"` in `src/main/AndroidManifest.xml` plus strict scheme checks in validation and transport. `debug` builds allow local LAN/loopback `http://` only for testing (verified via `InetAddress`). |
| **No redirect leaks** | `HttpURLConnection.instanceFollowRedirects` is `false` so signatures and tokens are never forwarded. |
| **Backup exclusion** | Credentials, app rules, and the icon hash cache live in `webhook_sync.xml`, excluded from Android Auto Backup and device-transfer backups. |
| **Per-app privacy rules** | Exclude apps from ever leaving the device (`excludedPackages`) or flag them as `hiddenByUser` (`hiddenPackages`) so receivers handle them carefully. |
| **Opaque device ID** | New setups generate a random `dev_<12 hex>` ID (no IMEI, serial, or `ANDROID_ID`). |
| **Secret redaction** | Secrets are masked in UI inputs, omitted from logs/toasts/status strings, and redacted in `WebhookConfig.toString()`. |
| **Zero idle requests** | Uses composite cursors in Room; if no new non-excluded rows exist since the last sync, no HTTP call is made. |

---

## Webhook Payload Preview (`schemaVersion: 1`)

Each batch delivers up to `500` intervals and `500` screen events over `POST` with `X-Timestamp`, `X-Device-Id`, `X-Client-Version`, and `X-Signature` (`sha256=<HMAC-SHA256>`) and/or `Authorization: Bearer <token>`:

```json
{
  "schemaVersion": 1,
  "deviceId": "dev_9f3c2a1b4d5e",
  "sentAt": 1766960000000,
  "timezone": "America/Argentina/Buenos_Aires",
  "deviceMeta": {
    "manufacturer": "Google",
    "model": "Pixel 8",
    "androidVersion": "15",
    "sdkInt": 35
  },
  "appLabels": { "com.whatsapp": "WhatsApp" },
  "appMetadata": {
    "com.whatsapp": {
      "label": "WhatsApp",
      "isLauncher": false,
      "hasLaunchIntent": true,
      "isSystemApp": false,
      "hiddenByUser": false,
      "category": "social",
      "accentColor": "#25D366",
      "iconHash": "9f3c2a1b4d5e6f70",
      "iconWebpBase64": "UklGR..."
    }
  },
  "usageIntervals": [
    { "beginTime": 1766950000000, "endTime": 1766950600000, "applicationId": "com.whatsapp" }
  ],
  "screenEvents": [
    { "timestamp": 1766950000000, "eventType": 18 }
  ]
}
```

See **[docs/WEBHOOK_PROTOCOL.md](docs/WEBHOOK_PROTOCOL.md)** for retry semantics, cursor ordering, event codes (`15`–`18`), reference SQLite schema, and receiver code.

---

## Architecture & Highlights

- **Minimal fork surface** — webhook logic is isolated in `godau.fynn.usagedirectplus.webhook` (`HmacSigner`, `WebhookConfig`, `WebhookPayloadBuilder`, `WebhookTransport`, `WebhookSyncCoordinator`, `WebhookSyncWorker`) to keep future upstream merges straightforward.
- **Zero new runtime dependencies** — uses platform `HttpURLConnection`, `org.json`, and `javax.crypto.Mac` (smaller APK, simpler R8 rules).
- **Battery-friendly scheduling** — `WorkManager` periodic sync with `CONNECTED` / `UNMETERED` (Wi-Fi only) and `requiresBatteryNotLow` constraints, exponential backoff on transient errors (`429`, `5xx`, I/O), and `BootReceiver` recovery across reboots, updates, and time changes.
- **Room v10 SQLite database (forever retention)** — normalized app IDs, composite primary keys, full migration chain `v1 → v10`, and zero automatic data pruning.
- **Local sync, exports & charts** — 3-hour `UsageSyncWorker`, WAL-safe atomic SQLite/GZIP exports with `PRAGMA quick_check`, Background & Backup Health Card, daily/long-term/weekday charts, clock pie charts, and full-history `UsageTimelineChart` / `UnlockTimelineChart`.

### Database Schema (v10)

All historical rows are retained indefinitely (no schema changes from upstream):

| Table | Primary Key | Description |
| :--- | :--- | :--- |
| `apps` | `id` (`applicationId` UNIQUE) | Normalized package name dictionary |
| `usageStats` | `(day, appId)` | Daily aggregate foreground time per app (midnight-clamped) |
| `usageIntervals` | `(beginTime, appId)` | Raw per-session foreground intervals |
| `screenEvents` | `(timestamp, eventType)` | `15=SCREEN_ON`, `16=SCREEN_OFF`, `17=KEYGUARD_SHOWN`, `18=KEYGUARD_HIDDEN` |
| `lastUsed` | `appId` | Monotonic last-used timestamp per app |
| `colors` | `appId` | User-assigned app colors and chart sort priority |

---

## Building & Testing

### Locally (with Android SDK)

```bash
# Run JVM unit tests
./gradlew :Application:testDebugUnitTest

# Build Debug and Release (R8-minified) APKs
./gradlew :Application:assembleDebug :Application:assembleRelease
```

APK outputs: `Application/build/outputs/apk/debug/` and `Application/build/outputs/apk/release/`.

**Requirements:** JDK 17+, Android SDK with `compileSdk = 34`, Gradle 8.4+ (wrapper included).

### On GitHub Actions (no local Android SDK needed)

| Workflow | Trigger | Purpose |
| :--- | :--- | :--- |
| `ci.yml` | Push / PR to `main` | Runs unit tests and Debug/Release smoke builds |
| `ci-build.yml` + `ci-release.yml` | Push to `main` (conventional commits) | Bumps version, updates `CHANGELOG.md`, tags, and publishes signed GitHub Releases |
| `build-apk.yml` | Manual (`workflow_dispatch`) | Builds and uploads a `release` or `debug` APK artifact without creating a release |

See [docs/WEBHOOK_PROTOCOL.md](docs/WEBHOOK_PROTOCOL.md#building--signing-your-own-apk-via-github-actions) for keystore generation and required GitHub secrets.

---

## Credits & Upstream Lineage

This project builds on the work of the following upstream projects and contributors:

- **[colossalcap/UsageDirectPlus](https://github.com/colossalcap/UsageDirectPlus)** — ColorOS sync/export hardening, streamlined codebase, and strict test suite (direct fork base).
- **[aahmozart/UsageDirectPlus](https://github.com/aahmozart/UsageDirectPlus)** — Kotlin 2.0 modernization, Room v10 schema, `usageIntervals` / `screenEvents` tracking, and periodic SQLite exports.
- **[usageDirect](https://codeberg.org/fynngodau/usageDirect)** by **Fynn Godau** — original GPLv3+ screen-time tracker and visualization app.
- **[AOSP AppUsageStatistics](https://github.com/googlesamples/android-AppUsageStatistics)** — original Apache 2.0 base sample.
- **Libraries & artwork:** [SmartTabLayout](https://github.com/ogaclejapan/SmartTabLayout) (Apache 2.0), [Pikolo](https://github.com/madrapps/pikolo) (Apache 2.0), [chartDirect](https://codeberg.org/fynngodau/chartDirect) (MIT), and app icon by **m4TZ** (CC BY-SA).

## License

Licensed under the **GNU General Public License v3.0 or later** — see [LICENSE](LICENSE) for details.
