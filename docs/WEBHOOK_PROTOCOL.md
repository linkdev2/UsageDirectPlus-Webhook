# HTTPS Webhook Protocol (`schemaVersion: 1`)

This fork of **UsageDirectPlus** adds optional, incremental HTTPS webhook delivery for `usageIntervals`, `screenEvents`, device metadata, and native Android app metadata so you can ingest mobile screen-time history directly into any backend (Node.js, FastAPI, Go, Home Assistant, n8n, SQLite, PostgreSQL, etc.).

## Security & Privacy Guarantees

- **Opt-in only:** Disabled by default. No network request is made until you configure an endpoint URL, at least one credential, and enable periodic sync (or tap **Sync webhook now**).
- **HTTPS enforced in `release`:** `android:usesCleartextTraffic="false"` is kept in `Application/src/main/AndroidManifest.xml`, and both configuration validation and `HttpsWebhookTransport` reject non-`https://` URLs in release builds.
- **Opaque device identifier:** New installations automatically generate a random `dev_<12 hex>` identifier (via `SecureRandom`) instead of sending hardware identifiers (`IMEI`, serial, `ANDROID_ID`). Device model info lives separately in optional `deviceMeta`.
- **No credential forwarding on redirects:** `HttpURLConnection.instanceFollowRedirects` is set to `false`.
- **Backup exclusion:** Credentials, app rules, and the icon hash cache live in a dedicated `SharedPreferences` file (`webhook_sync.xml`) excluded from Android Auto Backup and device-transfer backups (`backup_rules.xml`, `data_extraction_rules.xml`).
- **Redacted diagnostics:** Secrets are never logged, shown in toasts, or included in `WebhookConfig.toString()`.
- **Local privacy rules:** Packages selected in **Excluded (Privacy)** are stripped before JSON serialization and never leave the device.
- **Zero network on idle:** When no new non-excluded rows exist past the stored composite cursor and no pending app metadata changes are queued, no HTTP request is sent.
- **Zero extra permissions or libraries:** Reuses `QUERY_ALL_PACKAGES`, `PackageManager`, `AppColorDao`, `androidx.palette.graphics.Palette`, and Android's native WebP encoder.

### Local HTTP Testing (`debug` Builds Only)

For local development, the `debug` build variant (`io.github.linkdev2.usagedirectplus.debug`, labeled **UsageDirect+ (Debug)**) enables `android:usesCleartextTraffic="true"` via `Application/src/debug/AndroidManifest.xml` (ignored in `release` builds).

Even in `debug` builds, both `WebhookConfig.validate()` and `HttpsWebhookTransport` allow `http://` **strictly** for loopback/private/LAN targets:
- `localhost` / `*.localhost`
- `*.local` (mDNS hostnames)
- IPv4 private/loopback literals: `127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`
- IPv6 loopback (`::1`), link-local (`fe80::/10`), and Unique Local Addresses (`fc00::/7`)

Before opening a cleartext connection, `HttpsWebhookTransport` resolves the hostname via `InetAddress.getAllByName` and verifies that **every** returned address is local/private. Public domains and public IP addresses over `http://` are always rejected.

## Request Format

- **Method:** `POST`
- **Content-Type:** `application/json; charset=utf-8`
- **Batching:** Up to `500` `usageIntervals` and `500` `screenEvents` per request, up to `20` batches per worker run.

### Headers

| Header | Always sent | Description |
| :--- | :---: | :--- |
| `Content-Type` | Yes | `application/json; charset=utf-8` |
| `X-Timestamp` | Yes | Unix epoch timestamp in seconds used in HMAC signing |
| `X-Device-Id` | Yes | Configured device identifier (`dev_<12 hex>` by default on new setups) |
| `X-Client-Version` | Yes | App `BuildConfig.VERSION_NAME` |
| `X-Signature` | When HMAC secret is set | `sha256=<lowercase-hex>` computed as `HMAC-SHA256(secret, "<X-Timestamp>.<raw-utf8-body>")` |
| `Authorization` | When Bearer token is set | `Bearer <token>` |

You can configure **HMAC-SHA256 only** (recommended — the secret never crosses the wire), **Bearer token only**, or **both simultaneously**.

