package com.gustavo.silenciollamadas

import com.gustavo.silenciollamadas.CallNotificationClassifier.DECLINE_VIA_CALL_STYLE
import com.gustavo.silenciollamadas.CallNotificationClassifier.NO_DECLINE_AVAILABLE
import com.gustavo.silenciollamadas.CallNotificationKind.ActiveCall
import com.gustavo.silenciollamadas.CallNotificationKind.IncomingCall
import com.gustavo.silenciollamadas.CallNotificationKind.MissedCall
import com.gustavo.silenciollamadas.CallNotificationKind.Other
import org.junit.Assert.assertEquals
import org.junit.Test

class CallNotificationClassifierTest {
    @Test
    fun callStyleIncomingVoiceCallIsDeclinedThroughTheDeclineIntent() {
        val kind = classify(
            callType = 1,
            hasDeclineIntent = true,
            hasAnswerIntent = true,
            text = "Llamada de voz entrante",
        )

        assertEquals(IncomingCall(DECLINE_VIA_CALL_STYLE, isVideo = false), kind)
    }

    @Test
    fun callStyleIncomingVideoCallIsDeclinedAndMarkedAsVideo() {
        val kind = classify(
            callType = 1,
            hasDeclineIntent = true,
            hasAnswerIntent = true,
            isVideoExtra = true,
        )

        assertEquals(IncomingCall(DECLINE_VIA_CALL_STYLE, isVideo = true), kind)
    }

    @Test
    fun whatsAppBusinessIsCoveredToo() {
        val kind = classify(packageName = "com.whatsapp.w4b", callType = 1, hasDeclineIntent = true)

        assertEquals(IncomingCall(DECLINE_VIA_CALL_STYLE, isVideo = false), kind)
    }

    @Test
    fun callStyleOngoingCallIsNeverTouched() {
        val kind = classify(callType = 2, hasHangUpIntent = true, usesChronometer = true)

        assertEquals(ActiveCall, kind)
    }

    @Test
    fun callStyleOutgoingCallIsNeverTouched() {
        val kind = classify(callType = 2, hasHangUpIntent = true, text = "Llamando…")

        assertEquals(ActiveCall, kind)
    }

    @Test
    fun hangUpIntentWithoutCallTypeIsTreatedAsActiveCall() {
        val kind = classify(callType = null, hasHangUpIntent = true)

        assertEquals(ActiveCall, kind)
    }

    @Test
    fun declineIntentWithoutCallTypeIsStillAnIncomingCall() {
        val kind = classify(callType = null, hasDeclineIntent = true, hasAnswerIntent = true)

        assertEquals(IncomingCall(DECLINE_VIA_CALL_STYLE, isVideo = false), kind)
    }

    @Test
    fun classicSpanishIncomingCallPressesRechazar() {
        val kind = classify(
            text = "Llamada de voz entrante",
            actions = listOf("Rechazar", "Contestar"),
            hasFullScreenIntent = true,
        )

        assertEquals(IncomingCall(0, isVideo = false), kind)
    }

    @Test
    fun classicEnglishIncomingVideoCallPressesDecline() {
        val kind = classify(
            text = "Incoming video call",
            actions = listOf("Decline", "Answer"),
        )

        assertEquals(IncomingCall(0, isVideo = true), kind)
    }

    @Test
    fun declineIsFoundByTitleEvenWhenAnswerComesFirst() {
        val kind = classify(
            text = "Videollamada entrante",
            actions = listOf("Contestar", "RECHAZAR"),
        )

        assertEquals(IncomingCall(1, isVideo = true), kind)
    }

    @Test
    fun strongerDeclineWordWinsOverIgnore() {
        assertEquals(1, CallNotificationClassifier.findDeclineAction(listOf("Ignorar", "Rechazar", "Contestar")))
    }

    @Test
    fun answerOrHangUpButtonsAreNeverChosenAsDecline() {
        assertEquals(
            NO_DECLINE_AVAILABLE,
            CallNotificationClassifier.findDeclineAction(listOf("Contestar", "Responder", "Colgar", "Answer", "Hang up")),
        )
        assertEquals(
            NO_DECLINE_AVAILABLE,
            CallNotificationClassifier.findDeclineAction(listOf("Rechazar y contestar")),
        )
    }

