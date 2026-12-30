package com.aistudio.eufytv.notifications

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration

/** True when running on an Android TV / Google TV device. */
fun Context.isTv(): Boolean {
    val umm = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager ?: return false
    return umm.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}