### JSON Body (`schemaVersion: 1`, backward-compatible)

All new top-level fields (`deviceMeta`, `appMetadata`) are **optional** and controlled by opt-in switches in **Menu → Auto-export & Health**. Legacy receivers that only read `appLabels`, `usageIntervals`, and `screenEvents` continue working unchanged.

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
  "appLabels": {
    "com.whatsapp": "WhatsApp",
    "com.google.android.apps.nexuslauncher": "Pixel Launcher"
  },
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
    },
    "com.google.android.apps.nexuslauncher": {
      "label": "Pixel Launcher",
      "isLauncher": true,
      "hasLaunchIntent": false,
      "isSystemApp": true,
      "hiddenByUser": false,
      "category": "undefined",
      "accentColor": "#4285F4",
      "iconHash": "a1b2c3d4e5f60718"
    }
  },
  "usageIntervals": [
    {
      "beginTime": 1766950000000,
      "endTime": 1766950600000,
      "applicationId": "com.whatsapp"
    },
    {
      "beginTime": 1766950600000,
      "endTime": 1766950615000,
      "applicationId": "com.google.android.apps.nexuslauncher"
    }
  ],
  "screenEvents": [
    {
      "timestamp": 1766949995000,
      "eventType": 15
    },
    {
      "timestamp": 1766950000000,
      "eventType": 18
    },
    {
      "timestamp": 1766950615000,
      "eventType": 16
    }
  ]
}
```

> `appLabels` and `appMetadata` include distinct non-excluded packages present in the batch's `usageIntervals` (in insertion order), plus any queued packages with pending metadata changes (see **Lightweight Metadata-Only Batches** below). In this example, `com.google.android.apps.nexuslauncher` omits `iconWebpBase64` because its `iconHash` was already acknowledged (`2xx`) in an earlier batch.

### Lightweight Metadata-Only Batches (Instant `hiddenByUser` & Color Sync)

When you toggle an app under **Hidden (`hiddenByUser`)** in **App rules** or assign/remove/reorder a custom color in **Color apps**, the client queues the affected non-excluded package names in `pending_metadata_packages` (in `webhook_sync.xml`) and, when **Include app details** and webhook sync are active, triggers an immediate background flush — no **Reset sync cursor** required.

- If new `usageIntervals` or `screenEvents` are waiting in the first batch, pending packages are piggybacked onto that first batch (`appLabels` and `appMetadata`).
- If no new rows exist past the composite cursor, the client sends a **single lightweight metadata-only batch** with `usageIntervals: []` and `screenEvents: []`:

```json
{
  "schemaVersion": 1,
  "deviceId": "dev_9f3c2a1b4d5e",
  "sentAt": 1766960100000,
  "timezone": "America/Argentina/Buenos_Aires",
  "deviceMeta": {
    "manufacturer": "Google",
    "model": "Pixel 8",
    "androidVersion": "15",
    "sdkInt": 35
  },
  "appLabels": {
    "com.example.app": "Example App"
  },
  "appMetadata": {
    "com.example.app": {
      "label": "Example App",
      "isLauncher": false,
      "hasLaunchIntent": true,
      "isSystemApp": false,
      "hiddenByUser": true,
      "category": "social",
      "accentColor": "#25D366",
      "iconHash": "9f3c2a1b4d5e6f70"
    }
  },
  "usageIntervals": [],
  "screenEvents": []
}
```

- **Strict privacy:** Packages in `excludedPackages` are never queued or included in metadata-only batches.
- **Atomic acknowledgment:** Queued packages are removed from `pending_metadata_packages` **strictly after receiving a `2xx` response**. On network errors, `429`, or `5xx`, they are retained and retried automatically.
- **Cursor safety:** Metadata-only batches never advance or reset the `usageIntervals` / `screenEvents` cursors.
- **Cursor reset:** Tapping **Reset sync cursor** also clears `pending_metadata_packages` because the next full re-sync will upload current metadata for all apps.

### Custom Sync Intervals (`1 min` – `7 days`)

The webhook sync interval is configurable in minutes (`interval_minutes`, default `720` = 12 hours, valid range `1` to `10,080` minutes / 7 days). Legacy installations upgrading from `v0.10.0` or `v0.11.0` automatically migrate the previous `interval_hours` preference (`interval_hours * 60`).

Because Android's `PeriodicWorkRequest` enforces a hard minimum of **15 minutes**, the client chooses the scheduling strategy automatically (with zero extra permissions):

| Interval | Scheduling Strategy | Notes |
| :--- | :--- | :--- |
| **`≥ 15 min`** | `PeriodicWorkRequest` (`webhook_sync`) | Standard battery-friendly periodic background work. |
| **`1 – 14 min`** | Chained `OneTimeWorkRequest` (`webhook_sync_fast`) | Uses `setInitialDelay(N, MINUTES)` and reschedules after each `Success` or `TransientFailure`. May use more battery and can be delayed by Android Doze unless battery optimization is disabled. Stops cleanly on `PermanentFailure` or when webhook sync is disabled. |

Disabling webhook sync cancels periodic, chained fast-interval, and pending metadata-flush jobs. On boot, app update, or timezone/time changes, `BootReceiver` restores the appropriate schedule whenever webhook sync is enabled and valid.

### `deviceId` Lifecycle & Soft Migration

- **New setups:** Automatically generates a fixed opaque ID formatted as `dev_<12 lowercase hex>` and stores it in `webhook_sync.xml`. Users can edit it manually or tap **Regenerate** (with a confirmation dialog if data was already synced).
- **Upgrade from `v0.10.0`:** If a previous sync cursor (or `lastSyncTime > 0`) already exists and no `device_id` was saved yet, the client preserves the legacy sanitized `Build.MODEL` identifier so server-side history is not split into two devices.

### `deviceMeta` (optional)

Present when **Include app details** is enabled:

| Field | Type | Source |
| :--- | :--- | :--- |
| `manufacturer` | `string` | `Build.MANUFACTURER` |
| `model` | `string` | `Build.MODEL` |
| `androidVersion` | `string` | `Build.VERSION.RELEASE` |
| `sdkInt` | `integer` | `Build.VERSION.SDK_INT` |

### `appLabels`

Contains human-readable app labels resolved via Android `PackageManager` for distinct non-excluded package names present in `usageIntervals`. Uninstalled or inaccessible apps are simply omitted.

### `appMetadata` (optional)

Present when **Include app details** is enabled. The app labels data using OS signals rather than hiding intervals arbitrarily — receivers decide how to filter, group, or display each app.

| Field | Type | Description |
| :--- | :--- | :--- |
| `label` | `string?` | Human-readable app label (same as `appLabels[pkg]`) |
| `isLauncher` | `boolean` | `true` if package resolves `Intent.ACTION_MAIN` + `Intent.CATEGORY_HOME` (queried once per batch) |
| `hasLaunchIntent` | `boolean` | `true` if `PackageManager.getLaunchIntentForPackage(pkg) != null` |
| `isSystemApp` | `boolean` | `true` if `(ApplicationInfo.flags & FLAG_SYSTEM) != 0` |
| `hiddenByUser` | `boolean` | `true` if the user marked the package under **Hidden (`hiddenByUser`)** |
| `category` | `string` | Mapped from `ApplicationInfo.category` (API 26+) |
| `accentColor` | `string?` | `#RRGGBB` — prefers custom user color from `AppColorDao`, otherwise extracted via `Palette` |
| `iconHash` | `string?` | First 16 lowercase hex chars of SHA-256 of the compressed WebP icon bytes |
| `iconWebpBase64` | `string?` | Base64 (`NO_WRAP`) 48×48 lossy WebP icon (quality ~78). Omitted when already acknowledged for the current endpoint URL |

