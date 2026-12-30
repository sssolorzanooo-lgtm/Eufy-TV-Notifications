package com.aistudio.eufytv.notifications.popup

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.aistudio.eufytv.notifications.Diag
import com.aistudio.eufytv.notifications.EufyTvApp
import com.aistudio.eufytv.notifications.R
import com.aistudio.eufytv.notifications.eufy.DoorbellEvent
import com.aistudio.eufytv.notifications.eufy.EufyConnection
import com.aistudio.eufytv.notifications.eufy.EventType
import com.aistudio.eufytv.notifications.eufy.LiveStreamSink
import com.aistudio.eufytv.notifications.isTv
import com.aistudio.eufytv.notifications.service.EventRouter
import com.aistudio.eufytv.notifications.service.SleepService
import com.aistudio.eufytv.notifications.settings.Settings
import io.github.adamstottdev.updater.AppUpdater
import java.text.DateFormat
import java.util.Date

/**
 * Shows the doorbell pop-up over whatever is on screen, keeps it up for the
 * configured time, and hides it again.
 *
 * Uses an overlay window when the app may draw over other apps, otherwise a
 * full-screen activity.
 *
 * Non-ring events (MOTION, PERSON, TEST, LIVE) connect silently in the background
 * and are only shown (and only wake the screen / start the timer) once the first
 * video frame has decoded. Only RING shows the immediate connecting card.
 */
