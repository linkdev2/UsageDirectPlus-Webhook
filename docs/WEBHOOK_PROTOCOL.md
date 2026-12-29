# HTTPS Webhook Protocol (`schemaVersion: 1`)

This fork of **UsageDirectPlus** adds optional, incremental HTTPS webhook delivery for `usageIntervals` and `screenEvents` so you can ingest mobile screen-time history directly into your own backend (Next.js, FastAPI, Go, Home Assistant, n8n, SQLite, PostgreSQL, etc.).

## Security & Privacy Guarantees

- **Opt-in only:** Disabled by default. No network request is made until you configure an HTTPS URL, at least one credential, and enable periodic sync (or tap **Sync webhook now**).
- **HTTPS enforced:** `android:usesCleartextTraffic="false"` is set in the manifest, and both configuration validation and `HttpsWebhookTransport` reject non-`https://` URLs.
- **No credential forwarding on redirects:** `HttpURLConnection.instanceFollowRedirects` is set to `false`.
- **Backup exclusion:** Credentials live in a dedicated `SharedPreferences` file (`webhook_sync.xml`) excluded from Android Auto Backup and device-transfer backups (`backup_rules.xml`, `data_extraction_rules.xml`).
- **Redacted diagnostics:** Secrets are never logged, shown in toasts, or included in `WebhookConfig.toString()`.
- **Zero network on idle:** When no new rows exist past the stored composite cursor, no HTTP request is sent.

## Request Format

- **Method:** `POST`
- **Content-Type:** `application/json; charset=utf-8`
- **Batching:** Up to `500` `usageIntervals` and `500` `screenEvents` per request, up to `20` batches per worker run.

### Headers

| Header | Always sent | Description |
| :--- | :---: | :--- |
| `Content-Type` | Yes | `application/json; charset=utf-8` |
| `X-Timestamp` | Yes | Unix epoch timestamp in seconds used in HMAC signing |
| `X-Device-Id` | Yes | Configured device identifier (defaults to sanitized `Build.MODEL`) |
| `X-Client-Version` | Yes | App `BuildConfig.VERSION_NAME` |
| `X-Signature` | When HMAC secret is set | `sha256=<lowercase-hex>` computed as `HMAC-SHA256(secret, "<X-Timestamp>.<raw-utf8-body>")` |
| `Authorization` | When Bearer token is set | `Bearer <token>` |

You can configure **HMAC-SHA256 only** (recommended — the secret never crosses the wire), **Bearer token only**, or **both simultaneously** (for example, when placing a reverse proxy or webhook gateway in front of an HMAC-verifying backend).

### JSON Body (`schemaVersion: 1`)

```json
{
  "schemaVersion": 1,
  "deviceId": "galaxy-s23",
  "sentAt": 1766960000000,
  "timezone": "America/Argentina/Buenos_Aires",
  "appLabels": {
    "com.whatsapp": "WhatsApp"
  },
  "usageIntervals": [
    {
      "beginTime": 1766950000000,
      "endTime": 1766950600000,
      "applicationId": "com.whatsapp"
    }
  ],
  "screenEvents": [
    {
      "timestamp": 1766950000000,
      "eventType": 18
    }
  ]
}
```

### `screenEvents[].eventType` Values

| Value | Constant | Meaning |
| :---: | :--- | :--- |
| `15` | `SCREEN_ON` | Screen turned on |
| `16` | `SCREEN_OFF` | Screen turned off |
| `17` | `KEYGUARD_SHOWN` | Lock screen shown (Android 9+ / API 28+) |
| `18` | `KEYGUARD_HIDDEN` | Device unlocked (Android 9+ / API 28+) |

### `appLabels`

Contains human-readable app labels resolved via Android `PackageManager` for distinct package names present in `usageIntervals`. Uninstalled or inaccessible apps are simply omitted.

## Delivery Semantics & Retry Policy

The client tracks a composite cursor per table:
- `usageIntervals`: ordered by `(endTime, beginTime, applicationId)`
- `screenEvents`: ordered by `(timestamp, eventType)`

Cursors advance strictly after a `2xx` response for each batch. Receivers should still persist rows idempotently (e.g., `INSERT OR IGNORE`) because a client may retry if a response is lost in transit or after a manual **Reset sync cursor**.

| HTTP Status / Error | Behavior | Cursor |
| :--- | :--- | :--- |
| `200..299` | Batch acknowledged; continue to next batch if full | Advanced |
| `429` or `500..599` | `WorkManager` retries with exponential backoff (15 min base) | Preserved |
| `IOException` / timeout | `WorkManager` retries with exponential backoff (15 min base) | Preserved |
| `3xx` or other `4xx` (`400`, `401`, `403`, ...) | Permanent failure; alert notification posted | Preserved |

## Reference SQLite Schema (Idempotent)

```sql
CREATE TABLE IF NOT EXISTS mobile_app_labels (
    application_id TEXT PRIMARY KEY,
    label TEXT NOT NULL,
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

## Minimal Receiver Examples

### Node.js / Next.js Route Handler (`better-sqlite3`)

```ts
import crypto from 'node:crypto';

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
```

> Always verify against the exact **raw** request body string before calling `JSON.parse()`.

### Python / FastAPI

```python
import hashlib
import hmac
import time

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
2. Choose `release` (signed when secrets are present, unsigned otherwise) or `debug`.
3. Download the APK from the workflow run's **Artifacts** section.
