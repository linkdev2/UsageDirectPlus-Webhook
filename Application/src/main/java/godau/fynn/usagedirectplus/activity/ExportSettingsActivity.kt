package godau.fynn.usagedirectplus.activity

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import godau.fynn.usagedirectplus.BuildConfig
import godau.fynn.usagedirectplus.R
import godau.fynn.usagedirectplus.databinding.ActivityExportSettingsBinding
import godau.fynn.usagedirectplus.persistence.DatabaseExportWorker
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.persistence.UsageSyncWorker
import godau.fynn.usagedirectplus.view.dialog.WebhookAppRulesDialog
import godau.fynn.usagedirectplus.webhook.HttpsWebhookTransport
import godau.fynn.usagedirectplus.webhook.PackageManagerAppLabelResolver
import godau.fynn.usagedirectplus.webhook.PackageManagerAppMetadataResolver
import godau.fynn.usagedirectplus.webhook.WebhookConfig
import godau.fynn.usagedirectplus.webhook.WebhookConfigStore
import godau.fynn.usagedirectplus.webhook.WebhookSyncCoordinator
import godau.fynn.usagedirectplus.webhook.WebhookSyncOutcome
import godau.fynn.usagedirectplus.webhook.WebhookSyncWorker
import godau.fynn.usagedirectplus.wrapper.UsageStatsManagerWrapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ExportSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityExportSettingsBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var webhookStore: WebhookConfigStore
    private var isUpdatingWebhookToggle = false
    private var excludedPackages: Set<String> = emptySet()
    private var hiddenPackages: Set<String> = emptySet()

    private val pickDirectoryLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val treeUri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            if (treeUri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    prefs.edit().putString(DatabaseExportWorker.PREF_EXPORT_URI, treeUri.toString()).apply()
                    updateDirectoryLabel()
                    refreshHealthCard()
                } catch (_: SecurityException) {
                    Toast.makeText(this, R.string.export_permission_error, Toast.LENGTH_LONG).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExportSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = getSharedPreferences(HistoryDatabase.DATABASE_NAME, MODE_PRIVATE)
        webhookStore = WebhookConfigStore.of(this)
        setupHealthCardActions()
        setupExportControls()
        setupWebhookControls()
    }

    override fun onResume() {
        super.onResume()
        updateDirectoryLabel()
        refreshHealthCard()
    }

    @SuppressLint("BatteryLife")
    private fun setupHealthCardActions() {
        binding.healthBatteryButton.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        binding.healthAppInfoButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        binding.syncNowButton.setOnClickListener {
            binding.syncNowButton.isEnabled = false
            lifecycleScope.launch(Dispatchers.IO) {
                UsageSyncWorker.sync(this@ExportSettingsActivity)
                withContext(Dispatchers.Main) {
                    binding.syncNowButton.isEnabled = true
                    Toast.makeText(this@ExportSettingsActivity, R.string.export_settings_sync_done, Toast.LENGTH_SHORT).show()
                    refreshHealthCard()
                }
            }
        }
    }

    private fun setupExportControls() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, INTERVAL_LABELS).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.exportIntervalSpinner.adapter = adapter
        INTERVAL_VALUES.indexOf(prefs.getLong(DatabaseExportWorker.PREF_EXPORT_INTERVAL_HOURS, 24L))
            .takeIf { it >= 0 }?.let(binding.exportIntervalSpinner::setSelection)

        val fixed = prefs.getBoolean(DatabaseExportWorker.PREF_EXPORT_FIXED_FILENAME, false)
        binding.exportFixedFilenameSwitch.isChecked = fixed
        binding.exportRemoveOldSwitch.visibility = if (fixed) View.GONE else View.VISIBLE
        binding.exportFixedFilenameSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(DatabaseExportWorker.PREF_EXPORT_FIXED_FILENAME, checked).apply()
            binding.exportRemoveOldSwitch.visibility = if (checked) View.GONE else View.VISIBLE
        }
        binding.exportRemoveOldSwitch.isChecked = prefs.getBoolean(DatabaseExportWorker.PREF_EXPORT_REMOVE_OLD, false)
        binding.exportRemoveOldSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(DatabaseExportWorker.PREF_EXPORT_REMOVE_OLD, checked).apply()
        }
        binding.exportCompressSwitch.isChecked = prefs.getBoolean(DatabaseExportWorker.PREF_EXPORT_COMPRESS, false)
        binding.exportCompressSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(DatabaseExportWorker.PREF_EXPORT_COMPRESS, checked).apply()
        }

        // Directory picker is ALWAYS enabled (fixes Catch-22 deadlock on fresh installs)
        binding.exportDirectoryButton.isEnabled = true
        binding.exportDirectoryButton.setOnClickListener {
            pickDirectoryLauncher.launch(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            )
        }

        val enabled = prefs.getBoolean(DatabaseExportWorker.PREF_EXPORT_ENABLED, false)
        binding.exportToggle.isChecked = enabled
        setScheduleControlsEnabled(enabled)
        binding.exportToggle.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (prefs.getString(DatabaseExportWorker.PREF_EXPORT_URI, null).isNullOrBlank()) {
                    Toast.makeText(this, R.string.export_settings_pick_directory_first, Toast.LENGTH_SHORT).show()
                    binding.exportToggle.isChecked = false
                    return@setOnCheckedChangeListener
                }
                prefs.edit().putBoolean(DatabaseExportWorker.PREF_EXPORT_ENABLED, true).apply()
                setScheduleControlsEnabled(true)
                DatabaseExportWorker.schedule(this, INTERVAL_VALUES[binding.exportIntervalSpinner.selectedItemPosition])
            } else {
                prefs.edit().putBoolean(DatabaseExportWorker.PREF_EXPORT_ENABLED, false).apply()
                setScheduleControlsEnabled(false)
                DatabaseExportWorker.cancel(this)
            }
        }

        binding.exportIntervalSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val interval = INTERVAL_VALUES[position]
                prefs.edit().putLong(DatabaseExportWorker.PREF_EXPORT_INTERVAL_HOURS, interval).apply()
                if (binding.exportToggle.isChecked) DatabaseExportWorker.schedule(this@ExportSettingsActivity, interval)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.exportNowButton.isEnabled = true
        binding.exportNowButton.setOnClickListener {
            if (prefs.getString(DatabaseExportWorker.PREF_EXPORT_URI, null).isNullOrBlank()) {
                Toast.makeText(this, R.string.export_settings_pick_directory_first, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            WorkManager.getInstance(this).enqueue(OneTimeWorkRequestBuilder<DatabaseExportWorker>().build())
            Toast.makeText(this, R.string.export_settings_export_queued, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupWebhookControls() {
        val unitAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            arrayOf(
                getString(R.string.webhook_interval_unit_minutes),
                getString(R.string.webhook_interval_unit_hours)
            )
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.webhookIntervalUnitSpinner.adapter = unitAdapter

        val saved = webhookStore.loadConfig()
        excludedPackages = saved.excludedPackages
        hiddenPackages = saved.hiddenPackages

        if (BuildConfig.DEBUG) {
            binding.webhookUrlInputLayout.hint = getString(R.string.webhook_settings_url_hint_debug)
            binding.webhookDebugHttpNotice.visibility = View.VISIBLE
        } else {
            binding.webhookDebugHttpNotice.visibility = View.GONE
        }

        binding.webhookUrlInput.setText(saved.endpointUrl)
        binding.webhookHmacSecretInput.setText(saved.hmacSecret)
        binding.webhookBearerTokenInput.setText(saved.bearerToken)
        binding.webhookDeviceIdInput.setText(saved.deviceId)
        applyIntervalToInputs(saved.intervalMinutes)

        binding.webhookIncludeMetadataSwitch.isChecked = saved.includeAppMetadata
        binding.webhookIncludeIconsSwitch.isChecked = saved.includeAppIcons
        updateWebhookIconsControlEnabled(saved.includeAppMetadata)
        updateAppRulesButtonLabel()

        binding.webhookWifiOnlySwitch.isChecked = saved.wifiOnly
        binding.webhookToggle.isChecked = saved.enabled
        setWebhookScheduleControlsEnabled(saved.enabled)

        binding.webhookIntervalValueInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateShortIntervalWarning()
            }
        })
        binding.webhookIntervalUnitSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateShortIntervalWarning()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.webhookPreset1m.setOnClickListener { setIntervalInput(1L, INTERVAL_UNIT_MINUTES) }
        binding.webhookPreset15m.setOnClickListener { setIntervalInput(15L, INTERVAL_UNIT_MINUTES) }
        binding.webhookPreset1h.setOnClickListener { setIntervalInput(1L, INTERVAL_UNIT_HOURS) }
        binding.webhookPreset6h.setOnClickListener { setIntervalInput(6L, INTERVAL_UNIT_HOURS) }
        binding.webhookPreset12h.setOnClickListener { setIntervalInput(12L, INTERVAL_UNIT_HOURS) }
        binding.webhookPreset24h.setOnClickListener { setIntervalInput(24L, INTERVAL_UNIT_HOURS) }

        binding.webhookRegenerateDeviceIdButton.setOnClickListener {
            val performRegenerate = {
                val freshId = webhookStore.regenerateDeviceId()
                binding.webhookDeviceIdInput.setText(freshId)
                Toast.makeText(this, R.string.webhook_settings_regenerate_done, Toast.LENGTH_SHORT).show()
            }
            if (webhookStore.hasSyncedHistory()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.webhook_settings_regenerate_title)
                    .setMessage(R.string.webhook_settings_regenerate_message)
                    .setPositiveButton(R.string.webhook_settings_regenerate_confirm) { _, _ -> performRegenerate() }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            } else {
                performRegenerate()
            }
        }

        binding.webhookIncludeMetadataSwitch.setOnCheckedChangeListener { _, checked ->
            updateWebhookIconsControlEnabled(checked)
            webhookStore.saveConfig(readWebhookConfigForAutoSave(enabled = binding.webhookToggle.isChecked))
        }

        binding.webhookIncludeIconsSwitch.setOnCheckedChangeListener { _, _ ->
            webhookStore.saveConfig(readWebhookConfigForAutoSave(enabled = binding.webhookToggle.isChecked))
        }

        binding.webhookAppRulesButton.setOnClickListener {
            WebhookAppRulesDialog(
                activity = this,
                initialExcluded = excludedPackages,
                initialHidden = hiddenPackages,
                onSave = { newExcluded, newHidden ->
                    val hiddenDiff = WebhookConfigStore.computeHiddenMetadataDiff(
                        oldHidden = hiddenPackages,
                        newHidden = newHidden,
                        excludedPackages = newExcluded
                    )
                    excludedPackages = newExcluded
                    hiddenPackages = newHidden
                    updateAppRulesButtonLabel()
                    val updatedConfig = readWebhookConfigForAutoSave(enabled = binding.webhookToggle.isChecked)
                    webhookStore.saveConfig(updatedConfig)
                    if (hiddenDiff.isNotEmpty()) {
                        webhookStore.addPendingMetadataPackages(hiddenDiff)
                        if (updatedConfig.enabled &&
                            updatedConfig.includeAppMetadata &&
                            updatedConfig.validate() is WebhookConfig.ValidationResult.Valid
                        ) {
                            WebhookSyncWorker.enqueueMetadataSync(this)
                        }
                    }
                    Toast.makeText(this, R.string.webhook_app_rules_saved, Toast.LENGTH_SHORT).show()
                }
            ).show()
        }

        binding.webhookToggle.setOnCheckedChangeListener { _, checked ->
            if (isUpdatingWebhookToggle) return@setOnCheckedChangeListener
            if (checked) {
                val candidate = readWebhookConfigFromInputs(enabled = true)
                val validation = candidate.validate()
                if (validation is WebhookConfig.ValidationResult.Invalid) {
                    Toast.makeText(this, validation.reason, Toast.LENGTH_LONG).show()
                    isUpdatingWebhookToggle = true
                    binding.webhookToggle.isChecked = false
                    isUpdatingWebhookToggle = false
                    return@setOnCheckedChangeListener
                }
                webhookStore.saveConfig(candidate)
                setWebhookScheduleControlsEnabled(true)
                WebhookSyncWorker.schedule(this, candidate.intervalMinutes, candidate.wifiOnly)
                Toast.makeText(this, R.string.webhook_settings_saved, Toast.LENGTH_SHORT).show()
            } else {
                webhookStore.saveConfig(readWebhookConfigForAutoSave(enabled = false))
                setWebhookScheduleControlsEnabled(false)
                WebhookSyncWorker.cancel(this)
            }
        }

        binding.webhookWifiOnlySwitch.setOnCheckedChangeListener { _, _ ->
            val current = readWebhookConfigForAutoSave(enabled = binding.webhookToggle.isChecked)
            webhookStore.saveConfig(current)
            if (current.enabled && current.validate() is WebhookConfig.ValidationResult.Valid) {
                WebhookSyncWorker.schedule(this, current.intervalMinutes, current.wifiOnly)
            }
        }

        binding.webhookSaveButton.setOnClickListener {
            val candidate = readWebhookConfigFromInputs(enabled = binding.webhookToggle.isChecked)
            if (candidate.intervalMinutes !in WebhookConfigStore.MIN_INTERVAL_MINUTES..WebhookConfigStore.MAX_INTERVAL_MINUTES) {
                Toast.makeText(this, R.string.webhook_settings_interval_invalid, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (candidate.enabled) {
                val validation = candidate.validate()
                if (validation is WebhookConfig.ValidationResult.Invalid) {
                    Toast.makeText(this, validation.reason, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                webhookStore.saveConfig(candidate)
                WebhookSyncWorker.schedule(this, candidate.intervalMinutes, candidate.wifiOnly)
            } else {
                webhookStore.saveConfig(candidate)
            }
            Toast.makeText(this, R.string.webhook_settings_saved, Toast.LENGTH_SHORT).show()
        }

        binding.webhookSyncNowButton.setOnClickListener {
            val candidate = readWebhookConfigFromInputs(enabled = binding.webhookToggle.isChecked)
            val validation = candidate.validate()
            if (validation is WebhookConfig.ValidationResult.Invalid) {
                Toast.makeText(this, validation.reason, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            webhookStore.saveConfig(candidate)
            binding.webhookSyncNowButton.isEnabled = false
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    UsageSyncWorker.sync(this@ExportSettingsActivity)
                } catch (_: Exception) {
                    // Continue sending already-persisted rows even if system sync fails.
                }
                val db = HistoryDatabase.get(this@ExportSettingsActivity)
                val outcome = WebhookSyncCoordinator(
                    intervalDao = db.getUsageIntervalDao(),
                    screenEventDao = db.getScreenEventDao(),
                    configStore = webhookStore,
                    transport = HttpsWebhookTransport(),
                    labelResolver = PackageManagerAppLabelResolver(this@ExportSettingsActivity),
                    appMetadataResolver = PackageManagerAppMetadataResolver(
                        this@ExportSettingsActivity,
                        db.getAppColorDao()
                    )
                ).sync(ignoreEnabledFlag = true)

                withContext(Dispatchers.Main) {
                    binding.webhookSyncNowButton.isEnabled = true
                    showWebhookOutcomeToast(outcome)
                    refreshHealthCard()
                }
            }
        }

        binding.webhookResetCursorButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.webhook_settings_reset_title)
                .setMessage(R.string.webhook_settings_reset_message)
                .setPositiveButton(R.string.webhook_settings_reset_confirm) { _, _ ->
                    webhookStore.resetCursor()
                    Toast.makeText(this, R.string.webhook_settings_reset_done, Toast.LENGTH_SHORT).show()
                    refreshHealthCard()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun applyIntervalToInputs(intervalMinutes: Long) {
        if (intervalMinutes >= 60L && intervalMinutes % 60L == 0L) {
            setIntervalInput(intervalMinutes / 60L, INTERVAL_UNIT_HOURS)
        } else {
            setIntervalInput(intervalMinutes, INTERVAL_UNIT_MINUTES)
        }
    }

    private fun setIntervalInput(value: Long, unitPosition: Int) {
        binding.webhookIntervalValueInput.setText(value.toString())
        binding.webhookIntervalUnitSpinner.setSelection(unitPosition)
        updateShortIntervalWarning()
    }

    private fun parseWebhookIntervalMinutes(): Long {
        val raw = binding.webhookIntervalValueInput.text?.toString()?.trim().orEmpty()
        val value = raw.toLongOrNull() ?: return -1L
        if (value <= 0L) return -1L
        val isHours = binding.webhookIntervalUnitSpinner.selectedItemPosition == INTERVAL_UNIT_HOURS
        return if (isHours) {
            if (value > Long.MAX_VALUE / 60L) -1L else value * 60L
        } else {
            value
        }
    }

    private fun updateShortIntervalWarning() {
        val minutes = parseWebhookIntervalMinutes()
        binding.webhookShortIntervalWarning.visibility =
            if (minutes in WebhookConfigStore.MIN_INTERVAL_MINUTES until WebhookConfigStore.MIN_PERIODIC_INTERVAL_MINUTES) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun readWebhookConfigFromInputs(enabled: Boolean): WebhookConfig = WebhookConfig(
        enabled = enabled,
        endpointUrl = binding.webhookUrlInput.text?.toString().orEmpty(),
        hmacSecret = binding.webhookHmacSecretInput.text?.toString().orEmpty(),
        bearerToken = binding.webhookBearerTokenInput.text?.toString().orEmpty(),
        deviceId = binding.webhookDeviceIdInput.text?.toString().orEmpty(),
        intervalMinutes = parseWebhookIntervalMinutes(),
        wifiOnly = binding.webhookWifiOnlySwitch.isChecked,
        includeAppMetadata = binding.webhookIncludeMetadataSwitch.isChecked,
        includeAppIcons = binding.webhookIncludeIconsSwitch.isChecked,
        excludedPackages = excludedPackages,
        hiddenPackages = hiddenPackages
    )

    private fun readWebhookConfigForAutoSave(enabled: Boolean): WebhookConfig {
        val parsed = parseWebhookIntervalMinutes()
        val effectiveMinutes = if (parsed in WebhookConfigStore.MIN_INTERVAL_MINUTES..WebhookConfigStore.MAX_INTERVAL_MINUTES) {
            parsed
        } else {
            webhookStore.loadConfig().intervalMinutes
        }
        return readWebhookConfigFromInputs(enabled).copy(intervalMinutes = effectiveMinutes)
    }

    private fun updateWebhookIconsControlEnabled(metadataEnabled: Boolean) {
        binding.webhookIncludeIconsSwitch.isEnabled = metadataEnabled
        val alpha = if (metadataEnabled) 1f else 0.5f
        binding.webhookIncludeIconsSwitch.alpha = alpha
        binding.webhookIncludeIconsSubtitle.alpha = alpha
    }

    private fun updateAppRulesButtonLabel() {
        val totalRules = excludedPackages.size + hiddenPackages.size
        binding.webhookAppRulesButton.text = if (totalRules > 0) {
            getString(
                R.string.webhook_settings_app_rules_counts,
                excludedPackages.size,
                hiddenPackages.size
            )
        } else {
            getString(R.string.webhook_settings_app_rules)
        }
    }

    private fun setWebhookScheduleControlsEnabled(enabled: Boolean) {
        binding.webhookWifiOnlySwitch.isEnabled = enabled
    }

    private fun showWebhookOutcomeToast(outcome: WebhookSyncOutcome) {
        val message = when (outcome) {
            is WebhookSyncOutcome.Success -> when {
                outcome.batchesSent == 0 -> getString(R.string.webhook_settings_sync_up_to_date)
                outcome.intervalsSent == 0 && outcome.screenEventsSent == 0 && outcome.metadataPackagesSent > 0 ->
                    getString(R.string.webhook_settings_sync_metadata_success, outcome.metadataPackagesSent)
                outcome.hasMore -> getString(
                    R.string.webhook_settings_sync_success_more,
                    outcome.intervalsSent,
                    outcome.screenEventsSent
                )
                else -> getString(
                    R.string.webhook_settings_sync_success,
                    outcome.intervalsSent,
                    outcome.screenEventsSent
                )
            }
            is WebhookSyncOutcome.TransientFailure ->
                getString(R.string.webhook_settings_sync_failed, outcome.reason)
            is WebhookSyncOutcome.PermanentFailure ->
                getString(R.string.webhook_settings_sync_failed, outcome.reason)
            WebhookSyncOutcome.Disabled ->
                getString(R.string.webhook_settings_sync_up_to_date)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun setScheduleControlsEnabled(enabled: Boolean) {
        binding.exportIntervalSpinner.isEnabled = enabled
        binding.exportFixedFilenameSwitch.isEnabled = enabled
        binding.exportRemoveOldSwitch.isEnabled = enabled
        binding.exportCompressSwitch.isEnabled = enabled
    }

    private fun updateDirectoryLabel() {
        val uriString = prefs.getString(DatabaseExportWorker.PREF_EXPORT_URI, null)
        if (uriString.isNullOrBlank()) {
            binding.exportDirectoryLabel.setText(R.string.export_settings_no_directory)
            return
        }
        val uri = Uri.parse(uriString)
        val dir = try { DocumentFile.fromTreeUri(this, uri) } catch (_: SecurityException) { null }
        binding.exportDirectoryLabel.text = dir?.name ?: uri.lastPathSegment
    }

    private fun refreshHealthCard() {
        val ignoringBattery = (getSystemService(POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(packageName) == true
        val hasUsageAccess = UsageStatsManagerWrapper.isPermissionGranted(this)

        lifecycleScope.launch(Dispatchers.IO) {
            val db = HistoryDatabase.get(this@ExportSettingsActivity)
            val days = db.getUsageStatsDao().getDaysStoredAmount()
            val hours = db.getUsageStatsDao().getTotalTimeUsed() / 3_600_000L
            val intervals = db.getUsageIntervalDao().getCount()
            val screenEvs = db.getScreenEventDao().getCount()
            val syncTime = prefs.getLong(UsageSyncWorker.PREF_LAST_SYNC_TIME, 0L)
            val syncStatus = prefs.getString(UsageSyncWorker.PREF_LAST_SYNC_STATUS, "Never") ?: "Never"
            val expTime = prefs.getLong(DatabaseExportWorker.PREF_LAST_EXPORT_TIME, 0L)
            val expStatus = prefs.getString(DatabaseExportWorker.PREF_LAST_EXPORT_STATUS, "Never") ?: "Never"
            val expBytes = prefs.getLong(DatabaseExportWorker.PREF_LAST_EXPORT_BYTES, 0L)
            val sizeStr = if (expBytes > 0L) " • ${expBytes / 1024L} KB" else ""
            val webhookStatus = webhookStore.loadStatus()

            val summary = buildString {
                appendLine("Usage Access: ${if (hasUsageAccess) "Granted" else "MISSING (re-grant!)"}")
                appendLine("Battery Optimization: ${if (ignoringBattery) "Unrestricted (OK)" else "Restricted (tap below for ColorOS)"}")
                appendLine("Stored History: $days days • ${hours}h • $intervals sessions • $screenEvs screen events")
                appendLine("Last Sync: ${formatTime(syncTime)} ($syncStatus)")
                appendLine("Last Export: ${formatTime(expTime)} ($expStatus$sizeStr)")
                append("Last Webhook Sync: ${formatTime(webhookStatus.lastSyncTimeMs)} (${webhookStatus.lastSyncStatus})")
            }
            withContext(Dispatchers.Main) {
                binding.healthStatusText.text = summary
                binding.healthBatteryButton.isEnabled = !ignoringBattery
            }
        }
    }

    private fun formatTime(epochMs: Long): String =
        if (epochMs <= 0L) "Never"
        else DateUtils.getRelativeTimeSpanString(epochMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

    companion object {
        private val INTERVAL_VALUES = longArrayOf(6, 12, 24, 48, 168)
        private val INTERVAL_LABELS = arrayOf("6 hours", "12 hours", "24 hours", "48 hours", "7 days")
        private const val INTERVAL_UNIT_MINUTES = 0
        private const val INTERVAL_UNIT_HOURS = 1
    }
}
