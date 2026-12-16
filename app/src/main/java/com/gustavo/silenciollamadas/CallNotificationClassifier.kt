package com.gustavo.silenciollamadas

import java.text.Normalizer
import java.util.Locale

/**
 * Framework-free view of a posted notification. Keeping Android types out of the decision logic
 * makes every rule below verifiable with plain JUnit tests.
 */
data class CallNotificationSnapshot(
    val packageName: String,
    val category: String?,
    val channelId: String?,
    /** Notification group; WhatsApp files missed calls under "wa_missed_call_notifications". */
    val groupKey: String?,
    val isOngoing: Boolean,
    val hasFullScreenIntent: Boolean,
    val usesChronometer: Boolean,
    val isMessagingStyle: Boolean,
    /** `android.callType` from Notification.CallStyle, or null when the extra is absent. */
    val callType: Int?,
    val hasDeclineIntent: Boolean,
    val hasAnswerIntent: Boolean,
    val hasHangUpIntent: Boolean,
    val isVideoExtra: Boolean,
    val title: String?,
    val text: String?,
    val actionTitles: List<String>,
)

sealed interface CallNotificationKind {
    /**
     * A call that is ringing right now. [declineActionIndex] is [DECLINE_VIA_CALL_STYLE] when the
     * CallStyle decline intent must be sent, an index into the notification actions for classic
     * notifications, or [NO_DECLINE_AVAILABLE] when the call can only be silenced.
     */
    data class IncomingCall(val declineActionIndex: Int, val isVideo: Boolean) : CallNotificationKind

    /** The user's own outgoing call or a call already in progress: never touched. */
    data object ActiveCall : CallNotificationKind

    /** Missed, declined or silenced call left behind by the calling app. */
    data object MissedCall : CallNotificationKind

    data object Other : CallNotificationKind
}

object CallNotificationClassifier {
    const val DECLINE_VIA_CALL_STYLE = -1
    const val NO_DECLINE_AVAILABLE = -2

    /** WhatsApp and WhatsApp Business. */
    val SUPPORTED_PACKAGES: Set<String> = setOf("com.whatsapp", "com.whatsapp.w4b")

    // Values of Notification.EXTRA_CALL_TYPE (API 31). Literals keep minSdk 29 builds lint-clean.
    const val CALL_TYPE_INCOMING = 1
    const val CALL_TYPE_ONGOING = 2
    const val CALL_TYPE_SCREENING = 3

    private const val CATEGORY_CALL = "call"
    private const val CATEGORY_MISSED_CALL = "missed_call"

    // Only complete, unambiguous labels can trigger an action. Matching "decline" inside
    // a longer sentence can choose a combined action such as "decline and answer".
    private val DECLINE_LABELS = setOf(
        "rechazar", "decline", "reject", "declinar", "recusar", "rejeitar", "refuser",
        "ablehnen", "rifiuta", "rifiutare", "rechazar llamada", "rechazar la llamada",
        "decline call", "reject call", "recusar chamada", "rejeitar chamada",
        "refuser l'appel", "anruf ablehnen", "rifiuta chiamata",
    )
    private val IGNORE_LABELS = setOf("ignorar", "ignore", "ignorer", "ignorieren", "ignora")
    private val ANSWER_WORDS = listOf(
        "contestar", "responder", "aceptar", "atender", "answer", "accept", "pick up",
        "repondre", "accepter", "annehmen", "rispondi", "accetta",
        // Group-call invitations: joining would connect the call too.
        "unirse", "unirme", "join", "entrar", "participar",
    )
    private val HANG_UP_WORDS = listOf(
        "colgar", "finalizar", "terminar", "cortar", "hang up", "end call", "end",
        "desligar", "encerrar", "raccrocher", "auflegen", "beenden", "riaggancia", "chiudi",
    )
    private val INCOMING_WORDS = listOf(
        "entrante", "incoming", "recebida", "entrant", "eingehend", "eingehender",
        "eingehende", "eingehendes", "in arrivo",
    )
    private val ACTIVE_WORDS = listOf(
        "en curso", "ongoing", "in progress", "conectando", "connecting", "em andamento",
        "en cours", "laufend", "laufender", "in corso",
    )
    // "Calling" can also occur in "Someone is calling you". Prefer the buttons in that case.
    private val DIALING_WORDS = listOf("llamando", "calling", "sonando", "ringing", "chamando")
    private val MISSED_WORDS = listOf(
        "perdida", "perdidas", "missed", "manque", "manquee", "manques", "manquees",
        "verpasst", "verpasster", "verpasste", "persa", "perse",
        "silenciada", "silenciadas", "silenced",
    )
    private val VIDEO_WORDS = listOf(
        "video", "videollamada", "videochamada", "videoanruf", "videochiamata", "videocall",
    )

    fun isSupportedPackage(packageName: String): Boolean = packageName in SUPPORTED_PACKAGES

