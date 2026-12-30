package com.aistudio.eufytv.notifications.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Backs up and restores default SharedPreferences to
 * `Documents/EufyNotifications/settings-backup.json`.
 *
 * The separate `"account"` SharedPreferences file (email, encrypted password,
 * country) and any password/token/session keys are strictly excluded.
 */
object SettingsBackup {
    const val FORMAT_VERSION = 1
    const val FOLDER_NAME = "EufyNotifications"
    const val FILE_NAME = "settings-backup.json"
    const val RELATIVE_PATH = "Documents/$FOLDER_NAME/$FILE_NAME"
    const val ADB_GRANT_COMMAND =
        "adb shell appops set --uid com.aistudio.eufytv.notifications MANAGE_EXTERNAL_STORAGE allow"

    private const val MAX_FILE_BYTES = 1_048_576L

    private const val TYPE_BOOLEAN = "boolean"
    private const val TYPE_INT = "int"
    private const val TYPE_LONG = "long"
    private const val TYPE_FLOAT = "float"
    private const val TYPE_STRING = "string"
    private const val TYPE_STRING_SET = "string_set"

    private val VALID_TYPES = setOf(
        TYPE_BOOLEAN,
        TYPE_INT,
        TYPE_LONG,
        TYPE_FLOAT,
        TYPE_STRING,
        TYPE_STRING_SET,
    )

    /** Expected type for every known preference key. Unknown keys are ignored on restore. */
    private val KNOWN_KEYS = mapOf(
        Settings.KEY_SERVICE_ENABLED to TYPE_BOOLEAN,
        Settings.KEY_SETUP_DONE to TYPE_BOOLEAN,
        Settings.KEY_CAMERAS to TYPE_STRING_SET,
        Settings.LEGACY_KEY_CAMERA to TYPE_STRING,
        Settings.KEY_POPUP_SIZE to TYPE_INT,
        "pip_size" to TYPE_STRING,
        "trigger_ring" to TYPE_BOOLEAN,
        "trigger_motion" to TYPE_BOOLEAN,
        "trigger_person" to TYPE_BOOLEAN,
        "show_when" to TYPE_STRING,
        "cooldown" to TYPE_STRING,
        "quiet_enabled" to TYPE_BOOLEAN,
        "quiet_start" to TYPE_STRING,
        "quiet_end" to TYPE_STRING,
        "quiet_allow_ring" to TYPE_BOOLEAN,
        "popup_mode" to TYPE_STRING,
        "pip_corner" to TYPE_STRING,
        "popup_duration" to TYPE_INT,
        "audio" to TYPE_STRING,
        "wake_screen" to TYPE_BOOLEAN,
        "sleep_after" to TYPE_BOOLEAN,
        "asleep_popup_mode" to TYPE_STRING,
        "asleep_popup_size" to TYPE_INT,
        "asleep_pip_corner" to TYPE_STRING,
        "asleep_popup_duration" to TYPE_INT,
        "asleep_audio" to TYPE_STRING,
        "show_label" to TYPE_BOOLEAN,
        "back_closes" to TYPE_BOOLEAN,
        "extend_on_motion" to TYPE_BOOLEAN,
        "local_only" to TYPE_BOOLEAN,
        "problem_reminder" to TYPE_STRING,
        "keep_awake" to TYPE_BOOLEAN,
        Settings.KEY_FOLLOW_MOTION to TYPE_BOOLEAN,
        Settings.KEY_PRIORITY_ENABLED to TYPE_BOOLEAN,
        Settings.KEY_PRIORITY_CAMERAS to TYPE_STRING,
        Settings.KEY_DISMISS_SNOOZE_ENABLED to TYPE_BOOLEAN,
        Settings.KEY_DISMISS_SNOOZE_MINUTES to TYPE_INT,
    )

    private val FORBIDDEN_SUBSTRINGS = listOf(
        "account",
        "password",
        "token",
        "secret",
        "credential",
        "cookie",
        "session",
        "email",
    )

    data class ValidatedBackup(
        val formatVersion: Int,
        val entries: Map<String, TypedValue>,
        val ignoredUnknownKeys: Int,
    )

    sealed class TypedValue {
        data class BoolVal(val value: Boolean) : TypedValue()
        data class IntVal(val value: Int) : TypedValue()
        data class LongVal(val value: Long) : TypedValue()
        data class FloatVal(val value: Float) : TypedValue()
        data class StringVal(val value: String) : TypedValue()
        data class StringSetVal(val value: Set<String>) : TypedValue()
    }