#### Supported `category` Values

`social`, `video`, `audio`, `game`, `productivity`, `news`, `maps`, `image`, `accessibility`, `undefined`.

#### Incremental Icon Cache (`iconHash`)

- Only sent when both **Include app details** and **Include app icons (WebP 48×48)** are enabled.
- The client persists a `package -> iconHash` map scoped to the configured endpoint URL.
- Entries are recorded **strictly after a `2xx` response** (same guarantee as cursors).
- Subsequent batches include `iconHash` while omitting `iconWebpBase64` when the hash is unchanged.
- The cache is cleared automatically whenever the endpoint URL changes or when the user taps **Reset sync cursor**.

### Per-App Privacy Rules

Configured via **App rules (Excluded / Hidden)** in webhook settings:

| Rule | Stored In | Behavior |
| :--- | :--- | :--- |
| **Excluded (Privacy)** | `excludedPackages` | Intervals, `appLabels`, and `appMetadata` are stripped before serialization and **never leave the device**. Takes strict precedence over `hiddenPackages`. Cursors still advance past excluded rows so sync never stalls. |
| **Hidden (`hiddenByUser`)** | `hiddenPackages` | Intervals and metadata are still sent, with `"hiddenByUser": true` so receivers can hide, blur, or omit the app from public views. |

