package com.aistudio.eufytv.notifications.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.TouchDelegate
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.aistudio.eufytv.notifications.R
import com.aistudio.eufytv.notifications.eufy.BridgeState
import com.aistudio.eufytv.notifications.eufy.EufyConnection
import com.aistudio.eufytv.notifications.isTv
import com.aistudio.eufytv.notifications.settings.Settings
import com.aistudio.eufytv.notifications.settings.SetupActivity
import com.aistudio.eufytv.notifications.settings.SignInActivity

/**
 * Tells the user, on screen and over whatever is playing, when something stops
 * the pop-ups from working (signed out by Eufy, a code needed, no connection,
 * no events, no overlay permission), and keeps reminding them until it is fixed.
 *
 * Problems that need the user show at once. Connection drops are retried
 * quietly for a few minutes first. Once fixed, a short "connected again" note.
 */
class ProblemAlerts(private val context: Context) {
    data class Problem(val message: String, val needsSignIn: Boolean)

    private val main = Handler(Looper.getMainLooper())
    private var activeMessage: String? = null
    private var lastShownAt = 0L
    private var alerted = false
    private var banner: View? = null
    private val removeBanner = Runnable { hideBanner() }

    /** Called every minute and whenever the connection state changes. */
    fun check() {
        val problem = currentProblem(context)
        val now = System.currentTimeMillis()
        if (problem == null) {
            if (alerted) show(context.getString(R.string.problem_fixed), error = false)
            alerted = false
            activeMessage = null
            return
        }
        if (problem.message != activeMessage) {
            activeMessage = problem.message
            lastShownAt = 0L
        }
        val s = Settings(context)
        val repeatMs = s.problemReminderMinutes * 60_000L
        val due = lastShownAt == 0L || (repeatMs > 0 && now - lastShownAt >= repeatMs)
        if (!due) return
        if (s.isQuietNow()) return
        if (!(context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive) return
        if (problem.needsSignIn && SignInActivity.isVisible) return // they're already fixing it
        if (SetupActivity.isVisible) return // the setup guide is showing them what's missing
        Log.w(TAG, "Problem: ${problem.message}")
        show(problem.message, error = true)
        lastShownAt = now
        alerted = true
    }

    private fun show(text: String, error: Boolean) {
        val app = context.applicationContext
        if (!AndroidSettings.canDrawOverlays(app)) {
            Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            return
        }
        hideBanner()
        val isTv = app.isTv()
        val dp = app.resources.displayMetrics.density
        val padH = (20 * BANNER_SCALE * dp).toInt()
        val padV = (14 * BANNER_SCALE * dp).toInt()
        val radius = 12f * BANNER_SCALE * dp

        val container = object : LinearLayout(app) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (isTv && (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE)) {
                    if (event.action == KeyEvent.ACTION_UP) hideBanner()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, if (isTv) padH else (padH * 0.6f).toInt(), padV)
            background = GradientDrawable().apply {
                setColor(if (error) 0xEEB3261E.toInt() else 0xEE1E6B32.toInt())
                cornerRadius = radius
            }
            if (isTv) {
                isFocusable = true
                isFocusableInTouchMode = true
            }
        }

        val messageView = TextView(app).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 18f * BANNER_SCALE
            maxWidth = (app.resources.displayMetrics.widthPixels * 0.6f * BANNER_SCALE).toInt()
        }
        container.addView(
            messageView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        if (!isTv) {
            val closeButton = TextView(app).apply {
                this.text = "×"
                setTextColor(0xE6FFFFFF.toInt())
                textSize = 15f
                gravity = Gravity.CENTER
                contentDescription = app.getString(R.string.popup_close)
                isClickable = true
                isFocusable = false
                setPadding((10 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
                setOnClickListener { hideBanner() }
            }
            container.addView(
                closeButton,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            // Expand the close button's tap target without enlarging the compact banner.
            container.post {
                val rect = Rect()
                closeButton.getHitRect(rect)
                val extra = (16 * dp).toInt()
                rect.top = (rect.top - extra).coerceAtLeast(0)
                rect.bottom = (rect.bottom + extra).coerceAtMost(container.height)
                rect.left = (rect.left - extra).coerceAtLeast(0)
                rect.right = (rect.right + extra).coerceAtMost(container.width)
                container.touchDelegate = TouchDelegate(rect, closeButton)
            }
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        val flags = if (isTv) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (24 * BANNER_SCALE * dp).toInt()
            title = "Doorbell problem"
        }
        try {
            (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(container, lp)
            if (isTv) container.requestFocus()
            banner = container
            main.postDelayed(removeBanner, BANNER_DURATION_MS)
        } catch (e: Exception) {
            Log.w(TAG, "Banner failed, using a toast", e)
            Toast.makeText(app, text, Toast.LENGTH_LONG).show()
        }
    }

    fun release() = hideBanner()

    private fun hideBanner() {
        main.removeCallbacks(removeBanner)
        banner?.let { v ->
            runCatching { (v.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) }
        }
        banner = null
    }

    companion object {
        private const val TAG = "ProblemAlerts"
        /** Scale factor to make the problem alert banner 40% smaller than the original size. */
        private const val BANNER_SCALE = 0.6f
        private const val BANNER_DURATION_MS = 5_000L
        /** How long a dropped connection is retried quietly before telling the user. */
        private const val GRACE_MS = 5 * 60_000L

        /** What is wrong right now, or null. Also used by the settings screen. */
        fun currentProblem(context: Context, now: Long = System.currentTimeMillis()): Problem? {
            val state = EufyConnection.state
            val since = now - EufyConnection.stateSince
            val ctx = context.applicationContext
            return when (state) {
                is BridgeState.SignedOut -> null
                is BridgeState.SignInFailed ->
                    Problem(ctx.getString(R.string.problem_sign_in_failed, state.message), needsSignIn = true)
                is BridgeState.NeedCode, is BridgeState.NeedCaptcha ->
                    Problem(ctx.getString(R.string.problem_needs_sign_in), needsSignIn = true)
                is BridgeState.Disconnected ->
                    if (since >= GRACE_MS) Problem(ctx.getString(R.string.problem_offline, state.message), false) else null
                is BridgeState.Connecting ->
                    if (since >= GRACE_MS) Problem(ctx.getString(R.string.problem_offline, "still connecting"), false) else null
                is BridgeState.Connected ->
                    if (!state.receivingEvents && since >= GRACE_MS) Problem(ctx.getString(R.string.problem_no_events), false)
                    else if (!AndroidSettings.canDrawOverlays(ctx)) Problem(ctx.getString(R.string.problem_no_overlay), false)
                    else null
            }
        }
    }
}
