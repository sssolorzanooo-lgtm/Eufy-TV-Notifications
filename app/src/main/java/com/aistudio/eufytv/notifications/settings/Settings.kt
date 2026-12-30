package com.aistudio.eufytv.notifications.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import androidx.preference.PreferenceManager
import com.aistudio.eufytv.notifications.eufy.EufyConnection
import com.aistudio.eufytv.notifications.isTv
import java.util.Calendar

/** Typed access to everything the user can change on the settings screen. */
class Settings(context: Context) {
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    private val isTv: Boolean = context.isTv()

    enum class PopupMode { PIP, FULLSCREEN }
    enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }
    enum class Audio { OFF, ON, RING_ONLY }
    enum class ShowWhen { ALWAYS, IDLE_ONLY }

    val serviceEnabled get() = prefs.getBoolean(KEY_SERVICE_ENABLED, true)

    val triggerRing get() = prefs.getBoolean("trigger_ring", true)
    val triggerMotion get() = prefs.getBoolean("trigger_motion", true)
    val triggerPerson get() = prefs.getBoolean("trigger_person", true)

    /** How a pop-up looks; there is one set for when the TV is on and one for when the pop-up wakes it. */
    data class Style(
        val mode: PopupMode,
        /** Pop-up height as a fraction of the screen height (picture-in-picture only). */
        val heightFraction: Float,
        val corner: Corner,
        val durationSeconds: Int,
        val audio: Audio,
    )

    /** The style to use, depending on whether the TV was asleep when the event came in. */
    fun style(asleep: Boolean): Style = if (!asleep) Style(
        mode = enumPref("popup_mode", PopupMode.PIP),
        heightFraction = popupSizePercent / 100f,
        corner = enumPref("pip_corner", Corner.TOP_RIGHT),
        durationSeconds = prefs.getInt("popup_duration", 30).coerceIn(5, 300),
        audio = enumPref("audio", Audio.RING_ONLY),
    ) else Style(
        mode = enumPref(ASLEEP + "popup_mode", PopupMode.FULLSCREEN),
        heightFraction = prefs.getInt(ASLEEP + KEY_POPUP_SIZE, popupSizePercent).coerceIn(20, 100) / 100f,
        corner = enumPref(ASLEEP + "pip_corner", enumPref("pip_corner", Corner.TOP_RIGHT)),
        durationSeconds = prefs.getInt(ASLEEP + "popup_duration", prefs.getInt("popup_duration", 30)).coerceIn(5, 300),
        audio = enumPref(ASLEEP + "audio", enumPref("audio", Audio.RING_ONLY)),
    )

    /** Starts the "TV asleep" size, position, time and sound from the "TV on" ones, the first time. */
    fun seedAsleepStyle() {
        if (prefs.contains(ASLEEP + "popup_duration")) return
        val on = style(asleep = false)
        prefs.edit()
            .putInt(ASLEEP + KEY_POPUP_SIZE, popupSizePercent)
            .putString(ASLEEP + "pip_corner", on.corner.name.lowercase())
            .putInt(ASLEEP + "popup_duration", on.durationSeconds)
            .putString(ASLEEP + "audio", on.audio.name.lowercase())
            .apply()
    }

    /** Picture-in-picture height in % of the screen height while the TV is on, set with a slider. */
    val popupSizePercent: Int
        get() = if (prefs.contains(KEY_POPUP_SIZE)) prefs.getInt(KEY_POPUP_SIZE, 50).coerceIn(20, 100)
        else when (prefs.getString("pip_size", "medium")) { // the older Small/Medium/Large choice
            "small" -> 35
            "large" -> 70
            else -> 50
        }

    val extendOnMotion get() = prefs.getBoolean("extend_on_motion", true)
    val showLabel get() = prefs.getBoolean("show_label", true)
    val backCloses get() = prefs.getBoolean("back_closes", true)
    val showWhen get() = enumPref("show_when", ShowWhen.ALWAYS)
    val wakeScreen get() = prefs.getBoolean("wake_screen", true)
    val sleepAfter get() = prefs.getBoolean("sleep_after", isTv)
    val cooldownSeconds get() = (prefs.getString("cooldown", "10") ?: "10").toIntOrNull() ?: 10

    /** Writes non-TV defaults once before inflating XML preferences whose defaultValue targets TV. */
    fun seedDeviceDefaults() {
        if (!isTv && !prefs.contains("sleep_after")) {
            prefs.edit().putBoolean("sleep_after", false).apply()
        }
    }

    val quietHoursEnabled get() = prefs.getBoolean("quiet_enabled", false)
    val quietStartHour get() = (prefs.getString("quiet_start", "23") ?: "23").toInt()
    val quietEndHour get() = (prefs.getString("quiet_end", "7") ?: "7").toInt()
    val quietAllowsRings get() = prefs.getBoolean("quiet_allow_ring", true)

    val localOnly get() = prefs.getBoolean("local_only", true)

    /** Minutes between on-screen reminders while something is wrong; 0 = remind once. */
    val problemReminderMinutes get() = (prefs.getString("problem_reminder", "30") ?: "30").toIntOrNull() ?: 30

    /**
     * Cameras that pop up. If the new key was never saved, migrate the old
     * single-camera "popup_camera" value; if there is none, default to the
     * doorbell (or the first camera if there is no doorbell). If the user
     * saved an empty selection, no camera pops up.
     */
    val popupCameras: Set<String>
        get() {
            if (prefs.contains(KEY_CAMERAS)) {
                return prefs.getStringSet(KEY_CAMERAS, emptySet())?.toSet() ?: emptySet()
            }
            val legacy = prefs.getString(LEGACY_KEY_CAMERA, null)?.takeIf { it.isNotBlank() }
            if (legacy != null) {
                val migrated = setOf(legacy)
                prefs.edit().putStringSet(KEY_CAMERAS, migrated).apply()
                return migrated
            }
            return EufyConnection.cameras
                .let { cams -> (cams.firstOrNull { it.isDoorbell } ?: cams.firstOrNull())?.serial }
                ?.let { setOf(it) }
                ?: emptySet()
        }

    fun isWatched(serial: String): Boolean = serial in popupCameras

    fun setPopupCameras(serials: Set<String>) {
        prefs.edit().putStringSet(KEY_CAMERAS, serials.toSet()).apply()
    }

    /** Whether newest motion/person events take over instead of fixed camera priority. */
    var followMotion: Boolean
        get() = prefs.getBoolean(KEY_FOLLOW_MOTION, false)
        set(value) = prefs.edit().putBoolean(KEY_FOLLOW_MOTION, value).apply()

    /** Whether higher-priority cameras can switch the live picture-in-picture stream. */
    var priorityOrderEnabled: Boolean
        get() = prefs.getBoolean(KEY_PRIORITY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_PRIORITY_ENABLED, value).apply()

    /**
     * Ordered camera serials from highest priority (index 0) to lowest.
     * Stored as a comma-separated string because SharedPreferences StringSet is unordered.
     */
    val priorityOrder: List<String>
        get() = prefs.getString(KEY_PRIORITY_CAMERAS, "")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun setPriorityOrder(serials: List<String>) {
        val cleaned = serials.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
        prefs.edit().putString(KEY_PRIORITY_CAMERAS, cleaned).apply()
    }

    /** Active priority list filtered to known and watched cameras without erasing saved serials. */
    fun effectivePriorityOrder(): List<String> {
        val saved = priorityOrder
        if (saved.isEmpty()) return emptyList()
        val known = EufyConnection.cameras.map { it.serial }.toSet()
        val watched = popupCameras
        return saved.filter { (known.isEmpty() || it in known) && it in watched }
    }

    /** Whether manually closing a pop-up pauses motion/person alerts for a configured time. */
    val dismissSnoozeEnabled get() = prefs.getBoolean(KEY_DISMISS_SNOOZE_ENABLED, true)

    /** How many minutes motion/person alerts stay snoozed after manually closing a pop-up (1..60). */
    val dismissSnoozeMinutes get() = prefs.getInt(KEY_DISMISS_SNOOZE_MINUTES, 5).coerceIn(1, 60)

    val keepAwake get() = prefs.getBoolean("keep_awake", true)

    fun isQuietNow(now: Calendar = Calendar.getInstance()): Boolean {
        if (!quietHoursEnabled) return false
        val h = now.get(Calendar.HOUR_OF_DAY)
        val start = quietStartHour
        val end = quietEndHour
        return if (start == end) false
        else if (start < end) h in start until end
        else h >= start || h < end // spans midnight
    }

    private inline fun <reified T : Enum<T>> enumPref(key: String, default: T): T {
        val raw = prefs.getString(key, null) ?: return default
        return enumValues<T>().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: default
    }

    /** Whether experimental Eufy Mega device support (@mega-yfue/eufy-sdk) is enabled. */
    val experimentalAddDevices get() = prefs.getBoolean(KEY_EXPERIMENTAL_ADD_DEVICES, false)

    var expSdkLastCheck: Long
        get() = prefs.getLong(KEY_EXP_SDK_LAST_CHECK, 0L)
        set(value) = prefs.edit().putLong(KEY_EXP_SDK_LAST_CHECK, value).apply()

    var expSdkLatestVersion: String?
        get() = prefs.getString(KEY_EXP_SDK_LATEST_VERSION, null)
        set(value) = prefs.edit().putString(KEY_EXP_SDK_LATEST_VERSION, value).apply()

    var expSdkLastError: String?
        get() = prefs.getString(KEY_EXP_SDK_LAST_ERROR, null)
        set(value) = prefs.edit().putString(KEY_EXP_SDK_LAST_ERROR, value).apply()

    /**
     * Enables experimental Mega mode by default once on 64-bit devices, running the same
     * settings backup as [enterExperimentalMode]. Never overrides a user's saved choice.
     */
    fun seedExperimentalDefault() {
        if (!Process.is64Bit()) return
        if (prefs.getBoolean(KEY_EXPERIMENTAL_DEFAULT_APPLIED, false)) return
        prefs.edit().putBoolean(KEY_EXPERIMENTAL_DEFAULT_APPLIED, true).commit()
        if (!prefs.contains(KEY_EXPERIMENTAL_ADD_DEVICES)) {
            enterExperimentalMode()
        }
    }

    /**
     * Switches into experimental Mega mode, snapshotting original camera/priority settings
     * and restoring any previously saved experimental selections.
     */
    fun enterExperimentalMode() {
        val editor = prefs.edit()
        if (!prefs.getBoolean(KEY_LEGACY_BACKUP_SAVED, false)) {
            val hasCameras = prefs.contains(KEY_CAMERAS)
            editor.putBoolean(KEY_LEGACY_BACKUP_HAS_CAMERAS, hasCameras)
            if (hasCameras) {
                editor.putStringSet(KEY_LEGACY_BACKUP_CAMERAS, prefs.getStringSet(KEY_CAMERAS, emptySet())?.toSet() ?: emptySet())
            } else {
                editor.remove(KEY_LEGACY_BACKUP_CAMERAS)
            }
            editor.putBoolean(KEY_LEGACY_BACKUP_PRIORITY_ENABLED, prefs.getBoolean(KEY_PRIORITY_ENABLED, false))
            editor.putString(KEY_LEGACY_BACKUP_PRIORITY_CAMERAS, prefs.getString(KEY_PRIORITY_CAMERAS, ""))
            editor.putBoolean(KEY_LEGACY_BACKUP_SAVED, true)
        }
        if (prefs.contains(KEY_EXP_SAVED_HAS_CAMERAS)) {
            if (prefs.getBoolean(KEY_EXP_SAVED_HAS_CAMERAS, false)) {
                editor.putStringSet(KEY_CAMERAS, prefs.getStringSet(KEY_EXP_SAVED_CAMERAS, emptySet())?.toSet() ?: emptySet())
            } else {
                editor.remove(KEY_CAMERAS)
            }
            editor.putBoolean(KEY_PRIORITY_ENABLED, prefs.getBoolean(KEY_EXP_SAVED_PRIORITY_ENABLED, false))
            editor.putString(KEY_PRIORITY_CAMERAS, prefs.getString(KEY_EXP_SAVED_PRIORITY_CAMERAS, ""))
        }
        editor.putBoolean(KEY_EXPERIMENTAL_ADD_DEVICES, true)
        editor.commit()
    }

    /**
     * Exits experimental Mega mode, saving current experimental selections and restoring
     * the exact original legacy camera/priority settings.
     */
    fun exitExperimentalMode() {
        val editor = prefs.edit()
        val hasExpCameras = prefs.contains(KEY_CAMERAS)
        editor.putBoolean(KEY_EXP_SAVED_HAS_CAMERAS, hasExpCameras)
        if (hasExpCameras) {
            editor.putStringSet(KEY_EXP_SAVED_CAMERAS, prefs.getStringSet(KEY_CAMERAS, emptySet())?.toSet() ?: emptySet())
        } else {
            editor.remove(KEY_EXP_SAVED_CAMERAS)
        }
        editor.putBoolean(KEY_EXP_SAVED_PRIORITY_ENABLED, prefs.getBoolean(KEY_PRIORITY_ENABLED, false))
        editor.putString(KEY_EXP_SAVED_PRIORITY_CAMERAS, prefs.getString(KEY_PRIORITY_CAMERAS, ""))

        if (prefs.getBoolean(KEY_LEGACY_BACKUP_SAVED, false)) {
            if (prefs.getBoolean(KEY_LEGACY_BACKUP_HAS_CAMERAS, false)) {
                editor.putStringSet(KEY_CAMERAS, prefs.getStringSet(KEY_LEGACY_BACKUP_CAMERAS, emptySet())?.toSet() ?: emptySet())
            } else {
                editor.remove(KEY_CAMERAS)
            }
            editor.putBoolean(KEY_PRIORITY_ENABLED, prefs.getBoolean(KEY_LEGACY_BACKUP_PRIORITY_ENABLED, false))
            editor.putString(KEY_PRIORITY_CAMERAS, prefs.getString(KEY_LEGACY_BACKUP_PRIORITY_CAMERAS, ""))
            editor.putBoolean(KEY_LEGACY_BACKUP_SAVED, false)
        }
        editor.putBoolean(KEY_EXPERIMENTAL_ADD_DEVICES, false)
        editor.commit()
    }

    /** True once the first-run setup guide was finished or skipped. */
    var setupDone: Boolean
        get() = prefs.getBoolean(KEY_SETUP_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_SETUP_DONE, value).apply()

    companion object {
        const val KEY_SERVICE_ENABLED = "service_enabled"
        const val KEY_SETUP_DONE = "setup_done"
        const val KEY_CAMERAS = "popup_cameras"
        const val LEGACY_KEY_CAMERA = "popup_camera"
        const val KEY_POPUP_SIZE = "popup_size"
        const val KEY_FOLLOW_MOTION = "follow_motion"
        const val KEY_PRIORITY_ENABLED = "priority_order_enabled"
        const val KEY_PRIORITY_CAMERAS = "priority_cameras"
        const val KEY_DISMISS_SNOOZE_ENABLED = "dismiss_snooze_enabled"
        const val KEY_DISMISS_SNOOZE_MINUTES = "dismiss_snooze_minutes"
        const val KEY_EXPERIMENTAL_ADD_DEVICES = "experimental_add_devices"
        private const val KEY_EXPERIMENTAL_DEFAULT_APPLIED = "experimental_default_applied"
        private const val KEY_LEGACY_BACKUP_SAVED = "legacy_backup_saved"
        private const val KEY_LEGACY_BACKUP_HAS_CAMERAS = "legacy_backup_has_cameras"
        private const val KEY_LEGACY_BACKUP_CAMERAS = "legacy_backup_cameras"
        private const val KEY_LEGACY_BACKUP_PRIORITY_ENABLED = "legacy_backup_priority_enabled"
        private const val KEY_LEGACY_BACKUP_PRIORITY_CAMERAS = "legacy_backup_priority_cameras"
        private const val KEY_EXP_SAVED_HAS_CAMERAS = "experimental_saved_has_cameras"
        private const val KEY_EXP_SAVED_CAMERAS = "experimental_saved_cameras"
        private const val KEY_EXP_SAVED_PRIORITY_ENABLED = "experimental_saved_priority_enabled"
        private const val KEY_EXP_SAVED_PRIORITY_CAMERAS = "experimental_saved_priority_cameras"
        private const val KEY_EXP_SDK_LAST_CHECK = "experimental_sdk_last_check"
        private const val KEY_EXP_SDK_LATEST_VERSION = "experimental_sdk_latest_version"
        private const val KEY_EXP_SDK_LAST_ERROR = "experimental_sdk_last_error"
        const val MEGA_SDK_VERSION = "0.8.0"
        /** Prefix for the settings used when the pop-up wakes the TV. */
        const val ASLEEP = "asleep_"
    }
}
