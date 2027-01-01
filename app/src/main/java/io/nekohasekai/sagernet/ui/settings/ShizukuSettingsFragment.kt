package io.nekohasekai.sagernet.ui.settings

import android.os.Bundle
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.FixedLinearLayoutManager
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.shizuku.ShizukuKeepAliveManager
import kotlinx.coroutines.launch

/**
 * kirz-fork: Shizuku keep-alive (十字库保活), standard tier ported from the FlClash fork: deviceidle
 * whitelist, RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND appops and the active standby bucket, applied
 * through a Shizuku user service, plus OriginOS system-settings shortcuts.
 */
class ShizukuSettingsFragment : androidx.preference.PreferenceFragmentCompat() {

    private val statusListener: () -> Unit = {
        view?.post { if (isAdded) refreshStatus() }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        addPreferencesFromResource(R.xml.settings_shizuku)

        findPreference<Preference>("shizukuRequestPermission")!!.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val result = ShizukuKeepAliveManager.requestPermission(requireContext())
                val error = result["error"] as? String ?: ""
                if (error.isNotEmpty()) snackbar(error)
                refreshStatus()
            }
            true
        }
        findPreference<Preference>("shizukuApply")!!.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val result = ShizukuKeepAliveManager.applyKeepAlive(requireContext())
                snackbar(summarize(result))
                refreshStatus()
            }
            true
        }
        findPreference<Preference>("shizukuRecheck")!!.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val result = ShizukuKeepAliveManager.queryKeepAliveStatus(requireContext())
                snackbar(summarize(result))
                refreshStatus()
            }
            true
        }
        bindShortcut("shizukuBatteryOptimization") {
            ShizukuKeepAliveManager.openBatteryOptimizationDialog(requireContext())
        }
        bindShortcut("shizukuPowerSettings") {
            ShizukuKeepAliveManager.openOriginOsPowerSettings(requireContext())
        }
        bindShortcut("shizukuAutoStartSettings") {
            ShizukuKeepAliveManager.openOriginOsAutoStartSettings(requireContext())
        }
        bindShortcut("shizukuVpnSettings") {
            ShizukuKeepAliveManager.openVpnSettings(requireContext())
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listView.layoutManager = FixedLinearLayoutManager(listView)
        ShizukuKeepAliveManager.addStatusListener(statusListener)
        refreshStatus()
    }

    override fun onDestroyView() {
        ShizukuKeepAliveManager.removeStatusListener(statusListener)
        super.onDestroyView()
    }

    private fun bindShortcut(key: String, action: () -> Map<String, Any>) {
        findPreference<Preference>(key)!!.setOnPreferenceClickListener {
            val message = action()["message"] as? String ?: ""
            if (message.isNotEmpty()) snackbar(message)
            true
        }
    }

    private fun refreshStatus() {
        val env = ShizukuKeepAliveManager.getEnvironment(requireContext())
        val stateText = when (env["state"] as? String) {
            "ready" -> getString(R.string.shizuku_state_ready)
            "unauthorized" -> getString(R.string.shizuku_state_unauthorized)
            "notRunning" -> getString(R.string.shizuku_state_not_running)
            else -> getString(R.string.shizuku_state_not_installed)
        }
        val battery = if (env["isIgnoringBatteryOptimizations"] == true) {
            getString(R.string.shizuku_battery_ignored)
        } else {
            getString(R.string.shizuku_battery_not_ignored)
        }
        findPreference<Preference>("shizukuStatus")?.summary = "$stateText\n$battery"
    }

    private fun summarize(result: Map<String, Any>): String {
        val error = result["error"] as? String ?: ""
        if (error.isNotEmpty()) return error
        @Suppress("UNCHECKED_CAST")
        val items = result["items"] as? List<Map<String, Any>> ?: emptyList()
        if (items.isEmpty()) return getString(R.string.shizuku_no_result)
        val labels = mapOf(
            "deviceidle" to getString(R.string.shizuku_item_deviceidle),
            "runInBackground" to getString(R.string.shizuku_item_run_in_background),
            "runAnyInBackground" to getString(R.string.shizuku_item_run_any_in_background),
            "standbyBucket" to getString(R.string.shizuku_item_standby_bucket),
        )
        return items.joinToString("\n") { item ->
            val label = labels[item["id"] as? String] ?: (item["id"] as? String ?: "")
            val mark = if (item["verified"] == true) "✓" else "✗"
            "$mark $label：${item["rawValue"] as? String ?: ""}"
        }
    }
}
