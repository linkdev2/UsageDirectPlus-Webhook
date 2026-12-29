package godau.fynn.usagedirectplus.view.dialog

import android.content.pm.PackageManager
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import godau.fynn.usagedirectplus.R
import godau.fynn.usagedirectplus.databinding.DialogWebhookAppRulesBinding
import godau.fynn.usagedirectplus.databinding.RowWebhookAppRuleBinding
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.thread.AppInfoCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Two-tab dialog allowing users to configure per-app webhook privacy rules:
 * - **Excluded (Privacy)**: apps omitted completely before JSON serialization.
 * - **Hidden (`hiddenByUser`)**: apps still sent, flagged so receivers handle them carefully.
 */
class WebhookAppRulesDialog(
    private val activity: AppCompatActivity,
    initialExcluded: Set<String>,
    initialHidden: Set<String>,
    private val onSave: (excluded: Set<String>, hidden: Set<String>) -> Unit
) {
    private val excluded = HashSet(initialExcluded)
    private val hidden = HashSet(initialHidden)
    private var activeTab = TAB_EXCLUDED
    private var allItems: List<AppRuleItem> = emptyList()
    private var searchQuery: String = ""
    private var loadJob: Job? = null

    private data class AppRuleItem(
        val packageName: String,
        val label: String
    )

    fun show() {
        val binding = DialogWebhookAppRulesBinding.inflate(LayoutInflater.from(activity))
        val adapter = AppRulesAdapter()

        binding.appRulesRecycler.layoutManager = LinearLayoutManager(activity)
        binding.appRulesRecycler.adapter = adapter

        binding.appRulesTabs.addTab(
            binding.appRulesTabs.newTab().setText(R.string.webhook_app_rules_tab_excluded)
        )
        binding.appRulesTabs.addTab(
            binding.appRulesTabs.newTab().setText(R.string.webhook_app_rules_tab_hidden)
        )
        binding.appRulesTabDescription.setText(R.string.webhook_app_rules_desc_excluded)

        binding.appRulesTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                activeTab = tab.position
                binding.appRulesTabDescription.setText(
                    if (activeTab == TAB_EXCLUDED) {
                        R.string.webhook_app_rules_desc_excluded
                    } else {
                        R.string.webhook_app_rules_desc_hidden
                    }
                )
                adapter.notifyDataSetChanged()
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        binding.appRulesSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty().trim().lowercase(Locale.US)
                applyFilter(binding, adapter)
            }
        })

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.webhook_app_rules_title)
            .setView(binding.root)
            .setPositiveButton(R.string.webhook_settings_save) { _, _ ->
                onSave(excluded.toSet(), hidden.toSet())
            }
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnDismissListener {
            loadJob?.cancel()
            loadJob = null
        }

        dialog.show()

        loadJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            val loaded = loadAppItems()
            withContext(Dispatchers.Main) {
                allItems = loaded
                binding.appRulesLoading.visibility = View.GONE
                applyFilter(binding, adapter)
            }
            loadMissingIcons(loaded.map { it.packageName }, adapter)
        }
    }

    private fun applyFilter(binding: DialogWebhookAppRulesBinding, adapter: AppRulesAdapter) {
        val filtered = if (searchQuery.isEmpty()) {
            allItems
        } else {
            allItems.filter {
                it.label.lowercase(Locale.US).contains(searchQuery) ||
                    it.packageName.lowercase(Locale.US).contains(searchQuery)
            }
        }
        adapter.submitList(filtered)
        val showEmpty = binding.appRulesLoading.visibility != View.VISIBLE && filtered.isEmpty()
        binding.appRulesEmpty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        binding.appRulesRecycler.visibility = if (showEmpty) View.GONE else View.VISIBLE
    }

    private fun loadAppItems(): List<AppRuleItem> {
        val pm = activity.packageManager
        val packages = LinkedHashSet<String>()
        try {
            packages.addAll(HistoryDatabase.get(activity).getUsageStatsDao().getTotalTimePerApp().keys)
        } catch (_: RuntimeException) {
            // Continue with installed apps and existing rules.
        }
        try {
            @Suppress("DEPRECATION")
            for (appInfo in pm.getInstalledApplications(0)) {
                packages.add(appInfo.packageName)
            }
        } catch (_: RuntimeException) {
            // Continue with history and existing rules.
        }
        packages.addAll(excluded)
        packages.addAll(hidden)

        return packages.map { pkg ->
            val cached = AppInfoCache.nameMap[pkg]?.trim()?.takeIf { it.isNotEmpty() }
            val resolved = cached ?: try {
                val info = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(info).toString().trim().takeIf { it.isNotEmpty() }?.also {
                    AppInfoCache.nameMap[pkg] = it
                }
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            AppRuleItem(packageName = pkg, label = resolved ?: pkg)
        }.sortedWith(
            compareBy<AppRuleItem> { it.label.lowercase(Locale.US) }
                .thenBy { it.packageName }
        )
    }

    private suspend fun loadMissingIcons(packageNames: List<String>, adapter: AppRulesAdapter) {
        val pm = activity.packageManager
        var loadedAny = false
        for (pkg in packageNames) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (AppInfoCache.iconMap.containsKey(pkg)) continue
            try {
                AppInfoCache.iconMap[pkg] = pm.getApplicationIcon(pkg)
                loadedAny = true
            } catch (_: PackageManager.NameNotFoundException) {
                // Skip uninstalled packages.
            } catch (_: RuntimeException) {
                // Skip inaccessible icons.
            }
        }
        if (loadedAny) {
            withContext(Dispatchers.Main) {
                adapter.notifyDataSetChanged()
            }
        }
    }

    private inner class AppRulesAdapter : RecyclerView.Adapter<AppRulesAdapter.ViewHolder>() {
        private var items: List<AppRuleItem> = emptyList()

        fun submitList(next: List<AppRuleItem>) {
            items = next
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(RowWebhookAppRuleBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val targetSet = if (activeTab == TAB_EXCLUDED) excluded else hidden
            val isChecked = item.packageName in targetSet

            holder.binding.appRuleLabel.text = item.label
            holder.binding.appRulePackage.text = item.packageName
            holder.binding.appRuleIcon.setImageDrawable(AppInfoCache.iconMap[item.packageName])

            val showExcludedNotice = activeTab == TAB_HIDDEN && item.packageName in excluded
            holder.binding.appRuleBadge.visibility = if (showExcludedNotice) View.VISIBLE else View.GONE

            holder.binding.appRuleCheckbox.setOnCheckedChangeListener(null)
            holder.binding.appRuleCheckbox.isChecked = isChecked
            holder.binding.appRuleCheckbox.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    targetSet.add(item.packageName)
                } else {
                    targetSet.remove(item.packageName)
                }
            }

            holder.binding.root.setOnClickListener {
                holder.binding.appRuleCheckbox.isChecked = !holder.binding.appRuleCheckbox.isChecked
            }
        }

        inner class ViewHolder(val binding: RowWebhookAppRuleBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        private const val TAB_EXCLUDED = 0
        private const val TAB_HIDDEN = 1
    }
}
