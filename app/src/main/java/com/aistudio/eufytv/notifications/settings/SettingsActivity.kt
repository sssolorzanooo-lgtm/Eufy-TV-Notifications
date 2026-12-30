package com.aistudio.eufytv.notifications.settings

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import com.aistudio.eufytv.notifications.EufyTvApp
import com.aistudio.eufytv.notifications.eufy.AccountStore
import com.aistudio.eufytv.notifications.service.DoorbellService
import io.github.adamstottdev.updater.AppUpdater

class SettingsActivity : AppCompatActivity(), PreferenceFragmentCompat.OnPreferenceStartScreenCallback {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        findViewById<android.view.View>(android.R.id.content)?.let { root ->
            ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        if (Settings(this).serviceEnabled) DoorbellService.start(this)
        if (savedInstanceState == null) {
            val settings = Settings(this)
            if (!settings.setupDone) {
                // Someone who signed in before the guide existed is already set up.
                if (AccountStore(this).email != null) settings.setupDone = true
                else SetupActivity.start(this)
            }
            supportFragmentManager.beginTransaction()
                .replace(android.R.id.content, SettingsHomeFragment())
                .commit()
        }
    }

    override fun onResume() {
        super.onResume()
        // Offer a new version, if the daily check found one (once each time the app starts),
        // but not on top of the setup guide.
        if (EufyTvApp.UPDATES_ENABLED && Settings(this).setupDone) AppUpdater.showIfAvailable(this)
    }

    /** Opens a sub-menu; Back returns to the main list. */
    override fun onPreferenceStartScreen(caller: PreferenceFragmentCompat, pref: PreferenceScreen): Boolean {
        supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, SettingsFragment.forScreen(pref.key))
            .addToBackStack(pref.key)
            .commit()
        return true
    }
}