    @Test
    fun groupCallInvitationIsIgnoredNeverJoined() {
        val kind = classify(text = "Llamada grupal", actions = listOf("Unirse", "Ignorar"))

        assertEquals(IncomingCall(1, isVideo = false), kind)
        assertEquals(NO_DECLINE_AVAILABLE, CallNotificationClassifier.findDeclineAction(listOf("Unirse", "Join")))
    }

    @Test
    fun groupInvitationOrJoinRequestIsNeverMistakenForACall() {
        // Same "Aceptar / Rechazar" pair as a call, but not a call notification.
        val invite = classify(
            category = "social",
            channelId = "group_chat_defaults_5",
            isOngoing = false,
            title = "Grupo Familia",
            text = "Juan quiere unirse al grupo",
            actions = listOf("Rechazar", "Aceptar"),
        )
        val uncategorised = classify(
            category = null,
            channelId = "other_notifications_2",
            isOngoing = false,
            hasFullScreenIntent = true,
            actions = listOf("Rechazar", "Aceptar"),
        )

        assertEquals(Other, invite)
        assertEquals(Other, uncategorised)
    }

    @Test
    fun callOnTheVoipChannelWithoutCategoryIsStillDeclined() {
        val kind = classify(category = null, channelId = "voip_notification_12", actions = listOf("Rechazar", "Contestar"))

        assertEquals(IncomingCall(0, isVideo = false), kind)
    }

    @Test
    fun classicOutgoingCallWithColgarIsNeverTouched() {
        val kind = classify(text = "Llamando…", actions = listOf("Colgar"))

        assertEquals(ActiveCall, kind)
    }

    @Test
    fun classicOngoingCallWithChronometerIsNeverTouched() {
        val kind = classify(text = "Llamada de voz en curso", actions = listOf("Silenciar", "Altavoz"), usesChronometer = true)

        assertEquals(ActiveCall, kind)
    }

    @Test
    fun ringingCallWithoutButtonsIsDetectedWithoutADeclineAction() {
        val kind = classify(text = "Llamada de voz entrante", hasFullScreenIntent = true)

        assertEquals(IncomingCall(NO_DECLINE_AVAILABLE, isVideo = false), kind)
    }

    @Test
    fun missedCallCategoryIsCleanedUp() {
        val kind = classify(category = "missed_call", isOngoing = false, text = "Llamada de voz perdida")

        assertEquals(MissedCall, kind)
    }

    @Test
    fun missedCallWithoutCategoryOnCallChannelIsCleanedUp() {
        val kind = classify(
            category = null,
            channelId = "missed_calls_3",
            isOngoing = false,
            text = "2 llamadas perdidas",
        )

        assertEquals(MissedCall, kind)
    }

    @Test
    fun whatsAppMissedCallGroupIsCleanedUpInAnyLanguage() {
        // As built by WhatsApp: category "call", group "wa_missed_call_notifications".
        val kind = classify(
            category = "call",
            isOngoing = false,
            groupKey = "wa_missed_call_notifications",
            title = "Juan Pérez",
            text = "Пропущенный аудиозвонок",
            actions = listOf("Llamar", "Enviar mensaje"),
        )

        assertEquals(MissedCall, kind)
    }

    @Test
    fun whatsAppMissedCallWithCallBackButtonsIsCleanedUp() {
        val kind = classify(
            category = "call",
            isOngoing = false,
            text = "Llamada de voz perdida a las 18:32",
            actions = listOf("Llamar", "Enviar mensaje"),
        )

        assertEquals(MissedCall, kind)
    }

    @Test
    fun silencedUnknownCallerNoticeIsCleanedUp() {
        val kind = classify(category = "call", isOngoing = false, text = "Llamada silenciada de un número desconocido")

        assertEquals(MissedCall, kind)
    }

