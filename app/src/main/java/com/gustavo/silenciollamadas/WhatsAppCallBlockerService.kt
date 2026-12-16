package com.gustavo.silenciollamadas

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.UUID

/** Uses only the current notification's own decline action. All callbacks run on the main thread. */
class WhatsAppCallBlockerService : NotificationListenerService() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: RuleStore
    private lateinit var ringer: RingtoneController
    private var listening = false
    private var filtering = false

    // A notification key is reused by WhatsApp. Each occurrence is its own Handler token.
    private class Session(
        val until: Long,
        val source: String,
        val user: UserHandle,
        var caller: WhatsAppCaller,
        var decline: PendingIntent?,
        val firstPostedAt: Long,
        val replacedInPlace: Boolean,
    ) {
        var lastSent: Long? = null
        var sends = 0
        var eventId = ""
        var video = false
    }

    private class RecentCall(
        val packageName: String,
        val user: UserHandle,
        val caller: WhatsAppCaller,
        val until: Long,
    )

    private val calls = mutableMapOf<String, Session>()
    private val recent = mutableMapOf<String, RecentCall>()

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (listening && key != RuleStore.KEY_HISTORY) {
            ringer.settingsChanged()
            reconcileFilter()
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = RuleStore(this)
        ringer = RingtoneController(this, store, readHints = { currentListenerHints }) { mute ->
            requestListenerHints(if (mute) HINT_HOST_DISABLE_CALL_EFFECTS else 0)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (listening) return
        listening = true
        rebindHandler.removeCallbacksAndMessages(null)
        store.registerChangeListener(settingsListener)
        ringer.settingsChanged()
        setConnected(true)
        reconcileFilter()
    }

    private fun reconcileFilter() {
        val enabled = store.isWhatsAppBlockingActive()
        if (enabled == filtering) return
        filtering = enabled
        if (!enabled) {
            clearCalls()
            return
        }
        // Recover an already ringing call without deleting missed calls from before activation.
        val active = runCatching { activeNotifications }.getOrNull().orEmpty()
        for (sbn in active) {
            if (CallNotificationClassifier.isSupportedPackage(sbn.packageName)) {
                handle(sbn, initialScan = true)
            }
        }
    }

    override fun onListenerDisconnected() {
        stopTracking(connected = false)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        stopTracking(connected = true)
        super.onDestroy()
    }

    private fun stopTracking(connected: Boolean) {
        if (!listening) return
        listening = false
        filtering = false
        store.unregisterChangeListener(settingsListener)
        clearCalls()
        ringer.close(connected)
        setConnected(false)
        scheduleRebind(applicationContext)
    }

    private fun clearCalls() {
        handler.removeCallbacksAndMessages(null)
        calls.clear()
        recent.clear()
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) {
        if (listening) ringer.expireIfDue()
    }

    override fun onListenerHintsChanged(hints: Int) {
        if (listening) ringer.onHintsChanged(hints)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!listening) return
        ringer.expireIfDue()
        if (!CallNotificationClassifier.isSupportedPackage(sbn.packageName)) return
        if (filtering && store.isWhatsAppBlockingActive()) handle(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (!listening) return
        ringer.expireIfDue()
        val session = calls[sbn.key] ?: return
        // A delayed removal belonging to the previous caller must not end its replacement.
        if (sbn.postTime < session.firstPostedAt) return
        if (session.replacedInPlace && sbn.postTime == session.firstPostedAt) {
            // The old and new posts can share a wall-clock millisecond. Only in this
            // ambiguous case ask Android whether the replacement is still present.
            val stillPresent = runCatching {
                getActiveNotifications(arrayOf(sbn.key))?.any { it.key == sbn.key }
            }.getOrNull()
            if (stillPresent == true) return
        }
        finishCall(sbn.key, remember = true)
    }

    private fun handle(sbn: StatusBarNotification, initialScan: Boolean = false) {
        val n = sbn.notification ?: return
        // Use the same checks for posts, initial connection and timer retries.
        val kind = try {
            classify(sbn.packageName, n)
        } catch (_: RuntimeException) {
            // Unreadable extras are never grounds for sending an action.
            CallNotificationKind.Other
        }
        when (kind) {
            is CallNotificationKind.IncomingCall -> incoming(sbn, n, kind)
            CallNotificationKind.MissedCall -> {
                if (initialScan) return
                finishCall(sbn.key, remember = true)
                removeRelatedMissedCall(sbn, n)
            }
            CallNotificationKind.ActiveCall, CallNotificationKind.Other -> finishCall(sbn.key, remember = false)
        }
    }

    private fun incoming(sbn: StatusBarNotification, n: Notification, kind: CallNotificationKind.IncomingCall) {
        val now = SystemClock.elapsedRealtime()
        val key = sbn.key
        val current = calls[key]
        if (current == null) ringer.setCallDeadline(now + RingtoneController.MAX_RING_MS)
        val intent = declineAction(n, kind.declineActionIndex)
        val caller = WhatsAppCaller.from(n)

        // WhatsApp can replace an active notification in place. Require two independent
        // signals before resetting the retry budget. A late button alone is an update.
        val replacing = current != null && intent != null && intent != current.decline &&
            current.caller.differsFrom(caller)
        if (replacing) {
            if (sbn.postTime < current.firstPostedAt) return
            handler.removeCallbacksAndMessages(current)
            ringer.setCallDeadline(now + RingtoneController.MAX_RING_MS)
        }
        val previous = if (replacing) null else current
        if (previous != null && now >= previous.until) return
        val session = previous ?: Session(
            now + RingtoneController.MAX_RING_MS, sbn.packageName, sbn.user, caller, intent, sbn.postTime, replacing,
        ).also {
            calls[key] = it
            recent.remove(key)
        }

        val initialSend = session.sends == 0
        val last = session.lastSent
        if (intent != null && session.sends < MAX_SENDS && (last == null || now - last >= MIN_SEND_INTERVAL_MS)) {
            if (sendDecline(intent)) {
                session.decline = intent
                session.lastSent = now
                session.sends++
            }
        }
        val justSent = initialSend && session.sends > 0
        if (previous == null || justSent) scheduleChecks(key, session, now)

        if (previous == null) {
            session.video = kind.isVideo
            session.eventId = UUID.randomUUID().toString()
            store.enqueueBlockedCall(
                number = "", reason = session.reason(), label = session.caller.label, eventId = session.eventId,
                timestamp = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis(),
            )
        } else {
            val oldLabel = session.caller.label
            session.caller = session.caller.completedBy(caller)
            if (justSent || session.caller.label != oldLabel || (kind.isVideo && !session.video)) {
                session.video = session.video || kind.isVideo
                store.updateWhatsAppEvent(session.eventId, session.reason(), session.caller.label)
            }
        }
    }

    private fun scheduleChecks(key: String, session: Session, now: Long) {
        // While there is no button, check for it. Once a first send succeeds, anchor the
        // three retries to that send. Nothing extends the original session's deadline.
        handler.removeCallbacksAndMessages(session)
        val remaining = session.until - now
        for (delay in RETRY_DELAYS_MS) {
            if (delay < remaining) handler.postDelayed({ recheck(key, session) }, session, delay)
        }
        handler.postDelayed({ recheck(key, session) }, session, remaining)
    }

    private fun Session.reason() = when {
        sends == 0 && video -> DecisionReason.WHATSAPP_VIDEO_DETECTED
        sends == 0 -> DecisionReason.WHATSAPP_VOICE_DETECTED
        video -> DecisionReason.WHATSAPP_VIDEO
        else -> DecisionReason.WHATSAPP_VOICE
    }

    private fun recheck(key: String, session: Session) {
        if (!listening || calls[key] !== session || !store.isWhatsAppBlockingActive()) return
        ringer.expireIfDue()
        val active = runCatching { getActiveNotifications(arrayOf(key)) }.getOrNull() ?: return
        val sbn = active.firstOrNull { it.key == key }
        // The final check only retires a stale key if removal was lost after the last retry.
        // A notification that is still present cannot restart its own 75-second budget.
        val withinDeadline = SystemClock.elapsedRealtime() < session.until
        if (sbn == null) finishCall(key, remember = withinDeadline) else if (withinDeadline) handle(sbn)
    }

    private fun finishCall(key: String, remember: Boolean) {
        val session = calls.remove(key) ?: return
        handler.removeCallbacksAndMessages(session)
        val now = SystemClock.elapsedRealtime()
        val next = calls.values.maxOfOrNull { it.until } ?: 0L
        ringer.setCallDeadline(next, tail = next <= now && session.until > now)
        if (remember) {
            val call = RecentCall(session.source, session.user, session.caller, now + MISSED_WINDOW_MS)
            recent[key] = call
            handler.postDelayed({ if (recent[key] === call) recent.remove(key) }, MISSED_WINDOW_MS)
        }
    }

    private fun removeRelatedMissedCall(sbn: StatusBarNotification, n: Notification) {
        if ((recent.isEmpty() && calls.isEmpty()) || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val now = SystemClock.elapsedRealtime()
        val caller = WhatsAppCaller.from(n)
        // Some clients publish the missed notice just before removing the incoming one.
        // Require exactly one candidate. A locked chat's generic title proves nothing.
        val recentMatches = recent.values.count { call ->
            call.until > now && call.packageName == sbn.packageName && call.user == sbn.user &&
                call.caller.matchesMissed(caller)
        }
        val activeMatches = calls.values.count { call ->
            call.until > now && call.source == sbn.packageName && call.user == sbn.user &&
                call.caller.matchesMissed(caller)
        }
        if (recentMatches + activeMatches == 1) runCatching { cancelNotification(sbn.key) }
    }

    private fun declineAction(notification: Notification, index: Int): PendingIntent? {
        if (index == CallNotificationClassifier.NO_DECLINE_AVAILABLE) return null
        return try {
            val extras = notification.extras ?: Bundle.EMPTY
            val intent = when {
                index == CallNotificationClassifier.DECLINE_VIA_CALL_STYLE -> extras.pendingIntent(EXTRA_DECLINE_INTENT)
                index >= 0 -> notification.actions?.getOrNull(index)?.actionIntent
                else -> null
            } ?: return null
            if (intent == extras.pendingIntent(EXTRA_ANSWER_INTENT) ||
                intent == extras.pendingIntent(EXTRA_HANG_UP_INTENT) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && intent.isActivity)
            ) return null
            if (index >= 0 && notification.actions?.any { it !== notification.actions[index] && it.actionIntent == intent } == true) {
                return null
            }
            intent
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun sendDecline(intent: PendingIntent): Boolean = try {
        intent.send()
        true
    } catch (_: PendingIntent.CanceledException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun classify(pkg: String, n: Notification): CallNotificationKind {
        val extras = n.extras ?: Bundle.EMPTY
        if (n.category == Notification.CATEGORY_MESSAGE || n.category == Notification.CATEGORY_SOCIAL ||
            extras.getString(Notification.EXTRA_TEMPLATE) == MESSAGING_STYLE_TEMPLATE
        ) return CallNotificationKind.Other

        val type = if (extras.containsKey(EXTRA_CALL_TYPE)) extras.getInt(EXTRA_CALL_TYPE) else null
        val decline = extras.pendingIntent(EXTRA_DECLINE_INTENT) != null
        val hangUp = extras.pendingIntent(EXTRA_HANG_UP_INTENT) != null
        val answer = extras.pendingIntent(EXTRA_ANSWER_INTENT) != null
        if (!CallNotificationClassifier.mayBeCall(
                pkg, n.category, n.channelId, n.group, false, type, decline, hangUp, answer,
            )
        ) return CallNotificationKind.Other

        val classic = !decline && !hangUp && type != CallNotificationClassifier.CALL_TYPE_ONGOING &&
            type != CallNotificationClassifier.CALL_TYPE_SCREENING
        val snapshot = CallNotificationSnapshot(
            packageName = pkg, category = n.category, channelId = n.channelId, groupKey = n.group,
            isOngoing = n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0,
            hasFullScreenIntent = n.fullScreenIntent != null,
            usesChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false),
            isMessagingStyle = false, callType = type, hasDeclineIntent = decline,
            hasAnswerIntent = answer, hasHangUpIntent = hangUp,
            isVideoExtra = extras.getBoolean(EXTRA_CALL_IS_VIDEO, false),
            title = null,
            text = if (classic && type == null) extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() else null,
            actionTitles = if (classic) n.actions?.map { it.title?.toString().orEmpty() }.orEmpty() else emptyList(),
        )
        return CallNotificationClassifier.classify(snapshot)
    }

    private fun Bundle.pendingIntent(key: String): PendingIntent? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            getParcelable(key, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelable<android.os.Parcelable>(key) as? PendingIntent
        }
    } catch (_: RuntimeException) {
        null
    }

    companion object {
        private const val EXTRA_CALL_TYPE = "android.callType"
        private const val EXTRA_CALL_IS_VIDEO = "android.callIsVideo"
        private const val EXTRA_DECLINE_INTENT = "android.declineIntent"
        private const val EXTRA_ANSWER_INTENT = "android.answerIntent"
        private const val EXTRA_HANG_UP_INTENT = "android.hangUpIntent"
        private const val MESSAGING_STYLE_TEMPLATE = "android.app.Notification\$MessagingStyle"
        private const val MIN_SEND_INTERVAL_MS = 1_500L
        private const val MAX_SENDS = 4
        private val RETRY_DELAYS_MS = longArrayOf(1_500L, 4_000L, 8_000L)
        private const val MISSED_WINDOW_MS = 15_000L

        private val rebindHandler = Handler(Looper.getMainLooper())
        private var nextRebindAt = 0L

        // Let Android reconnect on its own first. Never loop, re-enable revoked access,
        // or keep the old service alive while waiting.
        private fun scheduleRebind(context: Context) {
            val now = SystemClock.elapsedRealtime()
            if (now < nextRebindAt) return
            rebindHandler.removeCallbacksAndMessages(null)
            rebindHandler.postDelayed({
                if (connected) return@postDelayed
                val component = componentName(context)
                runCatching {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    if (manager?.isNotificationListenerAccessGranted(component) != true) return@runCatching
                    val settings = RuleStore(context)
                    if (settings.isWhatsAppBlockingActive() || settings.isQuietWithMusicActive()) {
                        nextRebindAt = SystemClock.elapsedRealtime() + 60_000L
                        requestRebind(component)
                    }
                }
            }, 1_500L)
        }

        @Volatile
        var connected: Boolean = false
            private set

        private val observers = mutableSetOf<() -> Unit>()
        fun addConnectionListener(listener: () -> Unit) { observers.add(listener) }
        fun removeConnectionListener(listener: () -> Unit) { observers.remove(listener) }

        private fun setConnected(value: Boolean) {
            if (connected == value) return
            connected = value
            observers.toList().forEach { it() }
        }

        fun componentName(context: Context) = ComponentName(context, WhatsAppCallBlockerService::class.java)
    }
}
