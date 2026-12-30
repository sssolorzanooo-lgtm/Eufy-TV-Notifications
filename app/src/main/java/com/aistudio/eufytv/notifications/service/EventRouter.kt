package com.aistudio.eufytv.notifications.service

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.aistudio.eufytv.notifications.eufy.DoorbellEvent
import com.aistudio.eufytv.notifications.eufy.EventType
import com.aistudio.eufytv.notifications.popup.PopupController
import com.aistudio.eufytv.notifications.settings.Settings

/** Applies the user's settings to each event and decides whether to show the pop-up. */
class EventRouter(private val context: Context) {
    private val lastShown = mutableMapOf<String, Long>()

    fun onEvent(event: DoorbellEvent) {
        val settings = Settings(context)
        val reason = rejectReason(event, settings)
        if (reason != null) {
            Log.i(TAG, "Ignoring ${event.type} from ${event.deviceName}: $reason")
            return
        }
        val isMotionOrPerson = event.type == EventType.MOTION || event.type == EventType.PERSON
        if (settings.followMotion && isMotionOrPerson) {
            lastShown[event.deviceSerial] = event.timeMillis
            PopupController.followMotionEvent(context, event)
            return
        }
        // Events while the pop-up is already up for the same camera keep it open
        // and upgrade its tracked tier (e.g., MOTION -> PERSON) without restarting video.
        if (PopupController.isShowing(event.deviceSerial)) {
            val active = PopupController.currentEvent
            if (active != null &&
                active.type in setOf(EventType.MOTION, EventType.PERSON) &&
                eventTier(event.type) > eventTier(active.type)
            ) {
                PopupController.updateCurrentEvent(event)
                PopupController.extend()
            } else if (event.type == EventType.RING || settings.extendOnMotion) {
                PopupController.extend()
            }
            return
        }
        // Motion/person events for a camera already silently connecting upgrade tier without restarting.
        if (event.type != EventType.RING && PopupController.isPending(event.deviceSerial)) {
            val pending = PopupController.pendingEvent
            if (pending != null && eventTier(event.type) > eventTier(pending.type)) {
                PopupController.updatePendingEvent(event)
            }
            return
        }
        lastShown[event.deviceSerial] = event.timeMillis
        PopupController.show(context, event)
    }

    private fun rejectReason(event: DoorbellEvent, s: Settings): String? {
        if (event.type == EventType.TEST || event.type == EventType.LIVE) return null
        if (!s.isWatched(event.deviceSerial)) return "camera not chosen for pop-ups"
        when (event.type) {
            EventType.RING -> if (!s.triggerRing) return "rings turned off"
            EventType.MOTION -> if (!s.triggerMotion) return "motion turned off"
            EventType.PERSON -> if (!s.triggerPerson) return "person detection turned off"
            EventType.TEST, EventType.LIVE -> Unit
        }
        if (s.isQuietNow() && !(event.type == EventType.RING && s.quietAllowsRings)) return "quiet hours"
        if (s.showWhen == Settings.ShowWhen.IDLE_ONLY && isPlayingMedia()) return "something is playing"
        // Rings always bypass snooze; motion/person pause for all cameras after a manual dismiss.
        if (event.type != EventType.RING && isSnoozed()) return "motion snoozed after dismiss"

        val active = PopupController.currentEvent
        val pending = PopupController.pendingEvent
        val isMotionOrPerson = event.type == EventType.MOTION || event.type == EventType.PERSON
        val followActive = s.followMotion && isMotionOrPerson

        if (followActive) {
            if (active?.type == EventType.RING) return "ring is currently active"
        } else if (event.type != EventType.RING) {
            // Check against active pop-up (if another camera is showing).
            if (active != null && !PopupController.isShowing(event.deviceSerial)) {
                val block = priorityBlockReason(event, active, s, label = "active")
                if (block != null) return block
            }
            // Check against any pending silent connect (if another camera is connecting).
            if (pending != null && !PopupController.isPending(event.deviceSerial)) {
                val block = priorityBlockReason(event, pending, s, label = "connecting")
                if (block != null) return block
            }
        }
        val last = lastShown[event.deviceSerial]
        val skipCooldownForFollow = followActive &&
            (PopupController.isActive || PopupController.hasPending || PopupController.hasQueued)
        if (!skipCooldownForFollow &&
            event.type != EventType.RING && last != null &&
            event.timeMillis - last < s.cooldownSeconds * 1000L &&
            !PopupController.isShowing(event.deviceSerial) &&
            !PopupController.isPending(event.deviceSerial)
        ) return "cooldown"
        return null
    }

    private fun priorityBlockReason(
        incoming: DoorbellEvent,
        other: DoorbellEvent,
        s: Settings,
        label: String,
    ): String? {
        if (other.type == EventType.RING) return "ring is currently $label"
        val activePriority = s.effectivePriorityOrder()
        if (!s.priorityOrderEnabled || activePriority.size < 2) {
            return "another camera is $label"
        }
        if (other.type !in setOf(EventType.MOTION, EventType.PERSON)) {
            return "another camera is $label"
        }
        val incomingTier = eventTier(incoming.type)
        val otherTier = eventTier(other.type)
        if (incomingTier < otherTier) {
            return "lower event priority than $label camera"
        }
        if (incomingTier == otherTier) {
            val incomingRank = activePriority.indexOf(incoming.deviceSerial).let { if (it >= 0) it else Int.MAX_VALUE }
            val otherRank = activePriority.indexOf(other.deviceSerial).let { if (it >= 0) it else Int.MAX_VALUE }
            if (incomingRank >= otherRank) {
                return "lower or equal priority than $label camera"
            }
        }
        return null
    }

    private fun isPlayingMedia(): Boolean =
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive

    companion object {
        private const val TAG = "EventRouter"

        /** Runtime-only expiry timestamp (epoch ms) for post-dismiss motion/person snooze. */
        @Volatile
        private var snoozedUntilMs = 0L

        fun snooze(minutes: Int, now: Long = System.currentTimeMillis()) {
            val clamped = minutes.coerceIn(1, 60)
            snoozedUntilMs = now + clamped * 60_000L
        }

        fun clearSnooze() {
            snoozedUntilMs = 0L
        }

        fun isSnoozed(now: Long = System.currentTimeMillis()): Boolean =
            snoozedUntilMs > now

        fun snoozeRemainingMinutes(now: Long = System.currentTimeMillis()): Int {
            val remainingMs = snoozedUntilMs - now
            if (remainingMs <= 0L) return 0
            return ((remainingMs + 59_999L) / 60_000L).toInt()
        }

        fun eventTier(type: EventType): Int = when (type) {
            EventType.RING -> 3
            EventType.PERSON -> 2
            EventType.MOTION -> 1
            EventType.TEST, EventType.LIVE -> 0
        }
    }
}