    @Test
    fun chatMessageMentioningAMissedCallIsNotTouched() {
        val kind = classify(
            category = "msg",
            channelId = "individual_chat_defaults_3",
            isOngoing = false,
            isMessagingStyle = true,
            text = "Te dejé una llamada perdida, llámame",
        )

        assertEquals(Other, kind)
    }

    @Test
    fun chatMessageOnAnUnknownChannelIsNotTouched() {
        val kind = classify(category = null, channelId = "group_chat_defaults_5", isOngoing = false, text = "Perdida la llave")

        assertEquals(Other, kind)
    }

    @Test
    fun otherAppsAreIgnoredEvenWithCallStyle() {
        val kind = classify(packageName = "org.telegram.messenger", callType = 1, hasDeclineIntent = true)

        assertEquals(Other, kind)
    }

    @Test
    fun wordMatchingDoesNotConfuseSubstrings() {
        // "end" must not match inside "pendiente".
        val kind = classify(text = "Videollamada entrante pendiente", actions = listOf("Rechazar", "Contestar"))

        assertEquals(IncomingCall(0, isVideo = true), kind)
    }

    @Test
    fun metadataFilterExcludesChatsAndSocialNotificationsBeforeReadingText() {
        fun passes(category: String?, channel: String?, messaging: Boolean = false) =
            CallNotificationClassifier.mayBeCall(
                packageName = "com.whatsapp",
                category = category,
                channelId = channel,
                groupKey = null,
                isMessagingStyle = messaging,
                callType = null,
                hasDeclineIntent = false,
                hasHangUpIntent = false,
            )

        assertEquals(false, passes("msg", "voip_notification_11"))
        assertEquals(false, passes("social", "voip_notification_11"))
        assertEquals(false, passes("call", "voip_notification_11", messaging = true))
        assertEquals(false, passes(null, "group_chat_defaults_5"))
        assertEquals(false, passes(null, "other_notifications_2"))
        assertEquals(false, passes(null, "recall_reminders"))
        assertEquals(true, passes("call", null))
        assertEquals(true, passes("missed_call", null))
        assertEquals(true, passes(null, "voip_notification_12"))
        assertEquals(true, passes(null, "missed_calls_3"))
    }

    @Test
    fun messageAndSocialMetadataOverrideConflictingCallHints() {
        assertEquals(Other, classify(category = "msg", callType = 1, hasDeclineIntent = true))
        assertEquals(Other, classify(isMessagingStyle = true, callType = 1, hasDeclineIntent = true))
        assertEquals(Other, classify(category = "social", actions = listOf("Rechazar", "Aceptar")))
    }

    @Test
    fun nameIsNeverUsedToInferCallTypeOrStatus() {
        assertEquals(
            IncomingCall(DECLINE_VIA_CALL_STYLE, isVideo = false),
            classify(title = "Video Club", callType = 1, hasDeclineIntent = true),
        )
        assertEquals(
            IncomingCall(0, isVideo = false),
            classify(title = "Vídeo Club", text = "Llamada de voz entrante", actions = listOf("Rechazar")),
        )
        assertEquals(Other, classify(title = "Llamada perdida", isOngoing = false))
        assertEquals(Other, classify(title = "Entrante"))
    }

    @Test
    fun activeCallSignalsOverrideStaleDeclineIntentsAndButtons() {
        assertEquals(ActiveCall, classify(callType = 1, hasDeclineIntent = true, hasHangUpIntent = true))
        assertEquals(ActiveCall, classify(callType = 3, hasDeclineIntent = true))
        assertEquals(ActiveCall, classify(callType = 1, usesChronometer = true, hasDeclineIntent = true))
        assertEquals(ActiveCall, classify(usesChronometer = true, actions = listOf("Ignorar", "Contestar")))
        assertEquals(ActiveCall, classify(category = null, actions = listOf("Colgar", "Rechazar")))
        assertEquals(ActiveCall, classify(text = "Call in progress", actions = listOf("Ignore")))
    }