    /** Metadata only. Apply this before reading any text, including during retries. */
    fun mayBeCall(
        packageName: String,
        category: String?,
        channelId: String?,
        groupKey: String?,
        isMessagingStyle: Boolean,
        callType: Int?,
        hasDeclineIntent: Boolean,
        hasHangUpIntent: Boolean,
        hasAnswerIntent: Boolean = false,
    ): Boolean {
        if (!isSupportedPackage(packageName) || isMessagingStyle || category == "msg" || category == "social") {
            return false
        }
        return category == CATEGORY_CALL || category == CATEGORY_MISSED_CALL ||
            callType == CALL_TYPE_INCOMING || callType == CALL_TYPE_ONGOING || callType == CALL_TYPE_SCREENING ||
            hasDeclineIntent || hasHangUpIntent || hasAnswerIntent || isMissedGroup(groupKey) ||
            isVoipChannel(channelId) || isMissedChannel(channelId)
    }

    fun classify(n: CallNotificationSnapshot): CallNotificationKind {
        val candidate = mayBeCall(
            n.packageName, n.category, n.channelId, n.groupKey, n.isMessagingStyle,
            n.callType, n.hasDeclineIntent, n.hasHangUpIntent, n.hasAnswerIntent,
        )
        if (!candidate) return CallNotificationKind.Other

        // An update can retain stale incoming fields. Never decline an active call.
        if (n.hasHangUpIntent || n.usesChronometer ||
            n.callType == CALL_TYPE_ONGOING || n.callType == CALL_TYPE_SCREENING
        ) {
            return CallNotificationKind.ActiveCall
        }
        if (n.category == CATEGORY_MISSED_CALL || isMissedGroup(n.groupKey)) {
            return if (n.isOngoing) CallNotificationKind.Other else CallNotificationKind.MissedCall
        }
        // A missed-call channel never authorizes button presses.
        if (isMissedChannel(n.channelId)) {
            return if (!n.isOngoing && matchesAny(normalize(n.text), MISSED_WORDS)) {
                CallNotificationKind.MissedCall
            } else {
                CallNotificationKind.Other
            }
        }
        // CallStyle needs no localized strings. The title is the caller's name, not a call type.
        if (n.hasDeclineIntent) {
            return CallNotificationKind.IncomingCall(DECLINE_VIA_CALL_STYLE, n.isVideoExtra)
        }

        // Legacy notifications and CallStyle with a missing decline intent.
        val titles = n.actionTitles.map(::normalize)
        if (titles.any { matchesAny(it, HANG_UP_WORDS) }) return CallNotificationKind.ActiveCall
        val declineIndex = findNormalizedDeclineAction(titles)
        if (n.callType == CALL_TYPE_INCOMING) {
            return CallNotificationKind.IncomingCall(declineIndex, n.isVideoExtra)
        }

        val text = normalize(n.text)
        if (matchesAny(text, ACTIVE_WORDS)) return CallNotificationKind.ActiveCall
        if (!n.isOngoing && matchesAny(text, MISSED_WORDS)) return CallNotificationKind.MissedCall
        val incoming = n.hasAnswerIntent || declineIndex >= 0 || titles.any { matchesAny(it, ANSWER_WORDS) }
        if (!incoming && matchesAny(text, DIALING_WORDS)) return CallNotificationKind.ActiveCall
        if (incoming || n.hasFullScreenIntent || matchesAny(text, INCOMING_WORDS)) {
            return CallNotificationKind.IncomingCall(declineIndex, n.isVideoExtra || matchesAny(text, VIDEO_WORDS))
        }
        return CallNotificationKind.Other
    }

    fun findDeclineAction(actionTitles: List<String>): Int = findNormalizedDeclineAction(actionTitles.map(::normalize))

    private fun findNormalizedDeclineAction(titles: List<String>): Int {
        var ignoreIndex = NO_DECLINE_AVAILABLE
        for ((index, title) in titles.withIndex()) {
            if (title in DECLINE_LABELS) return index
            if (ignoreIndex == NO_DECLINE_AVAILABLE && title in IGNORE_LABELS) ignoreIndex = index
        }
        return ignoreIndex
    }

    internal fun normalize(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        if (value.all { it.code < 128 }) return value.lowercase(Locale.ROOT).trim()
        val decomposed = Normalizer.normalize(value, Normalizer.Form.NFD)
        return decomposed.replace(MARKS, "").lowercase(Locale.ROOT).trim()
    }

    private fun isMissedGroup(groupKey: String?): Boolean =
        groupKey.equals("wa_missed_call_notifications", ignoreCase = true)

    private fun isMissedChannel(channelId: String?): Boolean =
        channelId?.startsWith("missed_call", ignoreCase = true) == true

    private fun isVoipChannel(channelId: String?): Boolean =
        channelId.equals("voip", ignoreCase = true) || channelId?.startsWith("voip_", ignoreCase = true) == true

    /** Whole-word match so "end" does not match inside "pendiente". */
    private fun matchesAny(normalized: String, words: List<String>): Boolean {
        if (normalized.isEmpty()) return false
        for (word in words) {
            var start = normalized.indexOf(word)
            while (start >= 0) {
                val before = start == 0 || !normalized[start - 1].isLetter()
                val endIndex = start + word.length
                val after = endIndex >= normalized.length || !normalized[endIndex].isLetter()
                if (before && after) return true
                start = normalized.indexOf(word, start + 1)
            }
        }
        return false
    }

    // Accents and direction marks added around localized notification buttons.
    private val MARKS = Regex("[\\p{Mn}\\p{Cf}]+")
}
