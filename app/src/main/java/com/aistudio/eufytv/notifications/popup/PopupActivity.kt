package com.aistudio.eufytv.notifications.popup

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowManager

/** Full-screen pop-up, used when the overlay permission has not been granted. */
class PopupActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = PopupController.attachActivity(this)
        if (view == null) {
            finish()
            return
        }
        setContentView(view)
        view.requestFocus()
    }

    internal fun replaceContent(view: android.view.View) {
        setContentView(view)
        view.requestFocus()
    }

    override fun onDestroy() {
        PopupController.activityClosed(this)
        super.onDestroy()
    }
}
