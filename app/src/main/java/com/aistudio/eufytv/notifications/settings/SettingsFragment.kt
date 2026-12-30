package com.aistudio.eufytv.notifications.settings

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings as AndroidSettings
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.aistudio.eufytv.notifications.BuildConfig
import com.aistudio.eufytv.notifications.EufyTvApp
import com.aistudio.eufytv.notifications.R
import com.aistudio.eufytv.notifications.isTv
import com.aistudio.eufytv.notifications.eufy.AccountStore
import com.aistudio.eufytv.notifications.eufy.BridgeState
import com.aistudio.eufytv.notifications.eufy.Camera
import com.aistudio.eufytv.notifications.eufy.EufyConnection
import com.aistudio.eufytv.notifications.service.DoorbellService
import com.aistudio.eufytv.notifications.service.EventRouter
import com.aistudio.eufytv.notifications.service.ProblemAlerts
import com.aistudio.eufytv.notifications.service.SleepService
import io.github.adamstottdev.updater.AppUpdater

class SettingsFragment : PreferenceFragmentCompat() {
    companion object {
        /** The settings sub-menu whose key is [key]. */
        fun forScreen(key: String) = SettingsFragment().apply {
            arguments = Bundle().apply { putString(ARG_PREFERENCE_ROOT, key) }
        }
    }

    private enum class PendingBackupAction { NONE, SAVE, RESTORE }

