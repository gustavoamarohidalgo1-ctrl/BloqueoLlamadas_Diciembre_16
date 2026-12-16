package com.gustavo.silenciollamadas

data class RuleConfig(
    val enabled: Boolean,
    val blockUnlisted: Boolean,
    val allowedNumbers: Set<String>,
    val blockedNumbers: Set<String>,
    val blockedPrefixes: Set<String>,
    /** Blocks every caller, saved contacts included, except the allowed exceptions. */
    val blockAll: Boolean = false,
    /** The user called emergency services recently: their callback must be able to ring. */
    val emergencyCallbackWindow: Boolean = false,
)

enum class DecisionReason {
    DISABLED,
    INVALID_NUMBER,
    ALLOW_EXCEPTION,
    ALLOW_CONTACT,
    ALLOW_EMERGENCY,
    BLOCK_EXACT,
    BLOCK_PREFIX,
    BLOCK_UNLISTED,
    BLOCK_HIDDEN,
    BLOCK_ALL,
    ALLOW_DEFAULT,
    WHATSAPP_VOICE,
    WHATSAPP_VIDEO,
    WHATSAPP_VOICE_DETECTED,
    WHATSAPP_VIDEO_DETECTED,
}

data class RuleDecision(
    val shouldBlock: Boolean,
    val reason: DecisionReason,
)

object RuleEngine {
    fun normalize(raw: String?): String = raw.orEmpty().filter(Char::isDigit)

    /**
     * Canonicalizes a complete number for a Peru-first release.
     *
     * Peruvian mobile numbers entered locally (9 digits beginning in 9) are
     * converted to E.164-like country-code form. A leading plus is retained so
     * canonicalization remains idempotent even for other international numbers.
     * No suffix-only comparison is performed.
     */
    fun canonicalNumber(raw: String?): String {
        val original = raw.orEmpty().trim()
        var digits = normalize(original)
        if (digits.isEmpty()) return ""

        val explicitInternational = original.startsWith("+") || digits.startsWith("00")
        if (digits.startsWith("00")) digits = digits.drop(2)
        if (digits.isEmpty()) return ""
        if (explicitInternational) return "+$digits"

        return when {
            digits.length == PERU_MOBILE_LENGTH && digits.startsWith("9") ->
                "+$PERU_COUNTRY_CODE$digits"
            digits.length >= 8 && digits.startsWith("0") ->
                "+$PERU_COUNTRY_CODE${digits.drop(1)}"
            digits.startsWith(PERU_COUNTRY_CODE) ->
                "+$digits"
            else -> digits
        }
    }

    /** Canonicalizes a prefix using the same Peru-first rules as full numbers. */
    fun canonicalPrefix(raw: String?): String {
        val original = raw.orEmpty().trim()
        var digits = normalize(original)
        if (digits.isEmpty()) return ""

        val explicitInternational = original.startsWith("+") || digits.startsWith("00")
        if (digits.startsWith("00")) digits = digits.drop(2)
        if (digits.isEmpty()) return ""
        if (explicitInternational || digits.startsWith(PERU_COUNTRY_CODE)) return "+$digits"

        return when {
            digits.startsWith("9") -> "+$PERU_COUNTRY_CODE$digits"
            digits.startsWith("0") -> "+$PERU_COUNTRY_CODE${digits.drop(1)}"
            else -> digits
        }
    }

