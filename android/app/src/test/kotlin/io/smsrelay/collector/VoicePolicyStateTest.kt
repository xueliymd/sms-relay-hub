package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VoicePolicyStateTest {
    @Test
    fun activeWindowAnswersAnyCallerInWindowMode() {
        val policy = VoicePolicyState(
            enabled = true,
            mode = "window",
            windowActive = true,
            shouldAutoAnswerNow = true,
            callerPrefixes = listOf("95"),
            allowUnknownCallers = false,
        )
        assertTrue(policy.matchesCaller("18712340000"))
        assertTrue(policy.matchesCaller("95588"))
    }

    @Test
    fun outsideWindowUsesPrefixesAndUnknownCallerPolicy() {
        val policy = VoicePolicyState(
            enabled = true,
            mode = "always",
            windowActive = false,
            callerPrefixes = listOf("95", "+400"),
            allowUnknownCallers = false,
        )
        assertTrue(policy.matchesCaller("95588"))
        assertTrue(policy.matchesCaller("+400-123-456"))
        assertFalse(policy.matchesCaller("18712340000"))
        assertFalse(policy.matchesCaller(""))
        assertFalse(policy.matchesCaller(null))
    }

    @Test
    fun emptyCallerRespectsAllowUnknownCallersWhenWindowInactive() {
        val allow = VoicePolicyState(mode = "always", windowActive = false, allowUnknownCallers = true)
        val deny = VoicePolicyState(mode = "always", windowActive = false, allowUnknownCallers = false)
        assertTrue(allow.matchesCaller(""))
        assertTrue(allow.matchesCaller(null))
        assertFalse(deny.matchesCaller(""))
        assertFalse(deny.matchesCaller(null))
    }

    @Test
    fun emptyPrefixListMatchesNonEmptyCaller() {
        val policy = VoicePolicyState(
            mode = "always",
            windowActive = false,
            callerPrefixes = emptyList(),
            allowUnknownCallers = false,
        )
        assertTrue(policy.matchesCaller("10086"))
        assertFalse(policy.matchesCaller(null))
    }

    @Test
    fun keepWarmIntervalsAreConservativeOnMeteredNetworks() {
        assertTrue(RelayHttp.keepWarmIntervalMillis(metered = true) > RelayHttp.keepWarmIntervalMillis(metered = false))
    }
}