    @Test
    fun missingDeclineIntentUsesOnlySafeFallbacks() {
        assertEquals(
            IncomingCall(1, isVideo = true),
            classify(callType = 1, isVideoExtra = true, actions = listOf("Answer", "Decline")),
        )
        assertEquals(
            IncomingCall(NO_DECLINE_AVAILABLE, isVideo = false),
            classify(category = null, channelId = null, hasAnswerIntent = true),
        )
        assertEquals(
            IncomingCall(NO_DECLINE_AVAILABLE, isVideo = false),
            classify(callType = 1, actions = listOf("Rechazar y silenciar")),
        )
    }

    @Test
    fun compoundAndUnrecognisedActionsAreNeverSent() {
        val dangerous = listOf(
            "Rechazar y silenciar", "Reject & mute", "Decline and switch", "Ignore and join",
            "Rechazar / Contestar", "Decline all", "Do not decline", "¡No rechazar!", "Rechazar y atender",
        )
        assertEquals(NO_DECLINE_AVAILABLE, CallNotificationClassifier.findDeclineAction(dangerous))
    }

    @Test
    fun localizedDeclinesMatchAfterCaseAccentAndDirectionNormalization() {
        for (decline in listOf("  RECHAZAR LLAMADA ", "\u200fDecline\u200e", "Recusar", "Refuser", "Ablehnen", "Rifiuta")) {
            assertEquals(decline, 1, CallNotificationClassifier.findDeclineAction(listOf("Ignorar", decline)))
        }
        assertEquals(
            IncomingCall(1, isVideo = true),
            classify(text = "Appel vidéo entrant", actions = listOf("Répondre", "Refuser")),
        )
        assertEquals(
            IncomingCall(0, isVideo = true),
            classify(text = "Videochamada recebida", actions = listOf("Recusar", "Atender")),
        )
        assertEquals(MissedCall, classify(text = "Appel manqué", isOngoing = false))
        assertEquals(MissedCall, classify(text = "Verpasster Anruf", isOngoing = false))
    }

    @Test
    fun incomingButtonsDisambiguateCallingText() {
        assertEquals(
            IncomingCall(0, isVideo = false),
            classify(text = "Someone is calling you", actions = listOf("Decline", "Answer")),
        )
        assertEquals(ActiveCall, classify(text = "Calling…", hasFullScreenIntent = true))
    }

    @Test
    fun missedCallMetadataCannotTriggerDeclineActions() {
        val buttons = listOf("Decline", "Answer")
        assertEquals(MissedCall, classify(category = "missed_call", isOngoing = false, actions = buttons))
        assertEquals(Other, classify(category = null, channelId = "missed_calls_3", actions = buttons))
        assertEquals(Other, classify(channelId = "missed_calls_3", hasDeclineIntent = true))
        assertEquals(
            Other,
            classify(category = null, channelId = null, groupKey = "other_missed_call_group", isOngoing = false),
        )
    }

    private fun classify(
        packageName: String = "com.whatsapp",
        category: String? = "call",
        channelId: String? = "voip_notification_11",
        groupKey: String? = null,
        isOngoing: Boolean = true,
        hasFullScreenIntent: Boolean = false,
        usesChronometer: Boolean = false,
        isMessagingStyle: Boolean = false,
        callType: Int? = null,
        hasDeclineIntent: Boolean = false,
        hasAnswerIntent: Boolean = false,
        hasHangUpIntent: Boolean = false,
        isVideoExtra: Boolean = false,
        title: String? = "Juan Pérez",
        text: String? = null,
        actions: List<String> = emptyList(),
    ) = CallNotificationClassifier.classify(
        CallNotificationSnapshot(
            packageName = packageName,
            category = category,
            channelId = channelId,
            groupKey = groupKey,
            isOngoing = isOngoing,
            hasFullScreenIntent = hasFullScreenIntent,
            usesChronometer = usesChronometer,
            isMessagingStyle = isMessagingStyle,
            callType = callType,
            hasDeclineIntent = hasDeclineIntent,
            hasAnswerIntent = hasAnswerIntent,
            hasHangUpIntent = hasHangUpIntent,
            isVideoExtra = isVideoExtra,
            title = title,
            text = text,
            actionTitles = actions,
        ),
    )
}