### `screenEvents[].eventType` Values

| Value | Constant | Meaning |
| :---: | :--- | :--- |
| `15` | `SCREEN_ON` | Screen turned on |
| `16` | `SCREEN_OFF` | Screen turned off |
| `17` | `KEYGUARD_SHOWN` | Lock screen shown (Android 9+ / API 28+) |
| `18` | `KEYGUARD_HIDDEN` | Device unlocked (Android 9+ / API 28+) |

## Delivery Semantics & Retry Policy

The client tracks a composite cursor per table:
- `usageIntervals`: ordered by `(endTime, beginTime, applicationId)`
- `screenEvents`: ordered by `(timestamp, eventType)`

Cursors and acknowledged `iconHash` entries advance strictly after a `2xx` response for each batch. Receivers should still persist rows idempotently (e.g., `INSERT OR IGNORE`) because a client may retry if a response is lost in transit or after a manual **Reset sync cursor**.

| HTTP Status / Error | Behavior | Cursor & Icon Cache |
| :--- | :--- | :--- |
| `200..299` | Batch acknowledged; continue to next batch if full | Advanced |
| `429` or `500..599` | `WorkManager` retries with exponential backoff (15 min base) | Preserved |
| `IOException` / timeout | `WorkManager` retries with exponential backoff (15 min base) | Preserved |
| `3xx` or other `4xx` (`400`, `401`, `403`, ...) | Permanent failure; alert notification posted | Preserved |

## Reference SQLite Schema (Idempotent)

```sql
CREATE TABLE IF NOT EXISTS mobile_devices (
    device_id TEXT PRIMARY KEY,
    manufacturer TEXT,
    model TEXT,
    android_version TEXT,
    sdk_int INTEGER,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS mobile_app_labels (
    application_id TEXT PRIMARY KEY,
    label TEXT NOT NULL,
    category TEXT,
    is_launcher INTEGER,
    has_launch_intent INTEGER,
    is_system_app INTEGER,
    hidden_by_user INTEGER,
    accent_color TEXT,
    icon_webp BLOB,
    icon_hash TEXT,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS mobile_usage_intervals (
    device_id TEXT NOT NULL,
    begin_time INTEGER NOT NULL,
    end_time INTEGER NOT NULL,
    application_id TEXT NOT NULL,
    PRIMARY KEY (device_id, begin_time, application_id)
);

CREATE TABLE IF NOT EXISTS mobile_screen_events (
    device_id TEXT NOT NULL,
    timestamp INTEGER NOT NULL,
    event_type INTEGER NOT NULL,
    PRIMARY KEY (device_id, timestamp, event_type)
);
```

When upserting `mobile_app_labels`, preserve previously stored `icon_webp` and `icon_hash` values if a subsequent batch omits `iconWebpBase64` (for example using `COALESCE(excluded.icon_webp, mobile_app_labels.icon_webp)`).

## Minimal Receiver Examples

### Node.js (`crypto` + defensive metadata checks)

