package com.gustavo.silenciollamadas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleEngineTest {
    @Test
    fun disabledBlockerAlwaysAllows() {
        val decision = RuleEngine.evaluate("+51 999 111 222", config(enabled = false))

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.DISABLED, decision.reason)
    }

    @Test
    fun allowedExceptionWinsOverEveryBlockRule() {
        val config = config(
            allowed = setOf("51999111222"),
            blocked = setOf("999111222"),
            prefixes = setOf("51"),
            blockUnlisted = true,
        )

        val decision = RuleEngine.evaluate("+51 999 111 222", config)

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_EXCEPTION, decision.reason)
    }

    @Test
    fun exactRuleMatchesLocalAndCountryCodeForms() {
        val decision = RuleEngine.evaluate(
            "+51 999 111 222",
            config(blocked = setOf("999111222"), blockUnlisted = false),
        )

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_EXACT, decision.reason)
    }

    @Test
    fun prefixBlocksMatchingNumber() {
        val decision = RuleEngine.evaluate(
            "+51 987 654 321",
            config(prefixes = setOf("987"), blockUnlisted = false),
        )

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_PREFIX, decision.reason)
    }

    @Test
    fun internationalPrefixMatchesLocalPeruvianNumber() {
        val decision = RuleEngine.evaluate(
            "987 654 321",
            config(prefixes = setOf("+51 987"), blockUnlisted = false),
        )

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_PREFIX, decision.reason)
    }

    @Test
    fun doubleZeroInternationalFormIsCanonicalized() {
        assertTrue(RuleEngine.numbersEquivalent("0051 999 111 222", "999111222"))
    }

    @Test
    fun equalSuffixFromAnotherCountryIsNotEquivalent() {
        assertFalse(RuleEngine.numbersEquivalent("12345678", "+999 12345678"))
    }

    @Test
    fun canonicalizationIsIdempotentForInternationalNumberStartingWithNine() {
        val once = RuleEngine.canonicalNumber("+987 654 321")

        assertEquals(once, RuleEngine.canonicalNumber(once))
        assertEquals("+987654321", once)
    }

    @Test
    fun prefixCanonicalizationPreservesExplicitInternationalForm() {
        val once = RuleEngine.canonicalPrefix("+919")

        assertEquals(once, RuleEngine.canonicalPrefix(once))
        assertEquals("+919", once)
        assertFalse(RuleEngine.canonicalPrefix("919").startsWith(once))
    }

    @Test
    fun listOnlyModeAllowsUnmatchedNumber() {
        val decision = RuleEngine.evaluate(
            "+51 900 000 000",
            config(blocked = setOf("51999"), blockUnlisted = false),
        )

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_DEFAULT, decision.reason)
    }

    @Test
    fun unlistedModeBlocksUnmatchedNumber() {
        val decision = RuleEngine.evaluate(
            "+51 900 000 000",
            config(blockUnlisted = true),
        )

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_UNLISTED, decision.reason)
    }

    @Test
    fun hiddenNumberIsBlockedWhenBlockingEverythingNotSaved() {
        val decision = RuleEngine.evaluate(null, config(blockUnlisted = true))

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_HIDDEN, decision.reason)
    }

    @Test
    fun hiddenNumberIsAllowedInListOnlyMode() {
        val decision = RuleEngine.evaluate("", config(blockUnlisted = false))

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.INVALID_NUMBER, decision.reason)
    }

    @Test
    fun hiddenNumberIsAllowedWhenBlockerIsOff() {
        val decision = RuleEngine.evaluate(null, config(enabled = false))

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.DISABLED, decision.reason)
    }

    @Test
    fun telHandleKeepsTheNumber() {
        assertEquals("+51999111222", RuleEngine.numberFromHandle("+51999111222"))
        assertEquals("+51999111222", RuleEngine.numberFromHandle(" +51 999-111-222 "))
    }

    @Test
    fun sipIdentityFromVolteYieldsOnlyTheNumber() {
        assertEquals(
            "+51999111222",
            RuleEngine.numberFromHandle("+51999111222@ims.mnc010.mcc716.3gppnetwork.org;user=phone"),
        )
        // Some vendors leave the SIP prefix inside a tel: URI; the domain digits must not leak in.
        assertEquals("999111222", RuleEngine.numberFromHandle("sip:999111222@ims.mnc010.mcc716.org"))
        assertEquals("+51999111222", RuleEngine.numberFromHandle("+51999111222;phone-context=ims.example"))
    }

    @Test
    fun callerWithoutUsableNumberIsTreatedAsHidden() {
        assertEquals(null, RuleEngine.numberFromHandle("alice@example.com"))
        assertEquals(null, RuleEngine.numberFromHandle("anonymous"))
        assertEquals(null, RuleEngine.numberFromHandle("sip:anonymous@anonymous.invalid"))
        assertEquals(null, RuleEngine.numberFromHandle(""))
        assertEquals(null, RuleEngine.numberFromHandle(null))
        assertEquals(null, RuleEngine.numberFromHandle("+"))
        assertEquals(null, RuleEngine.numberFromHandle("12"))
    }

    @Test
    fun oddCharactersFromTheNetworkDoNotTurnANumberIntoAHiddenCaller() {
        // A pause with DTMF digits, or a service-code star, must keep the caller identifiable so
        // the allowed exceptions still apply.
        assertEquals("+51999111222", RuleEngine.numberFromHandle("+51999111222,1"))
        assertEquals("51999111222", RuleEngine.numberFromHandle("*51999111222"))
        assertEquals("999111222", RuleEngine.numberFromHandle("999111222#"))

        val decision = RuleEngine.evaluate(
            RuleEngine.numberFromHandle("+51999111222,1"),
            config(allowed = setOf("999111222")),
        )
        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_EXCEPTION, decision.reason)
    }

    @Test
    fun sipNumberIsMatchedByTheSameRules() {
        val number = RuleEngine.numberFromHandle("sip:+51999111222@ims.example;user=phone")
        val decision = RuleEngine.evaluate(number, config(allowed = setOf("999111222")))

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_EXCEPTION, decision.reason)
    }

    @Test
    fun blockAllModeBlocksAnyNumberIncludingSavedContacts() {
        val decision = RuleEngine.evaluate("+51 912 345 678", config(blockAll = true, blockUnlisted = false))

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_ALL, decision.reason)
    }

    @Test
    fun blockAllModeStillHonorsAllowedExceptions() {
        val decision = RuleEngine.evaluate(
            "+51 912 345 678",
            config(blockAll = true, allowed = setOf("912345678")),
        )

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_EXCEPTION, decision.reason)
    }

    @Test
    fun blockAllModeBlocksHiddenNumbers() {
        val decision = RuleEngine.evaluate(null, config(blockAll = true, blockUnlisted = false))

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_HIDDEN, decision.reason)
    }

    @Test
    fun blockAllModeIsOverriddenByTheMasterSwitch() {
        val decision = RuleEngine.evaluate("+51 912 345 678", config(enabled = false, blockAll = true))

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.DISABLED, decision.reason)
    }

    @Test
    fun savedContactIsAllowedWhenTheAppCanSeeContactCalls() {
        val decision = RuleEngine.evaluate("+51 912 345 678", config(blockUnlisted = true), isSavedContact = true)

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_CONTACT, decision.reason)
    }

    @Test
    fun savedContactIsBlockedOnlyInBlockAllMode() {
        val decision = RuleEngine.evaluate("+51 912 345 678", config(blockAll = true), isSavedContact = true)

        assertTrue(decision.shouldBlock)
        assertEquals(DecisionReason.BLOCK_ALL, decision.reason)
    }

    @Test
    fun savedContactSkipsNumberRulesLikeTelecomDoesWithoutThePermission() {
        val decision = RuleEngine.evaluate(
            "+51 987 654 321",
            config(blocked = setOf("987654321"), prefixes = setOf("987")),
            isSavedContact = true,
        )

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_CONTACT, decision.reason)
    }

    @Test
    fun emergencyServicesAreNeverBlocked() {
        val decision = RuleEngine.evaluate("105", config(blockAll = true), isEmergencyCaller = true)

        assertFalse(decision.shouldBlock)
        assertEquals(DecisionReason.ALLOW_EMERGENCY, decision.reason)
    }

    @Test
    fun everythingMayRingRightAfterTheUserCalledEmergencyServices() {
        val hidden = RuleEngine.evaluate(null, config(blockAll = true, emergencyWindow = true))
        val blockedNumber = RuleEngine.evaluate(
            "+51 999 111 222",
            config(blocked = setOf("999111222"), emergencyWindow = true),
        )

        assertFalse(hidden.shouldBlock)
        assertEquals(DecisionReason.ALLOW_EMERGENCY, hidden.reason)
        assertFalse(blockedNumber.shouldBlock)
    }

    private fun config(
        enabled: Boolean = true,
        blockUnlisted: Boolean = true,
        allowed: Set<String> = emptySet(),
        blocked: Set<String> = emptySet(),
        prefixes: Set<String> = emptySet(),
        blockAll: Boolean = false,
        emergencyWindow: Boolean = false,
    ) = RuleConfig(
        enabled = enabled,
        blockUnlisted = blockUnlisted,
        allowedNumbers = allowed,
        blockedNumbers = blocked,
        blockedPrefixes = prefixes,
        blockAll = blockAll,
        emergencyCallbackWindow = emergencyWindow,
    )
}
