package com.aistudio.eufytv.notifications.settings

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import com.aistudio.eufytv.notifications.BuildConfig
import com.aistudio.eufytv.notifications.EufyTvApp
import com.aistudio.eufytv.notifications.R
import com.aistudio.eufytv.notifications.eufy.AccountStore
import com.aistudio.eufytv.notifications.eufy.BridgeState
import com.aistudio.eufytv.notifications.eufy.EufyConnection
import com.aistudio.eufytv.notifications.isTv
import com.aistudio.eufytv.notifications.service.DoorbellService
import com.aistudio.eufytv.notifications.service.EventRouter
import com.aistudio.eufytv.notifications.service.ProblemAlerts
import io.github.adamstottdev.updater.AppUpdater

/**
 * Main settings screen styled as rounded dark cards with bright cyan focus states.
 * Uses a two-column layout on TV and wide landscape screens (with no duplicated rows),
 * and a single scrollable column on phones and portrait tablets.
 */
class SettingsHomeFragment : Fragment() {
    private val observer = EufyConnection.Observer { refresh() }

    private var problemSection: View? = null
    private var problemTitle: TextView? = null
    private var serviceSwitch: SwitchCompat? = null
    private var accountSummary: TextView? = null
    private var camerasCard: View? = null
    private var camerasSummary: TextView? = null
    private var snoozeCard: View? = null
    private var snoozePill: TextView? = null
    private var alertsSummary: TextView? = null
    private var appearanceSummary: TextView? = null
    private var versionSummary: TextView? = null
    private var updatesCard: View? = null
    private var firstFocusable: View? = null
    private var camerasDialog: AlertDialog? = null
    private var camerasDialogSerials: List<String> = emptyList()
    private var camerasDialogSelection: MutableSet<String> = mutableSetOf()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        Settings(ctx).apply {
            seedAsleepStyle()
            seedDeviceDefaults()
            seedExperimentalDefault()
        }
        val isTv = ctx.isTv()
        val cfg = resources.configuration
        val wide = isTv || (cfg.screenWidthDp >= 720 && cfg.screenWidthDp > cfg.screenHeightDp)
        val dp = resources.displayMetrics.density
        val padH = ((if (isTv) 48 else if (wide) 32 else 18) * dp).toInt()
        val padTop = ((if (isTv) 28 else 18) * dp).toInt()
        val padBottom = ((if (isTv) 32 else 24) * dp).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_settings_screen)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Top app title + subtle cyan divider
        val header = TextView(ctx).apply {
            text = getString(R.string.app_name)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = if (isTv) 26f else 22f
            setPadding(padH, padTop, padH, (14 * dp).toInt())
        }
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val divider = View(ctx).apply { setBackgroundColor(0x4400D4D8) }
        val divLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * dp).toInt().coerceAtLeast(1)).apply {
            marginStart = padH
            marginEnd = padH
        }
        root.addView(divider, divLp)

        val scroll = ScrollView(ctx).apply {
            isFillViewport = false
            clipToPadding = false
            setPadding(padH, (14 * dp).toInt(), padH, padBottom)
        }

        val leftCol = buildLeftColumn(inflater)
        val rightCol = buildRightColumn(inflater)

        if (wide) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val leftLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (16 * dp).toInt()
            }
            val rightLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (16 * dp).toInt()
            }
            row.addView(leftCol, leftLp)
            row.addView(rightCol, rightLp)
            scroll.addView(row)
        } else {
            val single = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            single.addView(leftCol, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            single.addView(rightCol, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            scroll.addView(single)
        }

        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refresh()
        if (requireContext().isTv()) {
            firstFocusable?.post {
                if (isAdded && view.findFocus() == null) firstFocusable?.requestFocus()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        EufyConnection.addObserver(observer)
        refresh()
    }

    override fun onPause() {
        camerasDialog?.dismiss()
        camerasDialog = null
        EufyConnection.removeObserver(observer)
        super.onPause()
    }

    private fun buildLeftColumn(inflater: LayoutInflater): LinearLayout {
        val ctx = requireContext()
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // Conditional Problem alert section
        val probSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        probSection.addView(makeCategory(inflater, probSection, getString(R.string.problem_category_title)))
        val probCard = inflater.inflate(R.layout.pref_item_problem_eufy, probSection, false)
        problemTitle = probCard.findViewById(android.R.id.title)
        probCard.findViewById<TextView>(android.R.id.summary)?.text = getString(R.string.problem_fix_it)
        probCard.setOnClickListener {
            val p = ProblemAlerts.currentProblem(ctx)
            if (p?.needsSignIn == true || p == null) startActivity(Intent(ctx, SignInActivity::class.java))
            else EufyConnection.reconnect()
        }
        probSection.addView(probCard)
        problemSection = probSection
        col.addView(probSection)

        // Home & account section
        col.addView(makeCategory(inflater, col, getString(R.string.settings_category_home)))

        val watchCard = makeSwitchCard(
            inflater = inflater,
            parent = col,
            title = getString(R.string.watch_service_title),
            checked = Settings(ctx).serviceEnabled,
        ) { on ->
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            prefs.edit().putBoolean(Settings.KEY_SERVICE_ENABLED, on).apply()
            if (on) DoorbellService.start(ctx) else DoorbellService.stop(ctx)
            refresh()
        }
        serviceSwitch = watchCard.findViewById(R.id.switchWidget)
        firstFocusable = watchCard
        col.addView(watchCard)

        val accountCard = makeActionCard(
            inflater = inflater,
            parent = col,
            title = getString(R.string.eufy_account_title),
            summary = "",
        ) {
            startActivity(Intent(ctx, SignInActivity::class.java))
        }
        accountSummary = accountCard.findViewById(android.R.id.summary)
        col.addView(accountCard)

        val camCard = makeActionCard(
            inflater = inflater,
            parent = col,
            title = getString(R.string.popup_cameras_title),
            summary = "",
        ) {
            showCamerasDialog()
        }
        camerasCard = camCard
        camerasSummary = camCard.findViewById(android.R.id.summary)
        col.addView(camCard)

        val snooze = inflater.inflate(R.layout.pref_item_snooze_pill, col, false).apply {
            visibility = View.GONE
            findViewById<TextView>(android.R.id.title)?.text = getString(R.string.snooze_status_title)
            setOnClickListener {
                if (EventRouter.isSnoozed()) {
                    EventRouter.clearSnooze()
                    Toast.makeText(ctx, R.string.snooze_cleared, Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }
        }
        snoozeCard = snooze
        snoozePill = snooze.findViewById(android.R.id.summary)
        col.addView(snooze)

        return col
    }

    private fun buildRightColumn(inflater: LayoutInflater): LinearLayout {
        val ctx = requireContext()
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // Settings section
        col.addView(makeCategory(inflater, col, getString(R.string.settings_category_main)))

        val alertsCard = makeNavCard(
            inflater = inflater,
            parent = col,
            title = getString(R.string.settings_screen_alerts),
            summary = getString(R.string.screen_when_summary),
        ) { openSubScreen("screen_when") }
        alertsSummary = alertsCard.findViewById(android.R.id.summary)
        col.addView(alertsCard)

        val appSummaryText = getString(
            if (ctx.isTv()) R.string.screen_appearance_summary else R.string.screen_appearance_summary_device
        )
        val appearanceCard = makeNavCard(
            inflater = inflater,
            parent = col,
            title = getString(R.string.settings_screen_appearance),
            summary = appSummaryText,
        ) { openSubScreen("screen_appearance") }
        appearanceSummary = appearanceCard.findViewById(android.R.id.summary)
        col.addView(appearanceCard)

        // Tools & system section
        col.addView(makeCategory(inflater, col, getString(R.string.settings_category_system)))

        col.addView(
            makeNavCard(
                inflater = inflater,
                parent = col,
                title = getString(R.string.settings_screen_test),
                summary = getString(R.string.settings_screen_test_summary),
            ) { openSubScreen("screen_test") }
        )

        col.addView(
            makeNavCard(
                inflater = inflater,
                parent = col,
                title = getString(R.string.settings_screen_advanced),
                summary = getString(R.string.settings_screen_advanced_summary),
            ) { openSubScreen("screen_advanced") }
        )

        col.addView(
            makeNavCard(
                inflater = inflater,
                parent = col,
                title = getString(R.string.backup_title),
                summary = getString(R.string.backup_summary),
            ) { openSubScreen("screen_backup") }
        )

        val updCard = makeNavCard(
            inflater = inflater,
            parent = col,
            title = getString(R.string.updates_title),
            summary = getString(R.string.updates_summary),
        ) { openSubScreen("screen_updates") }.apply {
            visibility = if (EufyTvApp.UPDATES_ENABLED) View.VISIBLE else View.GONE
        }
        updatesCard = updCard
        col.addView(updCard)

        val verCard = inflater.inflate(R.layout.pref_item_eufy, col, false).apply {
            findViewById<TextView>(android.R.id.title)?.text = getString(R.string.version_title)
            findViewById<View>(android.R.id.widget_frame)?.visibility = View.GONE
            isClickable = false
        }
        versionSummary = verCard.findViewById(android.R.id.summary)
        col.addView(verCard)

        return col
    }

    private fun openSubScreen(key: String) {
        parentFragmentManager.beginTransaction()
            .replace(android.R.id.content, SettingsFragment.forScreen(key))
            .addToBackStack(key)
            .commit()
    }

    private fun refresh() {
        val ctx = context ?: return
        val s = Settings(ctx)
        val email = AccountStore(ctx).email
        val state = EufyConnection.state

        val problem = ProblemAlerts.currentProblem(ctx)
        problemSection?.visibility = if (problem != null) View.VISIBLE else View.GONE
        problemTitle?.text = problem?.message

        serviceSwitch?.isChecked = s.serviceEnabled

        accountSummary?.text = when {
            email == null || state == BridgeState.SignedOut -> getString(R.string.account_signed_out)
            state is BridgeState.Connected -> getString(R.string.account_connected, email)
            state is BridgeState.Connecting -> getString(R.string.account_connecting, email)
            state is BridgeState.Disconnected -> getString(R.string.account_offline, email)
            else -> getString(R.string.account_action, email)
        }

        val cams = EufyConnection.cameras
        val selected = s.popupCameras
        val chosenCams = cams.filter { it.serial in selected }
        camerasCard?.isEnabled = cams.isNotEmpty()
        val activeCamDialog = camerasDialog
        if (activeCamDialog?.isShowing == true && cams.map { it.serial } != camerasDialogSerials) {
            val draft = camerasDialogSelection.toSet()
            activeCamDialog.dismiss()
            showCamerasDialog(draft)
        }
        camerasSummary?.text = when {
            cams.isEmpty() -> getString(R.string.cameras_none)
            selected.isEmpty() -> getString(R.string.cameras_none_selected)
            else -> chosenCams.map { it.name }.ifEmpty { selected.toList() }.joinToString(", ")
        }

        val remaining = EventRouter.snoozeRemainingMinutes()
        snoozeCard?.visibility = if (remaining > 0) View.VISIBLE else View.GONE
        if (remaining > 0) {
            snoozePill?.text = resources.getQuantityString(R.plurals.snooze_status_active, remaining, remaining)
        }

        val mode = when {
            s.followMotion -> "follow"
            s.priorityOrderEnabled -> "priority"
            else -> "off"
        }
        alertsSummary?.text = buildList {
            when (mode) {
                "follow" -> add(getString(R.string.settings_summary_switching_follow))
                "priority" -> add(getString(R.string.settings_summary_switching_priority))
            }
            if (s.quietHoursEnabled) {
                add(getString(R.string.settings_summary_quiet, s.quietStartHour, s.quietEndHour))
            }
        }.ifEmpty { listOf(getString(R.string.screen_when_summary)) }.joinToString(" · ")

        appearanceSummary?.text = getString(
            if (ctx.isTv()) R.string.screen_appearance_summary else R.string.screen_appearance_summary_device
        )

        updatesCard?.visibility = if (EufyTvApp.UPDATES_ENABLED) View.VISIBLE else View.GONE
        val versionText = if (EufyConnection.isExperimentalMegaActive) {
            getString(R.string.version_mega_suffix, BuildConfig.VERSION_NAME, Settings.MEGA_SDK_VERSION)
        } else {
            BuildConfig.VERSION_NAME
        }
        versionSummary?.text = if (EufyTvApp.UPDATES_ENABLED) {
            val available = AppUpdater.availableUpdate(ctx)
            if (available != null) getString(R.string.version_update_available, versionText, available.version)
            else versionText
        } else {
            versionText
        }
    }

    private fun showCamerasDialog(initialSelection: Set<String>? = null) {
        val ctx = context ?: return
        val cams = EufyConnection.cameras
        if (cams.isEmpty()) return
        val s = Settings(ctx)
        val selected = (initialSelection ?: s.popupCameras).toMutableSet()
        camerasDialogSelection = selected
        camerasDialogSerials = cams.map { it.serial }
        val labels = cams.map { if (it.model.isNotBlank()) "${it.name} (${it.model})" else it.name }.toTypedArray()
        val checked = BooleanArray(cams.size) { cams[it].serial in selected }
        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.popup_cameras_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val serial = cams[which].serial
                if (isChecked) selected.add(serial) else selected.remove(serial)
            }
            .setPositiveButton(R.string.backup_ok_button) { _, _ ->
                s.setPopupCameras(selected)
                refresh()
            }
            .setNegativeButton(R.string.backup_restore_cancel_button, null)
        if (EufyConnection.isRunning) {
            builder.setNeutralButton(R.string.refresh_cameras_button) { _, _ ->
                val draft = selected.toSet()
                EufyConnection.refreshDevices()
                Toast.makeText(ctx, R.string.experimental_refresh_requested, Toast.LENGTH_SHORT).show()
                showCamerasDialog(draft)
            }
        }
        val dialog = builder.create()
        dialog.setOnDismissListener {
            if (camerasDialog === dialog) camerasDialog = null
        }
        camerasDialog = dialog
        dialog.show()
    }

    private fun makeCategory(inflater: LayoutInflater, parent: ViewGroup, title: String): View =
        inflater.inflate(R.layout.pref_category_eufy, parent, false).apply {
            findViewById<TextView>(android.R.id.title)?.text = title
        }

    private fun makeSwitchCard(
        inflater: LayoutInflater,
        parent: ViewGroup,
        title: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): View {
        val card = inflater.inflate(R.layout.pref_item_eufy, parent, false)
        card.findViewById<TextView>(android.R.id.title)?.text = title
        card.findViewById<TextView>(android.R.id.summary)?.visibility = View.GONE
        val widgetFrame = card.findViewById<LinearLayout>(android.R.id.widget_frame)
        val sw = inflater.inflate(R.layout.pref_widget_switch_eufy, widgetFrame, false) as SwitchCompat
        sw.isChecked = checked
        widgetFrame.addView(sw)
        card.setOnClickListener {
            val next = !sw.isChecked
            sw.isChecked = next
            onToggle(next)
        }
        return card
    }

    private fun makeActionCard(
        inflater: LayoutInflater,
        parent: ViewGroup,
        title: String,
        summary: String,
        onClick: () -> Unit,
    ): View = inflater.inflate(R.layout.pref_item_eufy, parent, false).apply {
        findViewById<TextView>(android.R.id.title)?.text = title
        findViewById<TextView>(android.R.id.summary)?.text = summary
        findViewById<View>(android.R.id.widget_frame)?.visibility = View.GONE
        setOnClickListener { onClick() }
    }

    private fun makeNavCard(
        inflater: LayoutInflater,
        parent: ViewGroup,
        title: String,
        summary: String,
        onClick: () -> Unit,
    ): View = inflater.inflate(R.layout.pref_item_screen_eufy, parent, false).apply {
        findViewById<TextView>(android.R.id.title)?.text = title
        findViewById<TextView>(android.R.id.summary)?.text = summary
        setOnClickListener { onClick() }
    }
}