```ts
import crypto from 'node:crypto';

const HEX_COLOR_RE = /^#[0-9a-fA-F]{6}$/;
const MAX_ICON_BYTES = 12 * 1024;

function verifyHmacSignature(
  rawBody: string,
  timestampHeader: string | null,
  signatureHeader: string | null,
  secret: string,
  maxSkewSeconds = 300
): boolean {
  if (!timestampHeader || !signatureHeader || !secret) return false;
  const ts = Number(timestampHeader);
  if (!Number.isFinite(ts) || Math.abs(Date.now() / 1000 - ts) > maxSkewSeconds) {
    return false;
  }

  const expected =
    'sha256=' +
    crypto
      .createHmac('sha256', secret)
      .update(`${timestampHeader}.${rawBody}`, 'utf8')
      .digest('hex');

  const a = Buffer.from(signatureHeader, 'utf8');
  const b = Buffer.from(expected, 'utf8');
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

function decodeValidatedWebpIcon(base64: unknown): Buffer | null {
  if (typeof base64 !== 'string' || base64.length === 0) return null;
  const bytes = Buffer.from(base64, 'base64');
  if (bytes.length < 12 || bytes.length > MAX_ICON_BYTES) return null;
  const isRiff = bytes.subarray(0, 4).toString('ascii') === 'RIFF';
  const isWebp = bytes.subarray(8, 12).toString('ascii') === 'WEBP';
  return isRiff && isWebp ? bytes : null;
}

function normalizeAccentColor(color: unknown): string | null {
  return typeof color === 'string' && HEX_COLOR_RE.test(color) ? color : null;
}
```

> Always verify the HMAC signature against the exact **raw** request body string before calling `JSON.parse()`.

### Python (FastAPI / stdlib)

```python
import base64
import hashlib
import hmac
import re
import time

HEX_COLOR_RE = re.compile(r"^#[0-9a-fA-F]{6}$")
MAX_ICON_BYTES = 12 * 1024

def verify_hmac_signature(
    raw_body: bytes,
    timestamp_header: str | None,
    signature_header: str | None,
    secret: str,
    max_skew_seconds: int = 300,
) -> bool:
    if not timestamp_header or not signature_header or not secret:
        return False
    try:
        ts = int(timestamp_header)
    except ValueError:
        return False
    if abs(time.time() - ts) > max_skew_seconds:
        return False

    message = timestamp_header.encode("utf-8") + b"." + raw_body
    expected = "sha256=" + hmac.new(
        secret.encode("utf-8"), message, hashlib.sha256
    ).hexdigest()
    return hmac.compare_digest(signature_header, expected)

def decode_validated_webp_icon(b64_value: object) -> bytes | None:
    if not isinstance(b64_value, str) or not b64_value:
        return None
    try:
        raw = base64.b64decode(b64_value, validate=True)
    except ValueError:
        return None
    if len(raw) < 12 or len(raw) > MAX_ICON_BYTES:
        return None
    if raw[0:4] != b"RIFF" or raw[8:12] != b"WEBP":
        return None
    return raw

def normalize_accent_color(value: object) -> str | None:
    if isinstance(value, str) and HEX_COLOR_RE.match(value):
        return value
    return None
```

## Building & Signing Your Own APK via GitHub Actions

You do not need a local Android SDK. Fork this repository and configure the following repository secrets (**Settings → Secrets and variables → Actions**):

| Secret | Value |
| :--- | :--- |
| `KEYSTORE_BASE64` | Base64-encoded `.jks` keystore file |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Key alias inside the keystore |
| `KEY_PASSWORD` | Key password |

### Generating a Keystore

Using `keytool` (from JDK 17+):

```bash
keytool -genkeypair -v -keystore release.jks -alias usagedirectplus -keyalg RSA -keysize 4096 -validity 10000
```

Encode it as a single-line Base64 string:

- **Linux / macOS:** `base64 -w 0 release.jks` (or `base64 -i release.jks | tr -d '\n'` on macOS)
- **Windows (PowerShell):** `[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.jks"))`

> Keep `release.jks` outside the repository and store a safe backup. Losing it prevents in-place APK upgrades signed with the same key.

### Running the Build

1. Go to **Actions → Build APK → Run workflow**.
2. Choose `release` (signed when secrets are present, unsigned otherwise) or `debug` (installs as **UsageDirect+ (Debug)** with local LAN HTTP enabled for testing).
3. Download the APK from the workflow run's **Artifacts** section.