object PopupController {
    private const val TAG = "PopupController"
    /** Shape of the E340's picture (1600x2200), used until the real size is known. */
    private const val DEFAULT_ASPECT = 1600f / 2200f
    /** Minimum time to stay on a camera before Follow motion switches to another. */
    private const val MIN_DWELL_MS = 1_500L
    /** Minimum time a Follow motion connection runs before another event can replace it. */
    private const val MIN_CONNECT_MS = 4_000L
    /** How long to wait for the first frame before giving up on a stream. */
    private const val CONNECT_TIMEOUT_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())

    // Active (visible) pop-up state
    private var overlay: View? = null
    private var currentView: PopupView? = null
    private var activity: PopupActivity? = null
    @Volatile private var current: DoorbellEvent? = null
    private var live: LiveSink? = null
    private var screenLock: PowerManager.WakeLock? = null
    private var durationMs = 30_000L
    /** True when the TV was asleep and this pop-up woke it, so it goes back to sleep after. */
    private var wokeTv = false
    private var appContext: Context? = null
    private var style: Settings.Style? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var configCallbacks: ComponentCallbacks? = null
    @Volatile private var currentShownAtMs = 0L
    private val hideRunnable = Runnable { onDisplayTimerExpired() }

    // Pending (silent background connect) state for non-RING events
    @Volatile private var pending: DoorbellEvent? = null
    private var pendingView: PopupView? = null
    private var pendingOverlay: View? = null
    private var pendingOverlayParams: WindowManager.LayoutParams? = null
    private var pendingLive: LiveSink? = null
    private var pendingStyle: Settings.Style? = null
    private var pendingDurationMs = 30_000L
    private var pendingAsleep = false
    private var pendingUseActivity = false
    private var pendingSurfaceTexture: SurfaceTexture? = null
    private var pendingSurface: Surface? = null
    @Volatile private var pendingStartedAtMs = 0L
    // Handoff state when promoting a ready off-screen stream into a newly launched PopupActivity
    private var handoffToActivity = false
    private var handoffSurfaceTexture: SurfaceTexture? = null
    private var handoffSurface: Surface? = null
    private val pendingTimeoutRunnable = Runnable {
        val sink = pendingLive ?: return@Runnable
        Log.i(TAG, "Silent connect timed out for ${pending?.deviceName ?: sink.serial}")
        failPending(sink)
    }

    @Volatile private var queuedFollowEvent: DoorbellEvent? = null
    private val queuedFollowRunnable = Runnable {
        val next = queuedFollowEvent ?: return@Runnable
        queuedFollowEvent = null
        val app = appContext ?: return@Runnable
        val settings = Settings(app)
        if (!settings.followMotion || EventRouter.isSnoozed() || current?.type == EventType.RING) {
            return@Runnable
        }
        val active = current
        if (active != null && active.deviceSerial == next.deviceSerial) {
            val pendingSerial = pendingLive?.serial
            if (pending != null) {
                cancelPending(stopStream = pendingSerial != null && pendingSerial != active.deviceSerial)
                if (pendingSerial != null && pendingSerial != active.deviceSerial) {
                    resumeCurrent(active, previousSerial = pendingSerial)
                }
            }
            return@Runnable
        }
        if (pending?.deviceSerial == next.deviceSerial) return@Runnable
        Log.i(TAG, "Follow motion wait elapsed; switching to ${next.deviceName}")
        startSilentConnect(app, settings, next, durationOverrideMs = null)
    }

    /** The event currently on screen, if any. */
    val currentEvent: DoorbellEvent? get() = current

    /** The event currently connecting silently in the background, if any. */
    val pendingEvent: DoorbellEvent? get() = pending

    fun isShowing(serial: String) = current?.deviceSerial == serial

    fun isPending(serial: String) = pending?.deviceSerial == serial

    /** True while any pop-up is on screen. */
    val isActive get() = current != null

    /** True while a silent background connection is in flight. */
    val hasPending get() = pending != null

    /** True while a Follow motion switch is waiting for the minimum dwell time. */
    val hasQueued get() = queuedFollowEvent != null

    /** Upgrades the tracked active event (e.g., MOTION to PERSON) without interrupting video. */
    fun updateCurrentEvent(event: DoorbellEvent) {
        if (current?.deviceSerial == event.deviceSerial) {
            current = event
        }
    }

    /** Upgrades the tracked pending event (e.g., MOTION to PERSON) without restarting connection. */
    fun updatePendingEvent(event: DoorbellEvent) {
        if (pending?.deviceSerial == event.deviceSerial) {
            pending = event
        }
    }

    private fun isSilentConnect(event: DoorbellEvent): Boolean =
        event.type != EventType.RING

    private fun pendingConnectRemainingMs(now: Long = System.currentTimeMillis()): Long {
        if (pending == null || pendingStartedAtMs == 0L) return 0L
        return (MIN_CONNECT_MS - (now - pendingStartedAtMs)).coerceAtLeast(0L)
    }

    /** Handles a MOTION or PERSON event while Follow motion is enabled. */
    fun followMotionEvent(context: Context, event: DoorbellEvent) = main.post {
        val app = context.applicationContext
        val settings = Settings(app)
        appContext = app
        if (EufyTvApp.UPDATES_ENABLED) AppUpdater.dismissPrompts()

        val active = current
        if (active?.type == EventType.RING) {
            Log.i(TAG, "Ignoring follow motion from ${event.deviceName}: ring is active")
            return@post
        }
        if (EventRouter.isSnoozed()) {
            Log.i(TAG, "Ignoring follow motion from ${event.deviceName}: motion snoozed")
            return@post
        }

        // Every accepted event restarts the display timer when a pop-up is already showing.
        if (active != null) {
            main.removeCallbacks(hideRunnable)
            main.postDelayed(hideRunnable, durationMs)
        }

        val now = System.currentTimeMillis()
        val pend = pending
        val connectRemaining = pendingConnectRemainingMs(now)

        // Same camera already silently connecting: keep going and upgrade tier if higher.
        if (pend != null && pend.deviceSerial == event.deviceSerial) {
            clearQueuedFollow()
            if (EventRouter.eventTier(event.type) > EventRouter.eventTier(pend.type)) {
                pending = event
            }
            return@post
        }

        // Let an in-flight connection that started less than 4s ago finish; keep only the newest event queued.
        if (pend != null && connectRemaining > 0L) {
            queuedFollowEvent = event
            val dwellRemaining = if (active != null) {
                (MIN_DWELL_MS - (now - currentShownAtMs)).coerceAtLeast(0L)
            } else 0L
            val waitMs = maxOf(connectRemaining, dwellRemaining)
            main.removeCallbacks(queuedFollowRunnable)
            main.postDelayed(queuedFollowRunnable, waitMs)
            Log.i(
                TAG,
                "Follow motion keeping ${pend.deviceName} connecting (${connectRemaining}ms left); " +
                    "queued ${event.deviceName} for ${waitMs}ms",
            )
            return@post
        }

        // Same camera already on screen: stay here and cancel any older pending or queued switches.
        if (active != null && active.deviceSerial == event.deviceSerial) {
            if (active.type in setOf(EventType.MOTION, EventType.PERSON) &&
                EventRouter.eventTier(event.type) > EventRouter.eventTier(active.type)
            ) {
                current = event
            }
            val pendingSerial = pendingLive?.serial
            clearQueuedFollow()
            if (pend != null) {
                cancelPending(stopStream = pendingSerial != null && pendingSerial != active.deviceSerial)
                if (pendingSerial != null && pendingSerial != active.deviceSerial) {
                    resumeCurrent(active, previousSerial = pendingSerial)
                }
            }
            return@post
        }

        // Different camera: enforce minimum dwell time on the camera currently showing.
        if (active != null) {
            val elapsed = now - currentShownAtMs
            if (elapsed < MIN_DWELL_MS) {
                val pendingSerial = pendingLive?.serial
                if (pend != null) {
                    cancelPending(stopStream = pendingSerial != null && pendingSerial != active.deviceSerial)
                    if (pendingSerial != null && pendingSerial != active.deviceSerial) {
                        resumeCurrent(active, previousSerial = pendingSerial)
                    }
                }
                queuedFollowEvent = event
                val remaining = (MIN_DWELL_MS - elapsed).coerceAtLeast(0L)
                main.removeCallbacks(queuedFollowRunnable)
                main.postDelayed(queuedFollowRunnable, remaining)
                Log.i(TAG, "Follow motion queued ${event.deviceName} for ${remaining}ms")
                return@post
            }
        }

        // Dwell elapsed (or nothing showing yet): cancel older switch and connect to the newest event.
        clearQueuedFollow()
        startSilentConnect(app, settings, event, durationOverrideMs = null)
    }

    /** Shows the pop-up for [event]; [durationOverrideMs] replaces the user's duration (used by tests). */
    fun show(context: Context, event: DoorbellEvent, durationOverrideMs: Long? = null) = main.post {
        val app = context.applicationContext
        val settings = Settings(app)
        appContext = app
        if (EufyTvApp.UPDATES_ENABLED) AppUpdater.dismissPrompts() // the doorbell comes first

        if (isSilentConnect(event)) {
            startSilentConnect(app, settings, event, durationOverrideMs)
            return@post
        }

        // RING: cancel any pending or queued motion switch and show the connecting card immediately.
        val pendingSerial = pendingLive?.serial
        cancelPendingAndQueued(stopStream = pendingSerial != null && pendingSerial != event.deviceSerial)
        hide(replacing = true)

        val asleep = !(app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (asleep && !settings.wakeScreen) {
            Log.i(TAG, "TV is asleep and waking it is off, no pop-up for ${event.type}")
            return@post
        }
        current = event
        currentShownAtMs = System.currentTimeMillis()
        // A pop-up that replaces one which woke the TV keeps the "asleep" look.
        val s = settings.style(asleep = (asleep || wokeTv) && settings.wakeScreen)
        style = s
        durationMs = durationOverrideMs ?: (s.durationSeconds * 1000L)

        Diag.init(app)
        Diag.i(TAG, "Showing ${event.type} from ${event.deviceName} for ${durationMs / 1000}s " +
            "(overlay=${AndroidSettings.canDrawOverlays(app)}, asleep=$asleep, mode=${s.mode}, wake=${settings.wakeScreen})")
        if (settings.wakeScreen) {
            // A pop-up that replaces one which woke the TV keeps that flag.
            wokeTv = wokeTv || asleep
            wakeScreen(app)
        }

        val label = if (settings.showLabel) labelFor(app, event) else null
        val locked = isDeviceLocked(app)
        if (AndroidSettings.canDrawOverlays(app) && !locked) {
            showOverlay(app, settings, s, event, label)
        } else {
            Log.i(TAG, if (locked) "Device is locked, using full-screen activity" else "No overlay permission, using full-screen activity")
            app.startActivity(
                Intent(app, PopupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }
        main.postDelayed(hideRunnable, durationMs)
    }

    private fun startSilentConnect(
        app: Context,
        settings: Settings,
        event: DoorbellEvent,
        durationOverrideMs: Long?,
    ) {
        if (event.type == EventType.TEST) {
            // Test event with no camera has no video frame to decode; show nothing.
            Log.i(TAG, "Skipping TEST pop-up with no camera (no connecting screen)")
            return
        }
        val asleep = !(app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (asleep && !settings.wakeScreen) {
            Log.i(TAG, "Device is asleep and waking it is off, skipping silent connect for ${event.type}")
            return
        }

        // Replace any previous pending silent attempt cleanly.
        cancelPending(stopStream = pendingLive?.serial != event.deviceSerial)

        val s = settings.style(asleep = (asleep || wokeTv) && settings.wakeScreen)
        val durMs = durationOverrideMs ?: (s.durationSeconds * 1000L)
        val locked = isDeviceLocked(app)
        val useActivity = activity != null || !AndroidSettings.canDrawOverlays(app) || locked
        // When the screen is off, always decode off-screen even if overlay permission is granted.
        val decodeOffscreen = useActivity || asleep

        pending = event
        pendingStyle = s
        pendingDurationMs = durMs
        pendingAsleep = asleep
        pendingUseActivity = useActivity
        pendingStartedAtMs = System.currentTimeMillis()

        Diag.init(app)
        Diag.i(
            TAG,
            "Silently connecting ${event.type} from ${event.deviceName} " +
                "(useActivity=$useActivity, decodeOffscreen=$decodeOffscreen, locked=$locked, asleep=$asleep, replacing=${current != null})",
        )

        val audio = audioEnabledFor(s, event)

        if (decodeOffscreen) {
            // Decode to an off-screen SurfaceTexture until the first frame arrives (API 24+ constructor).
            val st = SurfaceTexture(0).apply { setDefaultBufferSize(1280, 720) }
            val surface = Surface(st)
            pendingSurfaceTexture = st
            pendingSurface = surface
            startPendingVideo(event, null, surface, audio)
        } else {
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayWindowType(),
                flags,
                PixelFormat.TRANSLUCENT,
            )
            lp.title = "Doorbell pop-up"
            applyOverlayGeometry(app, s, lp)

            val label = if (settings.showLabel) labelFor(app, event) else null
            lateinit var hiddenView: PopupView
            hiddenView = buildView(
                ctx = app,
                event = event,
                label = label,
                cardGravity = cardGravityFor(s),
                isActivity = false,
                silentConnect = true,
                onSurfaceOverride = { surface ->
                    if (pending === event && pendingView === hiddenView) {
                        startPendingVideo(event, hiddenView, surface, audio)
                    }
                },
            )
            pendingView = hiddenView
            pendingOverlay = hiddenView
            pendingOverlayParams = lp
            wm.addView(hiddenView, lp)
        }

        main.removeCallbacks(pendingTimeoutRunnable)
        main.postDelayed(pendingTimeoutRunnable, CONNECT_TIMEOUT_MS)
    }

    private fun startPendingVideo(event: DoorbellEvent, view: PopupView?, surface: Surface, audio: Boolean) {
        lateinit var sink: LiveSink
        sink = LiveSink(
            serial = event.deviceSerial,
            surface = surface,
            view = view,
            audioOn = audio,
            audioUnlockedInitial = false,
            ignoreErrors = true,
            cacheKeyframes = true,
            onFirstFrameCallback = {
                main.post { revealPending(sink) }
            },
            onStopCallback = { reason ->
                main.post {
                    if (pendingLive === sink) {
                        Log.i(TAG, "Silent connect stopped for ${event.deviceName}${reason?.let { ": $it" } ?: ""}")
                        failPending(sink)
                    }
                }
            },
        )
        pendingLive = sink
        EufyConnection.startLivestream(event.deviceSerial, sink)
    }

    private fun revealPending(sink: LiveSink) {
        if (pendingLive !== sink) return
        val event = pending ?: return
        val s = pendingStyle ?: return
        val durMs = pendingDurationMs
        val wasAsleep = pendingAsleep
        val app = appContext ?: return
        val settings = Settings(app)

        main.removeCallbacks(pendingTimeoutRunnable)

        val asleepNow = !(app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if ((asleepNow || wasAsleep) && !settings.wakeScreen) {
            Log.i(TAG, "Device is asleep and waking is off; discarding ready ${event.type}")
            failPending(sink)
            return
        }

        val lockedNow = isDeviceLocked(app)
        val shouldUseActivity = pendingUseActivity || activity != null || !AndroidSettings.canDrawOverlays(app) || lockedNow

        // Detach pending fields now that this stream is being promoted.
        val promotedView = pendingView
        val promotedOverlay = pendingOverlay
        val promotedLp = pendingOverlayParams
        val offscreenSt = pendingSurfaceTexture
        val offscreenSurface = pendingSurface
        clearPendingRefs()

        // Release previous active stream without stopping the bridge (it's already streaming sink.serial).
        val oldOverlay = overlay
        val oldActivity = activity
        val oldLive = live
        live = null
        oldLive?.release()
        unregisterConfigCallbacks()
        if (oldOverlay != null) {
            removeOverlayView(oldOverlay)
        }
        overlay = null
        overlayParams = null
        currentView = null

        current = event
        currentShownAtMs = System.currentTimeMillis()
        style = s
        durationMs = durMs
        live = sink
        clearHandoff()

        // Wake the screen only now that video is ready.
        if (settings.wakeScreen) {
            wokeTv = wokeTv || asleepNow || wasAsleep
            wakeScreen(app)
        }

        Diag.i(TAG, "Video ready for ${event.type} from ${event.deviceName}; showing for ${durationMs / 1000}s")

        if (shouldUseActivity) {
            // If we had an invisible overlay pre-connecting and the device locked mid-connect, drop it.
            if (promotedOverlay != null) removeOverlayView(promotedOverlay)

            val label = if (settings.showLabel) labelFor(app, event) else null
            if (oldActivity != null) {
                lateinit var newView: PopupView
                newView = buildView(
                    ctx = oldActivity,
                    event = event,
                    label = label,
                    isActivity = true,
                    silentConnect = true,
                    onSurfaceOverride = { activitySurface ->
                        if (live === sink) {
                            sink.attachRenderTarget(activitySurface, newView)
                            releaseOffscreen(offscreenSurface, offscreenSt)
                            sink.unlockAudio()
                            newView.revealVideo(focusable = true, waitForFrame = true)
                        } else {
                            releaseOffscreen(offscreenSurface, offscreenSt)
                        }
                    },
                )
                currentView = newView
                oldActivity.replaceContent(newView)
            } else {
                // Hold offscreen surface/texture until attachActivity takes over the stream.
                handoffSurface = offscreenSurface
                handoffSurfaceTexture = offscreenSt
                handoffToActivity = true
                Log.i(TAG, if (lockedNow) "Device is locked, opening full-screen activity with ready video" else "Opening full-screen activity with ready video")
                app.startActivity(
                    Intent(app, PopupActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            }
        } else if (promotedOverlay != null && promotedView != null && promotedLp != null) {
            releaseOffscreen(offscreenSurface, offscreenSt)
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            promotedLp.flags = promotedLp.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            if (settings.backCloses) {
                promotedLp.flags = promotedLp.flags and
                    (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).inv()
                promotedLp.flags = promotedLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            }
            runCatching { wm.updateViewLayout(promotedOverlay, promotedLp) }
                .onFailure { Log.w(TAG, "updateViewLayout on reveal failed", it) }

            overlay = promotedOverlay
            overlayParams = promotedLp
            currentView = promotedView
            if (!app.isTv()) registerConfigCallbacks(app)
            promotedView.revealVideo(focusable = settings.backCloses)
            if (settings.backCloses) {
                promotedView.post {
                    if (overlay === promotedView) promotedView.requestFocus()
                }
            }
            sink.unlockAudio()
        } else {
            // Decoded off-screen because the screen was off; add overlay now that video is ready.
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            flags = if (settings.backCloses) {
                flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            } else {
                flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayWindowType(),
                flags,
                PixelFormat.TRANSLUCENT,
            )
            lp.title = "Doorbell pop-up"
            applyOverlayGeometry(app, s, lp)

            val label = if (settings.showLabel) labelFor(app, event) else null
            lateinit var newView: PopupView
            newView = buildView(
                ctx = app,
                event = event,
                label = label,
                cardGravity = cardGravityFor(s),
                isActivity = false,
                silentConnect = true,
                onSurfaceOverride = { overlaySurface ->
                    if (live === sink) {
                        sink.attachRenderTarget(overlaySurface, newView)
                        releaseOffscreen(offscreenSurface, offscreenSt)
                        sink.unlockAudio()
                        newView.revealVideo(focusable = settings.backCloses, waitForFrame = true)
                        if (settings.backCloses) {
                            newView.post {
                                if (overlay === newView) newView.requestFocus()
                            }
                        }
                    } else {
                        releaseOffscreen(offscreenSurface, offscreenSt)
                    }
                },
            )
            overlay = newView
            overlayParams = lp
            currentView = newView
            wm.addView(newView, lp)
            if (!app.isTv()) registerConfigCallbacks(app)
        }

        main.removeCallbacks(hideRunnable)
        main.postDelayed(hideRunnable, durationMs)

        // If a newer Follow motion event queued while connecting, honor the 1.5s dwell before switching.
        val queued = queuedFollowEvent
        if (queued != null) {
            if (!settings.followMotion || EventRouter.isSnoozed() || event.type == EventType.RING ||
                queued.deviceSerial == event.deviceSerial
            ) {
                clearQueuedFollow()
            } else {
                main.removeCallbacks(queuedFollowRunnable)
                main.postDelayed(queuedFollowRunnable, MIN_DWELL_MS)
                Log.i(TAG, "Follow motion finished ${event.deviceName}; queued ${queued.deviceName} for ${MIN_DWELL_MS}ms")
            }
        }
    }

    private fun failPending(sink: LiveSink) {
        if (pendingLive !== sink) return
        val failedSerial = sink.serial
        cancelPending(stopStream = true)

        val app = appContext
        val queued = queuedFollowEvent
        if (app != null && queued != null) {
            val settings = Settings(app)
            val activeEvent = current
            if (!settings.followMotion || EventRouter.isSnoozed() || activeEvent?.type == EventType.RING) {
                clearQueuedFollow()
            } else if (queued.deviceSerial == activeEvent?.deviceSerial) {
                clearQueuedFollow()
                if (activeEvent.type != EventType.TEST) {
                    resumeCurrent(activeEvent, previousSerial = failedSerial)
                }
                return
            } else if (activeEvent != null) {
                val dwellRemaining = (MIN_DWELL_MS - (System.currentTimeMillis() - currentShownAtMs)).coerceAtLeast(0L)
                if (dwellRemaining > 0L) {
                    if (activeEvent.type != EventType.TEST) {
                        resumeCurrent(activeEvent, previousSerial = failedSerial)
                    }
                    main.removeCallbacks(queuedFollowRunnable)
                    main.postDelayed(queuedFollowRunnable, dwellRemaining)
                    Log.i(TAG, "Follow motion failed $failedSerial; waiting ${dwellRemaining}ms dwell for ${queued.deviceName}")
                    return
                }
                clearQueuedFollow()
                Log.i(TAG, "Follow motion failed $failedSerial; switching to queued ${queued.deviceName}")
                startSilentConnect(app, settings, queued, durationOverrideMs = null)
                return
            } else {
                clearQueuedFollow()
                Log.i(TAG, "Follow motion failed $failedSerial; connecting queued ${queued.deviceName}")
                startSilentConnect(app, settings, queued, durationOverrideMs = null)
                return
            }
        }

        val activeEvent = current
        if (activeEvent != null && activeEvent.type != EventType.TEST) {
            // Keep showing the current camera (last frame held) and resume its stream silently.
            resumeCurrent(activeEvent, previousSerial = failedSerial)
        } else if (activeEvent == null) {
            // If current's timer expired while pending was connecting, finish sleeping the TV if needed.
            maybeSleepIfWoken()
        }
    }

    private fun resumeCurrent(event: DoorbellEvent, previousSerial: String) {
        val view = currentView ?: return
        val surface = view.videoSurface ?: return
        if (!surface.isValid) return
        val app = appContext ?: return
        val s = style ?: Settings(app).style(asleep = wokeTv)
        val audio = audioEnabledFor(s, event)

        Log.i(TAG, "Resuming ${event.deviceName} after failed switch from $previousSerial")
        val oldLive = live
        live = null
        oldLive?.release()

        lateinit var resumedSink: LiveSink
        resumedSink = LiveSink(
            serial = event.deviceSerial,
            surface = surface,
            view = view,
            audioOn = audio,
            audioUnlockedInitial = true,
            ignoreErrors = true,
            cacheKeyframes = false,
            onFirstFrameCallback = {
                Diag.i(TAG, "Resumed picture on screen for ${event.deviceName}")
            },
            onStopCallback = { reason ->
                main.post {
                    if (live === resumedSink && pending == null) {
                        Log.i(TAG, "Resumed stream stopped for ${event.deviceName}${reason?.let { ": $it" } ?: ""}")
                    }
                }
            },
        )
        live = resumedSink
        EufyConnection.startLivestream(event.deviceSerial, resumedSink)
    }

    private fun clearQueuedFollow() {
        main.removeCallbacks(queuedFollowRunnable)
        queuedFollowEvent = null
    }

    private fun cancelPendingAndQueued(stopStream: Boolean = true) {
        clearQueuedFollow()
        cancelPending(stopStream)
    }

    private fun cancelPending(stopStream: Boolean = true) {
        main.removeCallbacks(pendingTimeoutRunnable)
        val sink = pendingLive
        val view = pendingOverlay
        val st = pendingSurfaceTexture
        val surface = pendingSurface
        clearPendingRefs()

        if (sink != null) {
            if (stopStream) EufyConnection.stopLivestream(sink.serial)
            sink.release()
        }
        if (view != null) {
            removeOverlayView(view)
        }
        releaseOffscreen(surface, st)
    }

    private fun clearHandoff() {
        handoffToActivity = false
        releaseOffscreen(handoffSurface, handoffSurfaceTexture)
        handoffSurface = null
        handoffSurfaceTexture = null
    }

    private fun clearPendingRefs() {
        pending = null
        pendingView = null
        pendingOverlay = null
        pendingOverlayParams = null
        pendingLive = null
        pendingStyle = null
        pendingAsleep = false
        pendingUseActivity = false
        pendingSurfaceTexture = null
        pendingSurface = null
        pendingStartedAtMs = 0L
    }

    private fun onDisplayTimerExpired() {
        if (pending != null) {
            // Let the in-flight silent connection finish; hide only the expired pop-up for now.
            hideCurrentOnly()
        } else {
            hide(replacing = false)
        }
    }

    private fun hideCurrentOnly() {
        main.removeCallbacks(hideRunnable)
        if (current != null) Log.i(TAG, "Hiding expired pop-up while silent connect finishes")
        live?.release()
        live = null
        unregisterConfigCallbacks()
        overlay?.let(::removeOverlayView)
        overlay = null
        overlayParams = null
        currentView = null
        val oldActivity = activity
        activity = null
        oldActivity?.finish()
        current = null
        currentShownAtMs = 0L
    }

    /** Keeps the pop-up up for another full duration. */
    fun extend() = main.post {
        if (current == null) return@post
        main.removeCallbacks(hideRunnable)
        main.postDelayed(hideRunnable, durationMs)
    }

    fun hide() = hide(replacing = false)

    private fun hide(replacing: Boolean) {
        main.removeCallbacks(hideRunnable)
        if (!replacing) cancelPendingAndQueued(stopStream = true)
        if (current != null) Log.i(TAG, "Hiding pop-up")
        live?.let { l ->
            live = null
            EufyConnection.stopLivestream(l.serial)
            l.release()
        }
        clearHandoff()
        unregisterConfigCallbacks()
        overlay?.let(::removeOverlayView)
        overlay = null
        overlayParams = null
        currentView = null
        // Clear activity before finish() so replacing a stream never triggers closedByUser().
        val oldActivity = activity
        activity = null
        oldActivity?.finish()
        screenLock?.takeIf { it.isHeld }?.release()
        screenLock = null
        if (!replacing) maybeSleepIfWoken()
        current = null
        currentShownAtMs = 0L
    }

    private fun maybeSleepIfWoken() {
        val app = appContext ?: return
        if (wokeTv) {
            wokeTv = false
            if (Settings(app).sleepAfter) {
                val ok = SleepService.sleepNow()
                Log.i(TAG, if (ok) "Putting the TV back to sleep" else "Can't put the TV to sleep (not allowed)")
            }
        }
    }

    /** Called by [PopupActivity] to put the pop-up content in its window. */
    internal fun attachActivity(a: PopupActivity): View? {
        val event = current ?: return null
        activity = a
        val settings = Settings(a)
        val label = if (settings.showLabel) labelFor(a, event) else null

        if (handoffToActivity && live != null) {
            val handedSink = live!!
            val offSurface = handoffSurface
            val offSt = handoffSurfaceTexture
            handoffToActivity = false
            handoffSurface = null
            handoffSurfaceTexture = null
            lateinit var view: PopupView
            view = buildView(
                ctx = a,
                event = event,
                label = label,
                isActivity = true,
                silentConnect = true,
                onSurfaceOverride = { activitySurface ->
                    if (live === handedSink) {
                        handedSink.attachRenderTarget(activitySurface, view)
                        releaseOffscreen(offSurface, offSt)
                        handedSink.unlockAudio()
                        view.revealVideo(focusable = true, waitForFrame = true)
                    } else {
                        releaseOffscreen(offSurface, offSt)
                    }
                },
            )
            currentView = view
            return view
        }

        val view = buildView(a, event, label, isActivity = true)
        currentView = view
        return view
    }

    internal fun activityClosed(a: PopupActivity) {
        if (activity === a) {
            activity = null
            closedByUser()
        }
    }

    /** Someone closed it with the remote, so they're watching: leave the TV on and optionally snooze motion. */
    private fun closedByUser() {
        val dismissedEvent = current
        // Closing explicitly cancels any pending or queued switch too.
        cancelPendingAndQueued(stopStream = true)
        wokeTv = false
        hide(replacing = false)
        val app = appContext ?: return
        if (dismissedEvent != null &&
            dismissedEvent.type in setOf(EventType.RING, EventType.MOTION, EventType.PERSON)
        ) {
            val s = Settings(app)
            if (s.dismissSnoozeEnabled) {
                val mins = s.dismissSnoozeMinutes
                EventRouter.snooze(mins)
                Log.i(TAG, "Dismissed ${dismissedEvent.type} from ${dismissedEvent.deviceName}; snoozed motion/person for ${mins}m")
                Toast.makeText(
                    app,
                    app.resources.getQuantityString(R.plurals.snooze_started, mins, mins),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun showOverlay(app: Context, settings: Settings, style: Settings.Style, event: DoorbellEvent, label: String?) {
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        flags = if (settings.backCloses) {
            flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            flags,
            PixelFormat.TRANSLUCENT,
        )
        lp.title = "Doorbell pop-up"
        applyOverlayGeometry(app, style, lp)

        val view = buildView(app, event, label, cardGravityFor(style), isActivity = false)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (overlay === v) Log.w(TAG, "Overlay removed by the system")
            }
        })
        wm.addView(view, lp)
        Log.i(TAG, "Overlay added ${lp.width}x${lp.height}")
        overlay = view
        currentView = view
        overlayParams = lp
        if (!app.isTv()) registerConfigCallbacks(app)
        if (settings.backCloses) view.requestFocus()
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

    private fun isDeviceLocked(app: Context): Boolean =
        !app.isTv() &&
            (app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true

    private fun cardGravityFor(style: Settings.Style): Int =
        if (style.mode == Settings.PopupMode.PIP) {
            when (style.corner) {
                Settings.Corner.TOP_LEFT, Settings.Corner.TOP_RIGHT -> Gravity.TOP
                Settings.Corner.BOTTOM_LEFT, Settings.Corner.BOTTOM_RIGHT -> Gravity.BOTTOM
            }
        } else {
            Gravity.CENTER
        }

    private fun audioEnabledFor(s: Settings.Style, event: DoorbellEvent): Boolean = when (s.audio) {
        Settings.Audio.OFF -> false
        Settings.Audio.ON -> true
        Settings.Audio.RING_ONLY -> event.type == EventType.RING || event.type == EventType.LIVE
    }

    private fun removeOverlayView(v: View) {
        try {
            (v.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (e: Exception) {
            Log.w(TAG, "removeView failed", e)
        }
    }

    private fun releaseOffscreen(surface: Surface?, st: SurfaceTexture?) {
        runCatching { surface?.release() }
        runCatching { st?.release() }
    }

    private fun applyOverlayGeometry(app: Context, style: Settings.Style, lp: WindowManager.LayoutParams) {
        val screen = app.resources.displayMetrics
        val sw = screen.widthPixels
        val sh = screen.heightPixels
        if (style.mode == Settings.PopupMode.PIP) {
            if (app.isTv()) {
                val h = (sh * style.heightFraction).toInt()
                lp.height = h
                lp.width = (h * DEFAULT_ASPECT).toInt()
                val margin = (sw * 0.03f).toInt()
                lp.x = margin
                lp.y = margin
            } else {
                val maxW = (sw * 0.94f).toInt()
                var h = (sh * style.heightFraction).toInt()
                var w = (h * DEFAULT_ASPECT).toInt()
                if (w > maxW) {
                    w = maxW
                    h = (w / DEFAULT_ASPECT).toInt()
                }
                lp.height = h
                lp.width = w
                val margin = (minOf(sw, sh) * 0.03f).toInt()
                lp.x = margin
                lp.y = margin
            }
            lp.gravity = when (style.corner) {
                Settings.Corner.TOP_LEFT -> Gravity.TOP or Gravity.START
                Settings.Corner.TOP_RIGHT -> Gravity.TOP or Gravity.END
                Settings.Corner.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
                Settings.Corner.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
            }
        } else {
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            lp.x = 0
            lp.y = 0
        }
    }

    private fun registerConfigCallbacks(app: Context) {
        unregisterConfigCallbacks()
        val cb = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                main.post {
                    val v = overlay ?: return@post
                    val lp = overlayParams ?: return@post
                    val s = style ?: return@post
                    applyOverlayGeometry(app, s, lp)
                    runCatching {
                        (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(v, lp)
                    }.onFailure { Log.w(TAG, "updateViewLayout on rotation failed", it) }
                }
            }

            override fun onLowMemory() = Unit
        }
        app.registerComponentCallbacks(cb)
        configCallbacks = cb
    }

    private fun unregisterConfigCallbacks() {
        val cb = configCallbacks ?: return
        configCallbacks = null
        appContext?.let { runCatching { it.unregisterComponentCallbacks(cb) } }
    }

    private fun buildView(
        ctx: Context,
        event: DoorbellEvent,
        label: String?,
        cardGravity: Int = Gravity.CENTER,
        isActivity: Boolean = false,
        silentConnect: Boolean = false,
        onSurfaceOverride: ((Surface) -> Unit)? = null,
    ): PopupView {
        val showClose = !ctx.isTv() && (isActivity || Settings(ctx).backCloses)
        lateinit var view: PopupView
        view = PopupView(
            ctx,
            label,
            event.looksLike ?: event.type,
            event.deviceName,
            cardGravity,
            onSurface = onSurfaceOverride ?: { surface -> startVideo(ctx, event, view, surface) },
            onClose = { closedByUser() },
            showCloseButton = showClose,
            silentConnect = silentConnect,
        )
        return view
    }

    private fun startVideo(ctx: Context, event: DoorbellEvent, view: PopupView, surface: Surface) {
        val audio = audioEnabledFor(style ?: Settings(ctx).style(asleep = false), event)
        Diag.i(TAG, "Asking for video from ${event.deviceName}")
        lateinit var sink: LiveSink
        sink = LiveSink(
            serial = event.deviceSerial,
            surface = surface,
            view = view,
            audioOn = audio,
            audioUnlockedInitial = true,
            ignoreErrors = false,
            cacheKeyframes = false,
            onFirstFrameCallback = {
                Diag.i(TAG, "First picture on screen")
            },
            onStopCallback = { reason ->
                main.post {
                    // While a silent priority switch is connecting, ignore onStop so the last frame stays held.
                    if (pending != null || live !== sink) return@post
                    if (reason != null) view.showMessage(reason)
                }
            },
        )
        live = sink
        EufyConnection.startLivestream(event.deviceSerial, sink)
        // Say so if the camera never sends video, rather than showing the card forever.
        main.postDelayed({
            if (live === sink && !sink.started && pending == null) {
                view.showMessage(ctx.getString(R.string.popup_no_video))
            }
        }, CONNECT_TIMEOUT_MS)
    }

    /** Receives the camera's livestream and plays it in the pop-up. */
    private class LiveSink(
        val serial: String,
        @Volatile private var surface: Surface,
        @Volatile private var view: PopupView?,
        private val audioOn: Boolean,
        audioUnlockedInitial: Boolean,
        private val ignoreErrors: Boolean,
        private val cacheKeyframes: Boolean,
        private val onFirstFrameCallback: (() -> Unit)? = null,
        private val onStopCallback: ((String?) -> Unit)? = null,
    ) : LiveStreamSink {
        private val lock = Any()
        @Volatile private var video: AnnexBPlayer? = null
        @Volatile private var sound: AacPlayer? = null
        @Volatile private var released = false
        @Volatile private var audioUnlocked = audioUnlockedInitial
        @Volatile private var hasAudio = false
        @Volatile private var hevc = false
        @Volatile private var lastVideoW = 0
        @Volatile private var lastVideoH = 0
        @Volatile private var firstFrameFired = false
        @Volatile private var cachedConfig: List<ByteArray> = emptyList()
        @Volatile private var cachedKeyframe: ByteArray? = null
        @Volatile var started = false
            private set

        override fun onStart(codec: String, width: Int, height: Int, fps: Int, hasAudio: Boolean) {
            synchronized(lock) {
                if (released) return
                started = true
                this.hevc = codec == "h265"
                this.hasAudio = hasAudio
                if (width > 0 && height > 0) {
                    lastVideoW = width
                    lastVideoH = height
                    view?.setVideoSize(width, height)
                }
                video?.release()
                video = createPlayer(surface, initialUnits = emptyList(), fireFirstFrame = !firstFrameFired)
                sound?.release()
                sound = if (audioOn && audioUnlocked && hasAudio) AacPlayer() else null
            }
        }

        fun attachRenderTarget(newSurface: Surface, newView: PopupView) {
            synchronized(lock) {
                if (released) return
                surface = newSurface
                view = newView
                if (lastVideoW > 0 && lastVideoH > 0) {
                    newView.setVideoSize(lastVideoW, lastVideoH)
                }
                val seed = buildList {
                    addAll(cachedConfig)
                    cachedKeyframe?.let(::add)
                }
                video?.release()
                video = createPlayer(newSurface, initialUnits = seed, fireFirstFrame = false)
            }
        }

        fun unlockAudio() {
            synchronized(lock) {
                if (released) return
                audioUnlocked = true
                if (audioOn && hasAudio && sound == null) {
                    sound = AacPlayer()
                }
            }
        }

        private fun createPlayer(
            targetSurface: Surface,
            initialUnits: List<ByteArray>,
            fireFirstFrame: Boolean,
        ): AnnexBPlayer = AnnexBPlayer(
            surface = targetSurface,
            hevc = hevc,
            onVideoSize = { w, h ->
                lastVideoW = w
                lastVideoH = h
                view?.setVideoSize(w, h)
            },
            onFirstFrame = {
                if (fireFirstFrame && !firstFrameFired && !released) {
                    firstFrameFired = true
                    onFirstFrameCallback?.invoke()
                }
            },
            initialUnits = initialUnits,
            onKeyframe = { cfg, frame ->
                if (cacheKeyframes) {
                    cachedConfig = cfg
                    cachedKeyframe = frame
                }
            },
        )

        override fun onVideo(data: ByteArray, offset: Int, length: Int) {
            video?.feed(data, offset, length)
        }

        override fun onAudio(data: ByteArray, offset: Int, length: Int) {
            sound?.feed(data, offset, length)
        }

        override fun onStop(reason: String?) {
            val cb = synchronized(lock) {
                if (released) return
                releaseLocked()
                onStopCallback
            }
            if (cb != null) {
                cb(reason)
            } else if (!ignoreErrors && reason != null) {
                view?.showMessage(reason)
            }
        }

        fun release() {
            synchronized(lock) {
                releaseLocked()
            }
        }

        private fun releaseLocked() {
            released = true
            video?.release()
            video = null
            sound?.release()
            sound = null
        }
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun wakeScreen(app: Context) {
        // Waking the screen also ends the screensaver (Daydream).
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        screenLock?.takeIf { it.isHeld }?.release()
        screenLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "eufytv:popup",
        ).apply { acquire(durationMs + 5_000) }
    }

    private fun labelFor(ctx: Context, e: DoorbellEvent): String {
        val what = when (e.type) {
            EventType.RING -> ctx.getString(R.string.event_ring)
            EventType.MOTION -> ctx.getString(R.string.event_motion)
            EventType.PERSON -> ctx.getString(R.string.event_person)
            EventType.LIVE -> ctx.getString(R.string.event_live)
            EventType.TEST -> ctx.getString(R.string.event_test)
        }
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(e.timeMillis))
        return if (e.type == EventType.TEST) "$what · $time" else "${e.deviceName} · $what · $time"
    }
}