    sealed class SaveResult {
        data class Success(val path: String, val count: Int) : SaveResult()
        data class Error(val message: String) : SaveResult()
    }

    sealed class ValidationResult {
        data class Valid(val backup: ValidatedBackup) : ValidationResult()
        data class Error(val message: String) : ValidationResult()
    }

    sealed class ApplyResult {
        data class Success(val appliedCount: Int) : ApplyResult()
        data class Error(val message: String) : ApplyResult()
    }

    fun backupFile(): File {
        val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        return File(File(docs, FOLDER_NAME), FILE_NAME)
    }

    fun hasStoragePermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun isForbiddenKey(key: String): Boolean {
        val lower = key.lowercase()
        return FORBIDDEN_SUBSTRINGS.any { lower.contains(it) }
    }

    /** Writes all non-sensitive default SharedPreferences with their exact types. */
    fun save(context: Context): SaveResult {
        val file = backupFile()
        val dir = file.parentFile ?: return SaveResult.Error("Backup folder path is invalid.")
        return try {
            if (!dir.exists() && !dir.mkdirs()) {
                return SaveResult.Error("Could not create folder: ${dir.absolutePath}")
            }
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val prefsJson = JSONObject()
            var count = 0
            for ((key, raw) in prefs.all.toSortedMap()) {
                if (isForbiddenKey(key) || raw == null) continue
                val entry = encodeEntry(raw) ?: continue
                prefsJson.put(key, entry)
                count++
            }
            val savedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            val root = JSONObject()
                .put("formatVersion", FORMAT_VERSION)
                .put("app", "Eufy TV Notifications")
                .put("savedAt", savedAt)
                .put("preferences", prefsJson)

            val temp = File(dir, "$FILE_NAME.tmp")
            temp.writeText(root.toString(2), Charsets.UTF_8)
            if (file.exists() && !file.delete()) {
                temp.delete()
                return SaveResult.Error("Could not replace existing file: ${file.absolutePath}")
            }
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            SaveResult.Success(file.absolutePath, count)
        } catch (e: Exception) {
            SaveResult.Error(e.message ?: "Unexpected error while writing backup.")
        }
    }

