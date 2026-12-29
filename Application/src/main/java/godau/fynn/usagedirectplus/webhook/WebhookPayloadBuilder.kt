package godau.fynn.usagedirectplus.webhook

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Base64
import androidx.palette.graphics.Palette
import godau.fynn.usagedirectplus.persistence.AppColorDao
import godau.fynn.usagedirectplus.persistence.ScreenEvent
import godau.fynn.usagedirectplus.persistence.UsageInterval
import godau.fynn.usagedirectplus.thread.AppInfoCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Resolves a human-readable app label for an Android package name, or `null` if unavailable.
 */
fun interface AppLabelResolver {
    fun resolveLabel(applicationId: String): String?
}

/**
 * [AppLabelResolver] backed by [AppInfoCache] and Android's [PackageManager].
 */
class PackageManagerAppLabelResolver(context: Context) : AppLabelResolver {
    private val packageManager: PackageManager = context.applicationContext.packageManager

    override fun resolveLabel(applicationId: String): String? {
        AppInfoCache.nameMap[applicationId]?.let { return it }
        return try {
            val info = packageManager.getApplicationInfo(applicationId, 0)
            val label = packageManager.getApplicationLabel(info).toString().trim()
            if (label.isNotEmpty()) {
                AppInfoCache.nameMap[applicationId] = label
                label
            } else {
                null
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}

/**
 * Non-sensitive device metadata sent in `deviceMeta` when `includeAppMetadata` is enabled.
 */
data class DeviceMetadata(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int
) {
    companion object {
        fun fromSystem(): DeviceMetadata = DeviceMetadata(
            manufacturer = Build.MANUFACTURER.orEmpty().trim(),
            model = Build.MODEL.orEmpty().trim(),
            androidVersion = Build.VERSION.RELEASE.orEmpty().trim(),
            sdkInt = Build.VERSION.SDK_INT
        )
    }
}

/**
 * Native Android metadata resolved for a single package in `appMetadata`.
 */
data class AppMetadata(
    val label: String? = null,
    val isLauncher: Boolean = false,
    val hasLaunchIntent: Boolean = false,
    val isSystemApp: Boolean = false,
    val hiddenByUser: Boolean = false,
    val category: String = WebhookPayloadBuilder.CATEGORY_UNDEFINED,
    val accentColor: String? = null,
    val iconHash: String? = null,
    val iconWebpBase64: String? = null
)

/**
 * Result of serializing a webhook batch, including the `package -> iconHash` pairs whose
 * WebP bytes were actually embedded in [body] (to be cached only after a `2xx` response).
 */
data class BuiltWebhookPayload(
    val body: ByteArray,
    val sentIconHashes: Map<String, String>
)

/**
 * Resolves enriched per-package metadata for a batch of Android package names.
 */
fun interface AppMetadataResolver {
    fun resolveBatch(
        packageNames: Set<String>,
        includeIcons: Boolean,
        knownIconHashes: Map<String, String>,
        hiddenPackages: Set<String>
    ): Map<String, AppMetadata>
}

/**
 * [AppMetadataResolver] backed by Android's [PackageManager], [AppInfoCache], [AppColorDao],
 * [Palette], and native WebP bitmap compression.
 *
 * No extra permissions or runtime dependencies are required.
 */
class PackageManagerAppMetadataResolver(
    context: Context,
    private val appColorDao: AppColorDao? = null
) : AppMetadataResolver {
    private val packageManager: PackageManager = context.applicationContext.packageManager
    private val paletteColorCache = HashMap<String, String?>()
    private val iconCache = HashMap<String, EncodedIcon?>()

    private data class EncodedIcon(val hash: String, val base64: String)

    override fun resolveBatch(
        packageNames: Set<String>,
        includeIcons: Boolean,
        knownIconHashes: Map<String, String>,
        hiddenPackages: Set<String>
    ): Map<String, AppMetadata> {
        if (packageNames.isEmpty()) return emptyMap()

        val launcherPackages = queryLauncherPackages()
        val customColors = try {
            appColorDao?.getAppColorMap().orEmpty()
        } catch (_: RuntimeException) {
            emptyMap()
        }

        val result = LinkedHashMap<String, AppMetadata>(packageNames.size)
        for (pkg in packageNames) {
            val hiddenByUser = pkg in hiddenPackages
            val customColorHex = customColors[pkg]?.let(WebhookPayloadBuilder::formatHexColor)
            val info = try {
                packageManager.getApplicationInfo(pkg, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: RuntimeException) {
                null
            }

            if (info == null) {
                if (hiddenByUser || customColorHex != null) {
                    result[pkg] = AppMetadata(
                        label = AppInfoCache.nameMap[pkg]?.trim()?.ifEmpty { null },
                        hiddenByUser = hiddenByUser,
                        category = WebhookPayloadBuilder.CATEGORY_UNDEFINED,
                        accentColor = customColorHex
                    )
                }
                continue
            }

            val label = resolveLabel(pkg, info)
            val isLauncher = pkg in launcherPackages
            val hasLaunchIntent = try {
                packageManager.getLaunchIntentForPackage(pkg) != null
            } catch (_: RuntimeException) {
                false
            }
            val isSystemApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val category = WebhookPayloadBuilder.mapAppCategory(info.category)

            val needPaletteColor = customColorHex == null && !paletteColorCache.containsKey(pkg)
            val needIcon = includeIcons && !iconCache.containsKey(pkg)
            if (needPaletteColor || needIcon) {
                extractVisuals(pkg, info, needPaletteColor, needIcon)
            }

            val accentColor = customColorHex ?: paletteColorCache[pkg]
            val encodedIcon = if (includeIcons) iconCache[pkg] else null
            val iconHash = encodedIcon?.hash
            val iconWebpBase64 = if (encodedIcon != null && knownIconHashes[pkg] != encodedIcon.hash) {
                encodedIcon.base64
            } else {
                null
            }

            result[pkg] = AppMetadata(
                label = label,
                isLauncher = isLauncher,
                hasLaunchIntent = hasLaunchIntent,
                isSystemApp = isSystemApp,
                hiddenByUser = hiddenByUser,
                category = category,
                accentColor = accentColor,
                iconHash = iconHash,
                iconWebpBase64 = iconWebpBase64
            )
        }
        return result
    }

    private fun queryLauncherPackages(): Set<String> {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return try {
            packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .toHashSet()
        } catch (_: RuntimeException) {
            emptySet()
        }
    }

    private fun resolveLabel(pkg: String, info: ApplicationInfo): String? {
        AppInfoCache.nameMap[pkg]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return try {
            val label = packageManager.getApplicationLabel(info).toString().trim()
            if (label.isNotEmpty()) {
                AppInfoCache.nameMap[pkg] = label
                label
            } else {
                null
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun extractVisuals(
        pkg: String,
        info: ApplicationInfo,
        needPaletteColor: Boolean,
        needIcon: Boolean
    ) {
        val drawable = try {
            AppInfoCache.iconMap[pkg] ?: packageManager.getApplicationIcon(info).also {
                AppInfoCache.iconMap[pkg] = it
            }
        } catch (_: RuntimeException) {
            if (needPaletteColor) paletteColorCache[pkg] = null
            if (needIcon) iconCache[pkg] = null
            return
        }

        val bitmap = renderToBitmap(drawable, ICON_SIZE_PX)
        try {
            if (needPaletteColor) {
                paletteColorCache[pkg] = extractPaletteHex(bitmap)
            }
            if (needIcon) {
                iconCache[pkg] = compressToWebp(bitmap)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun renderToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val savedBounds = Rect(drawable.bounds)
        try {
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, sizePx, sizePx)
            drawable.draw(canvas)
        } finally {
            drawable.bounds = savedBounds
        }
        return bitmap
    }

    private fun extractPaletteHex(bitmap: Bitmap): String? = try {
        val palette = Palette.from(bitmap).generate()
        val rgb = palette.vibrantSwatch?.rgb
            ?: palette.dominantSwatch?.rgb
            ?: palette.mutedSwatch?.rgb
        rgb?.let(WebhookPayloadBuilder::formatHexColor)
    } catch (_: RuntimeException) {
        null
    }

    private fun compressToWebp(bitmap: Bitmap): EncodedIcon? = try {
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(format, WEBP_QUALITY, out)
        val bytes = out.toByteArray()
        if (ok && bytes.isNotEmpty()) {
            EncodedIcon(
                hash = WebhookPayloadBuilder.computeIconHash(bytes),
                base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            )
        } else {
            null
        }
    } catch (_: RuntimeException) {
        null
    }

    companion object {
        const val ICON_SIZE_PX = 48
        const val WEBP_QUALITY = 78
    }
}

/**
 * Serializes usage intervals and screen events into the versioned webhook JSON payload.
 */
object WebhookPayloadBuilder {
    const val SCHEMA_VERSION = 1

    const val CATEGORY_SOCIAL = "social"
    const val CATEGORY_VIDEO = "video"
    const val CATEGORY_AUDIO = "audio"
    const val CATEGORY_GAME = "game"
    const val CATEGORY_PRODUCTIVITY = "productivity"
    const val CATEGORY_NEWS = "news"
    const val CATEGORY_MAPS = "maps"
    const val CATEGORY_IMAGE = "image"
    const val CATEGORY_ACCESSIBILITY = "accessibility"
    const val CATEGORY_UNDEFINED = "undefined"

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun buildPayload(
        deviceId: String,
        sentAtMs: Long,
        timezoneId: String,
        intervals: List<UsageInterval>,
        screenEvents: List<ScreenEvent>,
        labelResolver: AppLabelResolver,
        deviceMeta: DeviceMetadata? = null,
        appMetadataResolver: AppMetadataResolver? = null,
        includeAppMetadata: Boolean = true,
        includeAppIcons: Boolean = true,
        knownIconHashes: Map<String, String> = emptyMap(),
        excludedPackages: Set<String> = emptySet(),
        hiddenPackages: Set<String> = emptySet(),
        extraMetadataPackages: Set<String> = emptySet()
    ): BuiltWebhookPayload {
        val visibleIntervals = if (excludedPackages.isEmpty()) {
            intervals
        } else {
            intervals.filterNot { it.applicationId in excludedPackages }
        }
        val distinctPackages = LinkedHashSet<String>()
        for (interval in visibleIntervals) {
            distinctPackages.add(interval.applicationId)
        }
        for (pkg in extraMetadataPackages) {
            val cleanPkg = pkg.trim()
            if (cleanPkg.isNotEmpty() && cleanPkg !in excludedPackages) {
                distinctPackages.add(cleanPkg)
            }
        }
        // Privacy exclusion always takes precedence over hiddenByUser marking.
        val effectiveHidden = if (excludedPackages.isEmpty()) {
            hiddenPackages
        } else {
            hiddenPackages - excludedPackages
        }

        val effectiveIncludeIcons = includeAppMetadata && includeAppIcons
        val resolvedMetadata = if (includeAppMetadata && appMetadataResolver != null) {
            appMetadataResolver.resolveBatch(
                packageNames = distinctPackages,
                includeIcons = effectiveIncludeIcons,
                knownIconHashes = knownIconHashes,
                hiddenPackages = effectiveHidden
            )
        } else {
            null
        }

        val sentIconHashes = LinkedHashMap<String, String>()
        val root = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("deviceId", deviceId)
            put("sentAt", sentAtMs)
            put("timezone", timezoneId)
            if (includeAppMetadata && deviceMeta != null) {
                put("deviceMeta", buildDeviceMetaObject(deviceMeta))
            }
            put("appLabels", buildAppLabels(distinctPackages, resolvedMetadata, labelResolver))
            if (resolvedMetadata != null) {
                put(
                    "appMetadata",
                    buildAppMetadataObject(
                        packageNames = distinctPackages,
                        metadataMap = resolvedMetadata,
                        includeIcons = effectiveIncludeIcons,
                        knownIconHashes = knownIconHashes,
                        sentIconHashesOut = sentIconHashes
                    )
                )
            }
            put("usageIntervals", buildIntervalsArray(visibleIntervals))
            put("screenEvents", buildScreenEventsArray(screenEvents))
        }
        return BuiltWebhookPayload(
            body = root.toString().toByteArray(Charsets.UTF_8),
            sentIconHashes = sentIconHashes
        )
    }

    fun buildJsonBytes(
        deviceId: String,
        sentAtMs: Long,
        timezoneId: String,
        intervals: List<UsageInterval>,
        screenEvents: List<ScreenEvent>,
        labelResolver: AppLabelResolver,
        deviceMeta: DeviceMetadata? = null,
        appMetadataResolver: AppMetadataResolver? = null,
        includeAppMetadata: Boolean = true,
        includeAppIcons: Boolean = true,
        knownIconHashes: Map<String, String> = emptyMap(),
        excludedPackages: Set<String> = emptySet(),
        hiddenPackages: Set<String> = emptySet(),
        extraMetadataPackages: Set<String> = emptySet()
    ): ByteArray = buildPayload(
        deviceId = deviceId,
        sentAtMs = sentAtMs,
        timezoneId = timezoneId,
        intervals = intervals,
        screenEvents = screenEvents,
        labelResolver = labelResolver,
        deviceMeta = deviceMeta,
        appMetadataResolver = appMetadataResolver,
        includeAppMetadata = includeAppMetadata,
        includeAppIcons = includeAppIcons,
        knownIconHashes = knownIconHashes,
        excludedPackages = excludedPackages,
        hiddenPackages = hiddenPackages,
        extraMetadataPackages = extraMetadataPackages
    ).body

    @SuppressLint("InlinedApi")
    internal fun mapAppCategory(category: Int): String = when (category) {
        ApplicationInfo.CATEGORY_SOCIAL -> CATEGORY_SOCIAL
        ApplicationInfo.CATEGORY_VIDEO -> CATEGORY_VIDEO
        ApplicationInfo.CATEGORY_AUDIO -> CATEGORY_AUDIO
        ApplicationInfo.CATEGORY_GAME -> CATEGORY_GAME
        ApplicationInfo.CATEGORY_PRODUCTIVITY -> CATEGORY_PRODUCTIVITY
        ApplicationInfo.CATEGORY_NEWS -> CATEGORY_NEWS
        ApplicationInfo.CATEGORY_MAPS -> CATEGORY_MAPS
        ApplicationInfo.CATEGORY_IMAGE -> CATEGORY_IMAGE
        ApplicationInfo.CATEGORY_ACCESSIBILITY -> CATEGORY_ACCESSIBILITY
        else -> CATEGORY_UNDEFINED
    }

    internal fun formatHexColor(colorInt: Int): String =
        String.format(Locale.US, "#%06X", colorInt and 0x00FFFFFF)

    internal fun computeIconHash(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val v = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private fun buildDeviceMetaObject(meta: DeviceMetadata): JSONObject = JSONObject().apply {
        put("manufacturer", meta.manufacturer)
        put("model", meta.model)
        put("androidVersion", meta.androidVersion)
        put("sdkInt", meta.sdkInt)
    }

    private fun buildAppLabels(
        packageNames: Set<String>,
        metadataMap: Map<String, AppMetadata>?,
        labelResolver: AppLabelResolver
    ): JSONObject {
        val labels = JSONObject()
        for (pkg in packageNames) {
            val resolved = metadataMap?.get(pkg)?.label?.trim()?.takeIf { it.isNotEmpty() }
                ?: labelResolver.resolveLabel(pkg)?.trim()?.takeIf { it.isNotEmpty() }
            if (resolved != null) {
                labels.put(pkg, resolved)
            }
        }
        return labels
    }

    private fun buildAppMetadataObject(
        packageNames: Set<String>,
        metadataMap: Map<String, AppMetadata>,
        includeIcons: Boolean,
        knownIconHashes: Map<String, String>,
        sentIconHashesOut: MutableMap<String, String>
    ): JSONObject {
        val out = JSONObject()
        for (pkg in packageNames) {
            val meta = metadataMap[pkg] ?: continue
            val entry = JSONObject().apply {
                meta.label?.trim()?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
                put("isLauncher", meta.isLauncher)
                put("hasLaunchIntent", meta.hasLaunchIntent)
                put("isSystemApp", meta.isSystemApp)
                put("hiddenByUser", meta.hiddenByUser)
                put("category", meta.category.ifBlank { CATEGORY_UNDEFINED })
                meta.accentColor?.trim()?.takeIf { it.isNotEmpty() }?.let { put("accentColor", it) }
                if (includeIcons) {
                    val hash = meta.iconHash?.trim()?.takeIf { it.isNotEmpty() }
                    if (hash != null) {
                        put("iconHash", hash)
                        val iconBase64 = meta.iconWebpBase64?.trim()?.takeIf { it.isNotEmpty() }
                        if (iconBase64 != null && knownIconHashes[pkg] != hash) {
                            put("iconWebpBase64", iconBase64)
                            sentIconHashesOut[pkg] = hash
                        }
                    }
                }
            }
            out.put(pkg, entry)
        }
        return out
    }

    private fun buildIntervalsArray(intervals: List<UsageInterval>): JSONArray {
        val array = JSONArray()
        for (interval in intervals) {
            array.put(
                JSONObject().apply {
                    put("beginTime", interval.beginTime)
                    put("endTime", interval.endTime)
                    put("applicationId", interval.applicationId)
                }
            )
        }
        return array
    }

    private fun buildScreenEventsArray(screenEvents: List<ScreenEvent>): JSONArray {
        val array = JSONArray()
        for (event in screenEvents) {
            array.put(
                JSONObject().apply {
                    put("timestamp", event.timestamp)
                    put("eventType", event.eventType)
                }
            )
        }
        return array
    }
}