    private val observer = EufyConnection.Observer { refreshStatus() }
    private var pendingBackupAction = PendingBackupAction.NONE
    private val main = Handler(Looper.getMainLooper())
    private var priorityDialog: AlertDialog? = null
    private var priorityDialogSerials: List<String> = emptyList()

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val granted = results.values.isNotEmpty() && results.values.all { it }
            refreshBackup()
            val action = pendingBackupAction
            pendingBackupAction = PendingBackupAction.NONE
            if (!granted) {
                Toast.makeText(requireContext(), R.string.backup_permission_denied, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            when (action) {
                PendingBackupAction.SAVE -> performBackupSave()
                PendingBackupAction.RESTORE -> startBackupRestore()
                PendingBackupAction.NONE -> Unit
            }
        }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = requireContext()
        Settings(ctx).apply {
            seedAsleepStyle()
            seedDeviceDefaults()
            seedExperimentalDefault()
        }
        setPreferencesFromResource(R.xml.preferences, rootKey)
        if (!ctx.isTv()) applyDeviceLabels()
        for (prefix in listOf("", Settings.ASLEEP)) {
            findPreference<ListPreference>(prefix + "popup_mode")?.setOnPreferenceChangeListener { _, v ->
                showPipOptions(prefix, v == "pip")
                true
            }
            findPreference<ListPreference>(prefix + "popup_mode")?.let { showPipOptions(prefix, it.value == "pip") }
        }

        findPreference<SwitchPreferenceCompat>(Settings.KEY_SERVICE_ENABLED)?.setOnPreferenceChangeListener { _, on ->
            if (on == true) DoorbellService.start(requireContext()) else DoorbellService.stop(requireContext())
            view?.post { refreshStatus() }
            true
        }
        findPreference<Preference>("test_popup")?.setOnPreferenceClickListener {
            DoorbellService.start(requireContext(), DoorbellService.ACTION_TEST)
            true
        }
        findPreference<Preference>("test_popup_delayed")?.setOnPreferenceClickListener {
            DoorbellService.start(requireContext(), DoorbellService.ACTION_TEST, delayMs = 15_000)
            Toast.makeText(requireContext(), R.string.test_in_15, Toast.LENGTH_LONG).show()
            true
        }
        findPreference<Preference>("setup_guide")?.setOnPreferenceClickListener {
            SetupActivity.start(requireContext())
            true
        }
        findPreference<Preference>("battery")?.setOnPreferenceClickListener {
            requestBatteryExemption()
            true
        }
        findPreference<Preference>("account")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), SignInActivity::class.java))
            true
        }
        findPreference<Preference>("problem")?.setOnPreferenceClickListener {
            val p = ProblemAlerts.currentProblem(requireContext())
            if (p?.needsSignIn == true || p == null) startActivity(Intent(requireContext(), SignInActivity::class.java))
            else EufyConnection.reconnect()
            true
        }
        findPreference<SwitchPreferenceCompat>("local_only")?.setOnPreferenceChangeListener { _, _ ->
            // Reconnect with the new setting once it is saved.
            view?.post { if (EufyConnection.isRunning) EufyConnection.start(requireContext()) }
            true
        }
        setupExperimentalPreferences()
        findPreference<MultiSelectListPreference>(Settings.KEY_CAMERAS)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { refreshStatus() }
            true
        }
        findPreference<SeekBarPreference>(Settings.KEY_POPUP_SIZE)?.apply {
            // Carry over the older Small/Medium/Large choice.
            value = Settings(requireContext()).popupSizePercent
            updatesContinuously = false
        }
        findPreference<ListPreference>("camera_switching_mode")?.setOnPreferenceChangeListener { _, newValue ->
            val ctx = requireContext()
            val s = Settings(ctx)
            when (newValue as? String) {
                "off" -> {
                    s.followMotion = false
                    s.priorityOrderEnabled = false
                }
                "follow" -> {
                    s.followMotion = true
                }
                "priority" -> {
                    val cams = EufyConnection.cameras
                    if (cams.size < 2) {
                        Toast.makeText(ctx, R.string.priority_need_two_cameras, Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (s.priorityOrder.isEmpty()) {
                        val watched = s.popupCameras
                        val watchedInOrder = cams.filter { it.serial in watched }
                        val seed = if (watchedInOrder.size >= 2) watchedInOrder else cams
                        s.setPriorityOrder(seed.map { it.serial })
                    }
                    s.followMotion = false
                    s.priorityOrderEnabled = true
                }
                else -> return@setOnPreferenceChangeListener false
            }
            view?.post { refreshPriorityAndSnooze() }
            true
        }
        findPreference<Preference>("priority_order_manage")?.setOnPreferenceClickListener {
            showPriorityOrderDialog()
            true
        }
        findPreference<SeekBarPreference>(Settings.KEY_DISMISS_SNOOZE_MINUTES)?.apply {
            value = Settings(requireContext()).dismissSnoozeMinutes
            updatesContinuously = false
        }
        val clearSnoozeClick = Preference.OnPreferenceClickListener {
            if (EventRouter.isSnoozed()) {
                EventRouter.clearSnooze()
                Toast.makeText(requireContext(), R.string.snooze_cleared, Toast.LENGTH_SHORT).show()
                refreshPriorityAndSnooze()
            }
            true
        }
        findPreference<Preference>("snooze_status")?.onPreferenceClickListener = clearSnoozeClick
        findPreference<Preference>("snooze_status_home")?.onPreferenceClickListener = clearSnoozeClick
        findPreference<Preference>("sleep_permission")?.setOnPreferenceClickListener {
            if (!SleepService.isEnabled(requireContext())) {
                try {
                    startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) {
                    Toast.makeText(requireContext(), R.string.sleep_permission_adb, Toast.LENGTH_LONG).show()
                }
            }
            true
        }

        // Updates section is hidden while auto-updates are disabled for this fork.
        findPreference<Preference>("screen_updates")?.isVisible = EufyTvApp.UPDATES_ENABLED
        if (EufyTvApp.UPDATES_ENABLED) {
            findPreference<ListPreference>("updates_check_every")?.apply {
                val ctx = requireContext()
                value = if (!AppUpdater.isAutoCheckEnabled(ctx)) "0" else AppUpdater.checkIntervalHours(ctx).toString()
                setOnPreferenceChangeListener { _, v ->
                    val hours = (v as String).toLong()
                    if (hours > 0) AppUpdater.setCheckIntervalHours(ctx, hours)
                    AppUpdater.setAutoCheckEnabled(ctx, hours > 0)
                    true
                }
            }
            findPreference<ListPreference>("updates_remind")?.apply {
                val ctx = requireContext()
                value = AppUpdater.reminderIntervalHours(ctx).toString()
                setOnPreferenceChangeListener { _, v ->
                    AppUpdater.setReminderIntervalHours(ctx, (v as String).toLong())
                    true
                }
            }
            findPreference<Preference>("updates_check")?.setOnPreferenceClickListener {
                AppUpdater.checkNow(requireContext())
                true
            }
            findPreference<Preference>("updates_permission")?.setOnPreferenceClickListener {
                if (!AppUpdater.canInstall(requireContext()) && !AppUpdater.openInstallPermissionScreen(requireContext())) {
                    val res = if (requireContext().isTv()) R.string.updates_permission_adb else R.string.updates_permission_adb_device
                    Toast.makeText(requireContext(), res, Toast.LENGTH_LONG).show()
                }
                true
            }
        }

        findPreference<Preference>("backup_permission")?.setOnPreferenceClickListener {
            requestStoragePermission(PendingBackupAction.NONE)
            true
        }
        findPreference<Preference>("backup_save")?.setOnPreferenceClickListener {
            if (SettingsBackup.hasStoragePermission(requireContext())) performBackupSave()
            else requestStoragePermission(PendingBackupAction.SAVE)
            true
        }
        findPreference<Preference>("backup_restore")?.setOnPreferenceClickListener {
            if (SettingsBackup.hasStoragePermission(requireContext())) startBackupRestore()
            else requestStoragePermission(PendingBackupAction.RESTORE)
            true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val listRoot = super.onCreateView(inflater, container, savedInstanceState)
        val ctx = requireContext()
        val isTv = ctx.isTv()
        val dp = resources.displayMetrics.density
        val padH = ((if (isTv) 48 else 18) * dp).toInt()
        val padTop = ((if (isTv) 28 else 14) * dp).toInt()

        val wrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_settings_screen)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ((if (isTv) 56 else 56) * dp).toInt()
            setPadding(
                if (isTv) padH else (4 * dp).toInt(),
                padTop,
                padH,
                (12 * dp).toInt(),
            )
        }
        if (!isTv && arguments?.getString(ARG_PREFERENCE_ROOT) != null) {
            val backButton = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_arrow_back)
                contentDescription = getString(R.string.navigate_back)
                val ripple = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                setBackgroundResource(ripple.resourceId)
                val touch = (48 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(touch, touch)
                setOnClickListener { parentFragmentManager.popBackStack() }
            }
            header.addView(backButton)
        }
        val titleView = TextView(ctx).apply {
            text = preferenceScreen?.title ?: getString(R.string.app_name)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = if (isTv) 26f else 22f
            if (!isTv) setPadding((8 * dp).toInt(), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(titleView)
        wrapper.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val divider = View(ctx).apply { setBackgroundColor(0x4400D4D8) }
        val divLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * dp).toInt().coerceAtLeast(1)).apply {
            marginStart = padH
            marginEnd = padH
        }
        wrapper.addView(divider, divLp)
        wrapper.addView(listRoot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return wrapper
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val isTv = ctx.isTv()
        val dp = resources.displayMetrics.density
        val padH = ((if (isTv) 48 else 18) * dp).toInt()
        setDivider(null)
        setDividerHeight(0)
        listView?.apply {
            clipToPadding = false
            setPadding(padH, (8 * dp).toInt(), padH, ((if (isTv) 32 else 24) * dp).toInt())
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    /** Size and position only matter for picture-in-picture. */
    private fun showPipOptions(prefix: String, pip: Boolean) {
        findPreference<Preference>(prefix + Settings.KEY_POPUP_SIZE)?.isVisible = pip
        findPreference<Preference>(prefix + "pip_corner")?.isVisible = pip
    }

    /** Uses "device" and touch wording instead of "TV" / "remote" on tablets and phones. */
    private fun applyDeviceLabels() {
        findPreference<Preference>("screen_appearance")?.summary = getString(R.string.screen_appearance_summary_device)
        findPreference<Preference>("cat_awake")?.title = getString(R.string.cat_awake_device)
        findPreference<Preference>("cat_asleep")?.title = getString(R.string.cat_asleep_device)
        findPreference<Preference>("back_closes")?.apply {
            title = getString(R.string.back_closes_title_device)
            summary = getString(R.string.back_closes_summary_device)
        }
        findPreference<Preference>(Settings.KEY_POPUP_SIZE)?.summary = getString(R.string.popup_size_summary_device)
        findPreference<Preference>(Settings.ASLEEP + Settings.KEY_POPUP_SIZE)?.summary = getString(R.string.popup_size_summary_device)
        findPreference<Preference>(Settings.KEY_DISMISS_SNOOZE_MINUTES)?.summary = getString(R.string.snooze_minutes_summary_device)
        findPreference<Preference>("wake_screen")?.apply {
            title = getString(R.string.wake_screen_title_device)
            summary = getString(R.string.wake_screen_summary_device)
        }
        findPreference<Preference>("sleep_after")?.apply {
            title = getString(R.string.sleep_after_title_device)
            summary = getString(R.string.sleep_after_summary_device)
        }
        findPreference<Preference>("sleep_permission")?.title = getString(R.string.sleep_permission_title_device)
        findPreference<Preference>("test_popup_delayed")?.summary = getString(R.string.test_popup_delayed_summary_device)
        findPreference<Preference>("keep_awake")?.title = getString(R.string.keep_awake_title_device)
    }

    override fun onResume() {
        super.onResume()
        EufyConnection.addObserver(observer)
        refreshStatus()
    }

    override fun onPause() {
        priorityDialog?.dismiss()
        priorityDialog = null
        EufyConnection.removeObserver(observer)
        super.onPause()
    }

    private fun refreshStatus() {
        val ctx = requireContext()
        val pkg = ctx.packageName

        findPreference<Preference>("status_service")?.summary = getString(
            if (DoorbellService.status == "running") R.string.status_running else R.string.status_stopped
        )

        findPreference<Preference>("status_overlay")?.summary =
            if (AndroidSettings.canDrawOverlays(ctx)) getString(R.string.overlay_granted)
            else getString(R.string.overlay_missing, pkg)

        val pm = ctx.getSystemService(PowerManager::class.java)
        findPreference<Preference>("battery")?.summary =
            if (pm.isIgnoringBatteryOptimizations(pkg)) getString(R.string.battery_ok)
            else getString(if (ctx.isTv()) R.string.battery_missing else R.string.battery_missing_device, pkg)

        findPreference<Preference>("sleep_permission")?.apply {
            val active = SleepService.isEnabled(ctx)
            summary = getString(if (active) R.string.sleep_permission_ok else R.string.sleep_permission_missing)
            isVisible = !active || findPreference<SwitchPreferenceCompat>("sleep_after")?.isChecked == true
        }

        refreshAccount()
        refreshPriorityAndSnooze()
        refreshUpdates()
        refreshBackup()
        refreshExperimental()
    }

    private fun refreshUpdates() {
        val ctx = context ?: return
        val versionText = if (EufyConnection.isExperimentalMegaActive) {
            getString(R.string.version_mega_suffix, BuildConfig.VERSION_NAME, Settings.MEGA_SDK_VERSION)
        } else {
            BuildConfig.VERSION_NAME
        }
        if (!EufyTvApp.UPDATES_ENABLED) {
            findPreference<Preference>("version")?.summary = versionText
            return
        }
        val available = AppUpdater.availableUpdate(ctx)
        findPreference<Preference>("version")?.summary =
            if (available != null) getString(R.string.version_update_available, versionText, available.version)
            else versionText
        val last = AppUpdater.lastCheckTime(ctx)
        val error = AppUpdater.lastError(ctx)
        findPreference<Preference>("updates_check")?.summary = when {
            available != null -> getString(R.string.updates_available, available.version)
            error != null -> getString(R.string.updates_failed, error)
            last > 0 -> getString(
                R.string.updates_last_checked,
                DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
            )
            else -> getString(R.string.updates_never_checked)
        }
        findPreference<Preference>("updates_permission")?.summary =
            if (AppUpdater.canInstall(ctx)) getString(R.string.updates_permission_ok)
            else getString(R.string.updates_permission_missing, AppUpdater.adbGrantCommand(ctx))
    }

    private fun refreshBackup() {
        val ctx = context ?: return
        val allowed = SettingsBackup.hasStoragePermission(ctx)
        findPreference<Preference>("backup_permission")?.summary = when {
            allowed -> getString(R.string.backup_permission_ok)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                getString(R.string.backup_permission_missing_manage, SettingsBackup.ADB_GRANT_COMMAND)
            else -> getString(R.string.backup_permission_missing_legacy)
        }
        findPreference<Preference>("backup_location")?.summary = if (allowed && SettingsBackup.backupFile().exists()) {
            getString(R.string.backup_location_exists, SettingsBackup.RELATIVE_PATH)
        } else {
            getString(R.string.backup_location_missing, SettingsBackup.RELATIVE_PATH)
        }
    }

    private fun refreshAccount() {
        val ctx = context ?: return
        val email = AccountStore(ctx).email
        val state = EufyConnection.state
        findPreference<Preference>("account")?.summary = when {
            email == null || state == BridgeState.SignedOut -> getString(R.string.account_signed_out)
            state is BridgeState.Connected -> getString(R.string.account_connected, email)
            state is BridgeState.Connecting -> getString(R.string.account_connecting, email)
            state is BridgeState.Disconnected -> getString(R.string.account_offline, email)
            else -> getString(R.string.account_action, email)
        }

        val problem = ProblemAlerts.currentProblem(ctx)
        findPreference<PreferenceCategory>("problem_category")?.isVisible = problem != null
        findPreference<Preference>("problem")?.apply {
            title = problem?.message
            summary = getString(R.string.problem_fix_it)
        }

        val cams = EufyConnection.cameras
        val selected = Settings(ctx).popupCameras
        val chosenCams = cams.filter { it.serial in selected }
        findPreference<MultiSelectListPreference>(Settings.KEY_CAMERAS)?.apply {
            isEnabled = cams.isNotEmpty()
            entries = cams.map { if (it.model.isNotBlank()) "${it.name} (${it.model})" else it.name }.toTypedArray()
            entryValues = cams.map { it.serial }.toTypedArray()
            if (cams.isNotEmpty() && values != selected) values = selected
            summary = when {
                cams.isEmpty() -> getString(R.string.cameras_none)
                selected.isEmpty() -> getString(R.string.cameras_none_selected)
                else -> chosenCams.map { it.name }.ifEmpty { selected.toList() }.joinToString(", ")
            }
        }
        val firstChosen = chosenCams.firstOrNull()
        findPreference<Preference>("test_popup")?.summary = when {
            firstChosen != null && email != null -> getString(R.string.test_live, firstChosen.name)
            email != null && cams.isNotEmpty() && selected.isEmpty() -> getString(R.string.test_no_camera_selected)
            else -> getString(R.string.test_signed_out)
        }
        refreshPriorityAndSnooze()
    }

    private fun refreshPriorityAndSnooze() {
        val ctx = context ?: return
        val s = Settings(ctx)
        val cams = EufyConnection.cameras
        val bySerial = cams.associateBy { it.serial }
        val savedOrder = s.priorityOrder
        val included = savedOrder.mapNotNull { bySerial[it] }

        val mode = when {
            s.followMotion -> "follow"
            s.priorityOrderEnabled -> "priority"
            else -> "off"
        }
        findPreference<ListPreference>("camera_switching_mode")?.apply {
            value = mode
            summary = when (mode) {
                "follow" -> getString(R.string.camera_switching_summary_follow)
                "priority" -> getString(R.string.camera_switching_summary_priority)
                else -> getString(R.string.camera_switching_summary_off)
            }
        }
        val includedSerials = included.map { it.serial }.toSet()
        val extraCount = cams.count { it.serial !in includedSerials }
        findPreference<Preference>("priority_order_manage")?.apply {
            isEnabled = mode == "priority" && cams.size >= 2
            summary = when {
                mode == "follow" -> getString(R.string.priority_replaced_by_follow)
                mode == "off" -> getString(R.string.priority_manage_inactive)
                cams.isEmpty() -> getString(R.string.priority_manage_no_cameras)
                cams.size < 2 -> getString(R.string.priority_manage_need_two)
                included.size < 2 -> getString(R.string.priority_manage_empty)
                extraCount > 0 -> {
                    val orderText = included.joinToString(" → ") { it.name }
                    resources.getQuantityString(R.plurals.priority_manage_with_more, extraCount, orderText, extraCount)
                }
                else -> included.joinToString(" → ") { it.name }
            }
        }
        val activeDialog = priorityDialog
        if (activeDialog?.isShowing == true && cams.map { it.serial } != priorityDialogSerials) {
            activeDialog.dismiss()
            showPriorityOrderDialog()
        }

        findPreference<Preference>("screen_when")?.summary = buildList {
            when (mode) {
                "follow" -> add(getString(R.string.settings_summary_switching_follow))
                "priority" -> add(getString(R.string.settings_summary_switching_priority))
            }
            if (s.quietHoursEnabled) {
                add(getString(R.string.settings_summary_quiet, s.quietStartHour, s.quietEndHour))
            }
        }.ifEmpty { listOf(getString(R.string.screen_when_summary)) }.joinToString(" · ")

        val remaining = EventRouter.snoozeRemainingMinutes()
        val snoozeSummary = if (remaining > 0) {
            resources.getQuantityString(R.plurals.snooze_status_active, remaining, remaining)
        } else {
            getString(R.string.snooze_status_inactive)
        }
        findPreference<Preference>("snooze_status")?.apply {
            summary = snoozeSummary
            isEnabled = remaining > 0
        }
        findPreference<Preference>("snooze_status_home")?.apply {
            isVisible = remaining > 0
            summary = snoozeSummary
        }
    }

    private fun cameraLabel(cam: Camera): String =
        if (cam.model.isNotBlank()) "${cam.name} (${cam.model})" else cam.name

    private fun showPriorityOrderDialog() {
        val ctx = context ?: return
        val cams = EufyConnection.cameras
        if (cams.size < 2) {
            Toast.makeText(ctx, R.string.priority_need_two_cameras, Toast.LENGTH_LONG).show()
            return
        }
        val s = Settings(ctx)
        val bySerial = cams.associateBy { it.serial }
        val watched = s.popupCameras
        val included = s.priorityOrder.mapNotNull { bySerial[it] }.toMutableList()
        val includedSerials = included.map { it.serial }.toSet()
        val excluded = cams.filter { it.serial !in includedSerials }.toMutableList()

        val rows = included.mapIndexed { index, cam ->
            val label = cameraLabel(cam)
            if (cam.serial in watched) {
                getString(R.string.priority_item_included, index + 1, label)
            } else {
                getString(R.string.priority_item_included_unwatched, index + 1, label)
            }
        } + excluded.map { cam ->
            val label = cameraLabel(cam)
            if (cam.serial in watched) {
                getString(R.string.priority_item_excluded, label)
            } else {
                getString(R.string.priority_item_excluded_unwatched, label)
            }
        }

        priorityDialogSerials = cams.map { it.serial }
        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.priority_dialog_title)
            .setItems(rows.toTypedArray()) { _, which ->
                showPriorityCameraActions(which, included, excluded)
            }
            .setPositiveButton(R.string.backup_ok_button, null)
        if (EufyConnection.isRunning) {
            builder.setNeutralButton(R.string.refresh_cameras_button) { _, _ ->
                EufyConnection.refreshDevices()
                Toast.makeText(ctx, R.string.experimental_refresh_requested, Toast.LENGTH_SHORT).show()
                showPriorityOrderDialog()
            }
        }
        val dialog = builder.create()
        dialog.setOnDismissListener {
            if (priorityDialog === dialog) priorityDialog = null
        }
        priorityDialog = dialog
        dialog.show()
    }

    private fun showPriorityCameraActions(
        rowIndex: Int,
        included: MutableList<Camera>,
        excluded: MutableList<Camera>,
    ) {
        val ctx = context ?: return
        val s = Settings(ctx)
        val isIncluded = rowIndex < included.size
        val cam = if (isIncluded) included[rowIndex] else excluded[rowIndex - included.size]
        val watched = s.popupCameras

        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (isIncluded) {
            if (rowIndex > 0) {
                labels += getString(R.string.priority_action_move_up)
                actions += {
                    val prev = included[rowIndex - 1]
                    included[rowIndex - 1] = cam
                    included[rowIndex] = prev
                    s.setPriorityOrder(included.map { it.serial })
                    refreshPriorityAndSnooze()
                    showPriorityOrderDialog()
                }
            }
            if (rowIndex < included.lastIndex) {
                labels += getString(R.string.priority_action_move_down)
                actions += {
                    val next = included[rowIndex + 1]
                    included[rowIndex + 1] = cam
                    included[rowIndex] = next
                    s.setPriorityOrder(included.map { it.serial })
                    refreshPriorityAndSnooze()
                    showPriorityOrderDialog()
                }
            }
            if (cam.serial !in watched) {
                labels += getString(R.string.priority_action_watch)
                actions += {
                    s.setPopupCameras(watched + cam.serial)
                    refreshAccount()
                    showPriorityOrderDialog()
                }
            }
            labels += getString(R.string.priority_action_remove)
            actions += {
                if (s.priorityOrderEnabled && included.size <= 2) {
                    Toast.makeText(ctx, R.string.priority_min_two, Toast.LENGTH_LONG).show()
                } else {
                    included.removeAt(rowIndex)
                    s.setPriorityOrder(included.map { it.serial })
                    refreshPriorityAndSnooze()
                }
                showPriorityOrderDialog()
            }
        } else {
            val isWatched = cam.serial in watched
            labels += getString(
                if (isWatched) R.string.priority_action_include else R.string.priority_action_include_and_watch
            )
            actions += {
                included.add(cam)
                s.setPriorityOrder(included.map { it.serial })
                if (!isWatched) {
                    s.setPopupCameras(watched + cam.serial)
                    Toast.makeText(ctx, getString(R.string.priority_included_and_watched, cam.name), Toast.LENGTH_SHORT).show()
                }
                refreshAccount()
                showPriorityOrderDialog()
            }
            if (!isWatched) {
                labels += getString(R.string.priority_action_watch_only)
                actions += {
                    s.setPopupCameras(watched + cam.serial)
                    Toast.makeText(ctx, getString(R.string.priority_watch_enabled, cam.name), Toast.LENGTH_SHORT).show()
                    refreshAccount()
                    showPriorityOrderDialog()
                }
            }
        }

        AlertDialog.Builder(ctx)
            .setTitle(cameraLabel(cam))
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton(R.string.backup_restore_cancel_button) { _, _ -> showPriorityOrderDialog() }
            .show()
    }

    private fun requestStoragePermission(nextAction: PendingBackupAction) {
        val ctx = requireContext()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appIntent = Intent(
                AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${ctx.packageName}"),
            )
            val fallbackIntent = Intent(AndroidSettings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            val opened = runCatching { startActivity(appIntent); true }.getOrDefault(false) ||
                runCatching { startActivity(fallbackIntent); true }.getOrDefault(false)
            if (!opened) {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_permission_adb_title)
                    .setMessage(
                        getString(
                            if (ctx.isTv()) R.string.backup_permission_adb_body else R.string.backup_permission_adb_body_device,
                            SettingsBackup.ADB_GRANT_COMMAND,
                        )
                    )
                    .setPositiveButton(R.string.backup_ok_button, null)
                    .show()
            }
        } else {
            pendingBackupAction = nextAction
            storagePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                )
            )
        }
    }

    private fun performBackupSave() {
        val ctx = requireContext()
        when (val result = SettingsBackup.save(ctx)) {
            is SettingsBackup.SaveResult.Success -> {
                refreshBackup()
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_save_ok_title)
                    .setMessage(getString(R.string.backup_save_ok_body, result.count, result.path))
                    .setPositiveButton(R.string.backup_ok_button, null)
                    .show()
            }
            is SettingsBackup.SaveResult.Error -> {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_save_failed_title)
                    .setMessage(result.message)
                    .setPositiveButton(R.string.backup_ok_button, null)
                    .show()
            }
        }
    }

    private fun startBackupRestore() {
        val ctx = requireContext()
        when (val result = SettingsBackup.loadAndValidate()) {
            is SettingsBackup.ValidationResult.Error -> {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_restore_failed_title)
                    .setMessage(getString(R.string.backup_restore_failed_no_change, result.message))
                    .setPositiveButton(R.string.backup_ok_button, null)
                    .show()
            }
            is SettingsBackup.ValidationResult.Valid -> {
                val backup = result.backup
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_restore_confirm_title)
                    .setMessage(
                        getString(
                            R.string.backup_restore_confirm_body,
                            backup.entries.size,
                            backup.ignoredUnknownKeys,
                        )
                    )
                    .setPositiveButton(R.string.backup_restore_confirm_button) { _, _ ->
                        applyValidatedBackup(backup)
                    }
                    .setNegativeButton(R.string.backup_restore_cancel_button, null)
                    .show()
            }
        }
    }

    private fun applyValidatedBackup(backup: SettingsBackup.ValidatedBackup) {
        val ctx = requireContext()
        when (val result = SettingsBackup.apply(ctx, backup)) {
            is SettingsBackup.ApplyResult.Error -> {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_restore_failed_title)
                    .setMessage(getString(R.string.backup_restore_failed_no_change, result.message))
                    .setPositiveButton(R.string.backup_ok_button, null)
                    .show()
            }
            is SettingsBackup.ApplyResult.Success -> {
                val app = ctx.applicationContext
                val enabled = Settings(app).serviceEnabled
                DoorbellService.stop(app)
                if (enabled) {
                    main.postDelayed({ DoorbellService.start(app) }, 250L)
                }
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_restore_ok_title)
                    .setMessage(getString(R.string.backup_restore_ok_body, result.appliedCount))
                    .setPositiveButton(R.string.backup_ok_button) { _, _ ->
                        activity?.recreate()
                    }
                    .setOnCancelListener {
                        activity?.recreate()
                    }
                    .show()
            }
        }
    }

    private fun setupExperimentalPreferences() {
        val toggle = findPreference<SwitchPreferenceCompat>(Settings.KEY_EXPERIMENTAL_ADD_DEVICES)
        val refresh = findPreference<Preference>("experimental_refresh_devices")
        val supported = Process.is64Bit()

        toggle?.apply {
            isEnabled = supported
            isChecked = supported && Settings(requireContext()).experimentalAddDevices
            summary = if (supported) {
                getString(R.string.experimental_add_devices_summary, Settings.MEGA_SDK_VERSION)
            } else {
                getString(R.string.experimental_add_devices_unsupported)
            }
            setOnPreferenceChangeListener { _, newValue ->
                val ctx = requireContext()
                val enable = newValue == true
                if (!supported) return@setOnPreferenceChangeListener false
                if (enable) {
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.experimental_confirm_title)
                        .setMessage(getString(R.string.experimental_confirm_body, Settings.MEGA_SDK_VERSION))
                        .setPositiveButton(R.string.experimental_confirm_enable) { _, _ ->
                            Settings(ctx).enterExperimentalMode()
                            isChecked = true
                            Toast.makeText(ctx, R.string.experimental_enabled_toast, Toast.LENGTH_SHORT).show()
                            if (AccountStore(ctx).email != null) EufyConnection.start(ctx)
                            refreshStatus()
                        }
                        .setNegativeButton(R.string.backup_restore_cancel_button, null)
                        .show()
                } else {
                    Settings(ctx).exitExperimentalMode()
                    isChecked = false
                    Toast.makeText(ctx, R.string.experimental_disabled_toast, Toast.LENGTH_SHORT).show()
                    if (AccountStore(ctx).email != null) EufyConnection.start(ctx)
                    refreshStatus()
                }
                false
            }
        }

        refresh?.setOnPreferenceClickListener {
            refreshDevicesAndCheckSdk()
            true
        }
        refreshExperimental()
    }

    private fun refreshExperimental() {
        val ctx = context ?: return
        val supported = Process.is64Bit()
        findPreference<SwitchPreferenceCompat>(Settings.KEY_EXPERIMENTAL_ADD_DEVICES)?.apply {
            isEnabled = supported
            isChecked = supported && Settings(ctx).experimentalAddDevices
        }
        val refreshPref = findPreference<Preference>("experimental_refresh_devices") ?: return
        if (checkingMegaSdk) {
            refreshPref.summary = getString(R.string.experimental_refresh_checking)
            return
        }
        val s = Settings(ctx)
        val installed = Settings.MEGA_SDK_VERSION
        val latest = s.expSdkLatestVersion
        val err = s.expSdkLastError
        val last = s.expSdkLastCheck
        refreshPref.summary = when {
            err != null -> getString(R.string.experimental_refresh_error, installed, err)
            latest != null && isNewerVersion(latest, installed) ->
                getString(R.string.experimental_refresh_update_available, latest, installed)
            latest != null && last > 0L -> getString(
                R.string.experimental_refresh_up_to_date,
                installed,
                DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
            )
            else -> getString(R.string.experimental_refresh_never, installed)
        }
    }

    @Volatile private var checkingMegaSdk = false

    private fun refreshDevicesAndCheckSdk() {
        val ctx = requireContext().applicationContext
        if (EufyConnection.isRunning) {
            EufyConnection.refreshDevices()
            Toast.makeText(requireContext(), R.string.experimental_refresh_requested, Toast.LENGTH_SHORT).show()
        }
        if (checkingMegaSdk) return
        checkingMegaSdk = true
        refreshExperimental()

        // Informational version check only — never downloads or executes remote code.
        Thread({
            var version: String? = null
            var error: String? = null
            try {
                val conn = (URL("https://registry.npmjs.org/@mega-yfue/eufy-sdk/latest").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json")
                }
                try {
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        version = JSONObject(body).optString("version").takeIf { it.isNotBlank() }
                        if (version == null) error = "No version field"
                    } else {
                        error = "HTTP $code"
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            val s = Settings(ctx)
            s.expSdkLastCheck = System.currentTimeMillis()
            if (version != null) {
                s.expSdkLatestVersion = version
                s.expSdkLastError = null
            } else {
                s.expSdkLastError = error
            }
            checkingMegaSdk = false
            main.post { if (isAdded) refreshExperimental() }
        }, "MegaSdkCheck").start()
    }

    private fun isNewerVersion(candidate: String, current: String): Boolean {
        val cParts = candidate.split("-", "+").first().split(".").map { it.toIntOrNull() ?: 0 }
        val curParts = current.split("-", "+").first().split(".").map { it.toIntOrNull() ?: 0 }
        val max = maxOf(cParts.size, curParts.size)
        for (i in 0 until max) {
            val a = cParts.getOrElse(i) { 0 }
            val b = curParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val ctx = requireContext()
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
            )
        } catch (_: Exception) {
            // Android TV often has no screen for this; the summary shows the adb command instead.
        }
    }
}