    /**
     * Extracts the dialable number from the scheme-specific part of a Telecom handle. Usually it
     * is "+51999111222", but IMS stacks (VoLTE / Wi-Fi calling) and SIP providers can hand over
     * "sip:+51999111222@ims.example;user=phone", even inside a tel: URI, and some networks append
     * pauses (",1") or service codes ("*"). Returns null only when the caller has no usable
     * number: hidden, "anonymous"/"unknown", or a SIP name.
     */
    fun numberFromHandle(schemeSpecificPart: String?): String? {
        var value = schemeSpecificPart?.trim().orEmpty()
        // Most Telecom handles are already a plain local number or a plus followed by digits.
        val start = if (value.startsWith('+')) 1 else 0
        if (value.length - start >= MIN_CALLER_DIGITS && (start until value.length).all { value[it].isDigit() }) {
            return value
        }
        for (prefix in URI_PREFIXES) {
            if (value.startsWith(prefix, ignoreCase = true)) value = value.substring(prefix.length)
        }
        value = value.substringBefore('@').substringBefore(';').substringBefore(',').trim()
        if (value.any { it.isLetter() }) return null
        val digits = normalize(value)
        if (digits.length < MIN_CALLER_DIGITS) return null
        return if (value.startsWith("+")) "+$digits" else digits
    }

    /**
     * @param isSavedContact true only when the number is in the user's contacts. On Android 11+
     * Telecom keeps contact calls away from this app unless it holds READ_CONTACTS; Android 10
     * hands them over, so there the app must recognise contacts itself.
     */
    fun evaluate(
        rawNumber: String?,
        config: RuleConfig,
        isSavedContact: Boolean = false,
        isEmergencyCaller: Boolean = false,
    ): RuleDecision {
        if (!config.enabled) {
            return RuleDecision(false, DecisionReason.DISABLED)
        }

        // Like Android's own blocking: never block emergency services, nor anyone for a while
        // after the user called them, since their callback often comes from a hidden number.
        if (isEmergencyCaller || config.emergencyCallbackWindow) {
            return RuleDecision(false, DecisionReason.ALLOW_EMERGENCY)
        }

        // The installed policy has no lists. Do not allocate a country-normalized number
        // when all we need to know is whether the caller sent a usable identity.
        if (config.blockAll && config.allowedNumbers.isEmpty() &&
            config.blockedNumbers.isEmpty() && config.blockedPrefixes.isEmpty() &&
            rawNumber != null && rawNumber.any { it.isDigit() && it != '0' }
        ) {
            return RuleDecision(true, DecisionReason.BLOCK_ALL)
        }

        val number = canonicalNumber(rawNumber)
        if (number.isEmpty()) {
            // A hidden or unknown caller can never be a saved contact, so the "block everything
            // not saved" mode treats it like any other unsaved number.
            return if (config.blockAll || config.blockUnlisted) {
                RuleDecision(true, DecisionReason.BLOCK_HIDDEN)
            } else {
                RuleDecision(false, DecisionReason.INVALID_NUMBER)
            }
        }

        if (config.allowedNumbers.any { numbersEquivalent(number, it) }) {
            return RuleDecision(false, DecisionReason.ALLOW_EXCEPTION)
        }

        if (isSavedContact && !config.blockAll) {
            return RuleDecision(false, DecisionReason.ALLOW_CONTACT)
        }

        if (config.blockedNumbers.any { numbersEquivalent(number, it) }) {
            return RuleDecision(true, DecisionReason.BLOCK_EXACT)
        }

        if (config.blockedPrefixes.any { prefix ->
                val normalizedPrefix = canonicalPrefix(prefix)
                normalizedPrefix.isNotEmpty() && number.startsWith(normalizedPrefix)
            }
        ) {
            return RuleDecision(true, DecisionReason.BLOCK_PREFIX)
        }

        if (config.blockAll) {
            return RuleDecision(true, DecisionReason.BLOCK_ALL)
        }

        if (config.blockUnlisted) {
            return RuleDecision(true, DecisionReason.BLOCK_UNLISTED)
        }

        return RuleDecision(false, DecisionReason.ALLOW_DEFAULT)
    }

    internal fun numbersEquivalent(firstRaw: String, secondRaw: String): Boolean {
        val first = canonicalNumber(firstRaw)
        val second = canonicalNumber(secondRaw)
        return first.isNotEmpty() && first == second
    }

    private const val PERU_COUNTRY_CODE = "51"
    private const val PERU_MOBILE_LENGTH = 9
    private const val MIN_CALLER_DIGITS = 3
    private val URI_PREFIXES = listOf("sips:", "sip:", "tel:")
}