    /** Reads and validates the entire backup file without modifying any preference. */
    fun loadAndValidate(): ValidationResult {
        val file = backupFile()
        if (!file.exists()) {
            return ValidationResult.Error("Backup file not found at $RELATIVE_PATH.")
        }
        if (!file.isFile || !file.canRead()) {
            return ValidationResult.Error("Backup file cannot be read at ${file.absolutePath}.")
        }
        if (file.length() == 0L) {
            return ValidationResult.Error("Backup file is empty.")
        }
        if (file.length() > MAX_FILE_BYTES) {
            return ValidationResult.Error("Backup file is too large to be a valid settings backup.")
        }
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return ValidationResult.Error("Could not read backup file: ${e.message ?: "I/O error"}")
        }
        return validateJson(text)
    }

    /** Validates backup JSON text (also directly unit-testable without storage access). */
    fun validateJson(jsonText: String): ValidationResult {
        val root = try {
            JSONObject(jsonText)
        } catch (_: JSONException) {
            return ValidationResult.Error("Backup file is not valid JSON.")
        }

        if (!root.has("formatVersion")) {
            return ValidationResult.Error("Backup file is missing \"formatVersion\".")
        }
        val versionRaw = root.opt("formatVersion")
        val version = parseExactInt(versionRaw)
            ?: return ValidationResult.Error("Backup \"formatVersion\" must be a whole number.")
        if (version != FORMAT_VERSION) {
            return ValidationResult.Error(
                "Unsupported backup format version ($version). Expected version $FORMAT_VERSION."
            )
        }

        if (!root.has("preferences") || root.opt("preferences") !is JSONObject) {
            return ValidationResult.Error("Backup file is missing a valid \"preferences\" object.")
        }
        val prefsJson = root.getJSONObject("preferences")

        val validated = linkedMapOf<String, TypedValue>()
        var ignoredUnknown = 0

        val keys = prefsJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val rawEntry = prefsJson.opt(key)
            if (rawEntry !is JSONObject) {
                return ValidationResult.Error("Invalid entry for \"$key\": expected an object with type and value.")
            }
            val type = rawEntry.opt("type") as? String
                ?: return ValidationResult.Error("Invalid entry for \"$key\": missing string \"type\".")
            if (type !in VALID_TYPES) {
                return ValidationResult.Error("Invalid entry for \"$key\": unsupported type \"$type\".")
            }
            if (!rawEntry.has("value") || rawEntry.isNull("value")) {
                return ValidationResult.Error("Invalid entry for \"$key\": missing \"value\".")
            }
            val typed = decodeValue(key, type, rawEntry.get("value"))
                ?: return ValidationResult.Error("Invalid value for \"$key\" (expected $type).")

            if (isForbiddenKey(key)) {
                ignoredUnknown++
                continue
            }
            val expectedType = KNOWN_KEYS[key]
            if (expectedType == null) {
                ignoredUnknown++
                continue
            }
            if (type != expectedType) {
                return ValidationResult.Error(
                    "Type mismatch for \"$key\": got $type, expected $expectedType."
                )
            }
            validated[key] = typed
        }

        return ValidationResult.Valid(ValidatedBackup(version, validated, ignoredUnknown))
    }

    /** Applies a validated backup to the default SharedPreferences only. */
    fun apply(context: Context, backup: ValidatedBackup): ApplyResult {
        return try {
            val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
            for ((key, value) in backup.entries) {
                if (isForbiddenKey(key)) continue
                when (value) {
                    is TypedValue.BoolVal -> editor.putBoolean(key, value.value)
                    is TypedValue.IntVal -> editor.putInt(key, value.value)
                    is TypedValue.LongVal -> editor.putLong(key, value.value)
                    is TypedValue.FloatVal -> editor.putFloat(key, value.value)
                    is TypedValue.StringVal -> editor.putString(key, value.value)
                    is TypedValue.StringSetVal -> editor.putStringSet(key, value.value.toSet())
                }
            }
            val ok = editor.commit()
            if (!ok) ApplyResult.Error("Android could not save the restored preferences.")
            else ApplyResult.Success(backup.entries.size)
        } catch (e: Exception) {
            ApplyResult.Error(e.message ?: "Unexpected error while restoring settings.")
        }
    }

    private fun encodeEntry(raw: Any): JSONObject? {
        return when (raw) {
            is Boolean -> JSONObject().put("type", TYPE_BOOLEAN).put("value", raw)
            is Int -> JSONObject().put("type", TYPE_INT).put("value", raw)
            is Long -> JSONObject().put("type", TYPE_LONG).put("value", raw)
            is Float -> {
                if (!raw.isFinite()) null
                else JSONObject().put("type", TYPE_FLOAT).put("value", raw.toDouble())
            }
            is String -> JSONObject().put("type", TYPE_STRING).put("value", raw)
            is Set<*> -> {
                val arr = JSONArray()
                for (item in raw) {
                    if (item is String) arr.put(item) else return null
                }
                JSONObject().put("type", TYPE_STRING_SET).put("value", arr)
            }
            else -> null
        }
    }

    private fun decodeValue(key: String, type: String, raw: Any): TypedValue? {
        return when (type) {
            TYPE_BOOLEAN -> (raw as? Boolean)?.let { TypedValue.BoolVal(it) }
            TYPE_INT -> parseExactInt(raw)?.let { TypedValue.IntVal(it) }
            TYPE_LONG -> parseExactLong(raw)?.let { TypedValue.LongVal(it) }
            TYPE_FLOAT -> {
                if (raw is Number) {
                    val d = raw.toDouble()
                    if (d.isFinite()) {
                        val f = d.toFloat()
                        if (f.isFinite()) TypedValue.FloatVal(f) else null
                    } else null
                } else null
            }
            TYPE_STRING -> (raw as? String)?.let { TypedValue.StringVal(it) }
            TYPE_STRING_SET -> {
                if (raw is JSONArray) {
                    val set = linkedSetOf<String>()
                    for (i in 0 until raw.length()) {
                        val el = raw.opt(i)
                        if (el !is String) return null
                        set.add(el)
                    }
                    TypedValue.StringSetVal(set)
                } else null
            }
            else -> null
        }
    }

    private fun parseExactInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
        else -> null
    }

    private fun parseExactLong(raw: Any?): Long? = when (raw) {
        is Int -> raw.toLong()
        is Long -> raw
        else -> null
    }
}
