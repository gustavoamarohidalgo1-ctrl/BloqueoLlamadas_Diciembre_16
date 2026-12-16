package com.gustavo.silenciollamadas

import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import android.telephony.TelephonyManager

class CallBlockerService : CallScreeningService() {
    private val store by lazy { RuleStore(this) }

    override fun onScreenCall(callDetails: Call.Details) {
        val receivedAt = System.currentTimeMillis()
        if (callDetails.callDirection == Call.Details.DIRECTION_OUTGOING) {
            // Outgoing calls never receive a screening response.
            rememberEmergencyCall(callDetails, receivedAt)
            return
        }
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) return

        var number: String? = null
        val decision = try {
            val config = store.readConfig()
            // READ_CONTACTS lets Telecom send contact calls. The same rule applies to every
            // delivered number, so there is no contacts-provider query on the screening path.
            if (config.enabled && !config.emergencyCallbackWindow &&
                callDetails.handlePresentation == TelecomManager.PRESENTATION_ALLOWED
            ) {
                number = dialableNumber(callDetails)
            }
            RuleEngine.evaluate(number, config, isEmergencyCaller = number != null && isEmergency(number))
        } catch (_: RuntimeException) {
            // An unavailable policy or unreadable emergency state must fail open.
            RuleDecision(false, DecisionReason.ALLOW_DEFAULT)
        }

        // Telecom has a five-second deadline. Respond before queuing any history work.
        val response = CallResponse.Builder().apply {
            if (decision.shouldBlock) {
                setDisallowCall(true)
                setRejectCall(true)
                setSkipNotification(true)
                // Honored only for carrier screening apps; others still get a "blocked" log entry.
                setSkipCallLog(true)
            }
        }.build()

        respondToCall(callDetails, response)

        // Do not queue identifying data before the first unlock, even in memory.
        if (decision.shouldBlock && store.credentialsAvailable()) {
            store.enqueueBlockedCall(number.orEmpty(), decision.reason, timestamp = receivedAt)
        }
    }

    private fun dialableNumber(details: Call.Details): String? {
        val raw = details.handle?.schemeSpecificPart ?: return null
        // Some countries use two-digit emergency numbers that the normal caller parser skips.
        return RuleEngine.numberFromHandle(raw) ?: raw.takeIf { it.length in 1..2 && it.all(Char::isDigit) }
    }

    private fun rememberEmergencyCall(callDetails: Call.Details, receivedAt: Long) {
        try {
            val dialed = dialableNumber(callDetails) ?: return
            if (isEmergency(dialed)) store.markEmergencyCall(receivedAt)
        } catch (_: RuntimeException) {
            // Outgoing caller ID is best effort and must never interrupt dialing.
        }
    }

    private fun isEmergency(number: String): Boolean = isEmergencyNumber(number) {
        getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(it)
    }

    companion object {
        // Exact short codes only. Peru: https://www.gob.pe/547-telefonos-de-emergencia
        private val EMERGENCY_FALLBACK = setOf("100", "105", "106", "110", "112", "115", "116", "117", "911")

        internal fun isEmergencyNumber(number: String, lookup: (String) -> Boolean?): Boolean {
            val result = try {
                lookup(number)
            } catch (_: RuntimeException) {
                null
            }
            // An explicit platform result takes precedence, including when roaming.
            return result ?: (number in EMERGENCY_FALLBACK)
        }
    }
}
