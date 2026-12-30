package com.aistudio.eufytv.notifications

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.aistudio.eufytv.notifications.popup.PopupController
import com.aistudio.eufytv.notifications.settings.Settings
import io.github.adamstottdev.updater.AppUpdater
import io.github.adamstottdev.updater.BackgroundPrompt
import io.github.adamstottdev.updater.PromptGate
import io.github.adamstottdev.updater.UpdaterConfig

class EufyTvApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (!isMainProcess()) return // the Eufy connection's own process doesn't need it
        if (!UPDATES_ENABLED) return
        AppUpdater.init(
            this,
            UpdaterConfig(
                owner = UPDATES_OWNER,
                repo = UPDATES_REPO,
                assetPattern = UPDATES_ASSET_PATTERN,
                backgroundPrompt = BackgroundPrompt.BANNER,
            ),
        )
        // Update messages never cover a doorbell pop-up, and respect quiet hours.
        AppUpdater.promptGate = PromptGate { canShowUpdates(this) }
    }

    private fun isMainProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) getProcessName()
        else runCatching { java.io.File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrNull()
        return name == null || name == packageName
    }

    private fun canShowUpdates(context: Context): Boolean =
        !PopupController.isActive &&
            !Settings(context).isQuietNow() &&
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    companion object {
        /**
         * Auto-updates pull APK releases published by this repository's GitHub Actions workflow.
         */
        const val UPDATES_ENABLED = true
        private const val UPDATES_OWNER = "sssolorzanooo-lgtm"
        private const val UPDATES_REPO = "Eufy-TV-Notifications"
        private val UPDATES_ASSET_PATTERN = Regex("""eufy-tv-notifications-.*\.apk""")
    }
}
