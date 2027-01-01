package io.nekohasekai.sagernet.ui.settings

import android.os.Bundle
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.safeSnackbar
import io.nekohasekai.sagernet.shizuku.ShizukuKeepAliveManager
import kotlinx.coroutines.launch

/**
 * kirz-fork: Shizuku keep-alive (十字库保活), standard tier ported from the FlClash fork: deviceidle
 * whitelist, RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND appops and the active standby bucket, applied
 * through a Shizuku user service, plus OriginOS system-settings shortcuts.
 */
class ShizukuSettingsFragment : SettingsScreenFragment(R.xml.settings_shizuku) {

    override val reloadMatters: Boolean get() = false

    private val statusListener: () -> Unit = {
        view?.post { if (isAdded && view != null) refreshStatus() }
    }

    override fun bind() {
        findPreference<Preference>("shizukuRequestPermission")?.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val ctx = context ?: return@launch
                val result = ShizukuKeepAliveManager.requestPermission(ctx)
                if (!isAdded || view == null) return@launch
                val error = result["error"] as? String ?: ""
                if (error.isNotEmpty()) safeSnackbar(error)
                refreshStatus()
            }
            true
        }
        findPreference<Preference>("shizukuApply")?.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val ctx = context ?: return@launch
                val result = ShizukuKeepAliveManager.applyKeepAlive(ctx)
                if (!isAdded || view == null) return@launch
                showResult(summarize(result))
                refreshStatus()
            }
            true
        }
        findPreference<Preference>("shizukuRecheck")?.setOnPreferenceClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val ctx = context ?: return@launch
                val result = ShizukuKeepAliveManager.queryKeepAliveStatus(ctx)
                if (!isAdded || view == null) return@launch
                showResult(summarize(result))
                refreshStatus()
            }
            true
        }
        bindShortcut("shizukuBatteryOptimization") {
            ShizukuKeepAliveManager.openBatteryOptimizationDialog(it)
        }
        bindShortcut("shizukuPowerSettings") {
            ShizukuKeepAliveManager.openOriginOsPowerSettings(it)
        }
        bindShortcut("shizukuAutoStartSettings") {
            ShizukuKeepAliveManager.openOriginOsAutoStartSettings(it)
        }
        bindShortcut("shizukuVpnSettings") {
            ShizukuKeepAliveManager.openVpnSettings(it)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ShizukuKeepAliveManager.addStatusListener(statusListener)
        refreshStatus()
    }

    override fun onDestroyView() {
        ShizukuKeepAliveManager.removeStatusListener(statusListener)
        super.onDestroyView()
    }

    private fun bindShortcut(key: String, action: (android.content.Context) -> Map<String, Any>) {
        findPreference<Preference>(key)?.setOnPreferenceClickListener {
            val ctx = context ?: return@setOnPreferenceClickListener true
            val message = action(ctx)["message"] as? String ?: ""
            if (message.isNotEmpty()) safeSnackbar(message)
            true
        }
    }

    // kirz-fork fix: keep the last result on the page; a transient snackbar alone was missed.
    private var lastResult: String = ""

    private fun showResult(text: String) {
        lastResult = text
        safeSnackbar(text)
        refreshStatus()
    }

    private fun refreshStatus() {
        val ctx = context ?: return
        val env = ShizukuKeepAliveManager.getEnvironment(ctx)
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
        findPreference<Preference>("shizukuStatus")?.summary =
            if (lastResult.isEmpty()) "$stateText\n$battery" else "$stateText\n$battery\n$lastResult"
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
