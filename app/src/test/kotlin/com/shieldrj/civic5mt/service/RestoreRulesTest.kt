package com.shieldrj.civic5mt.service

import com.shieldrj.civic5mt.core.ConnectionStatus
import com.shieldrj.civic5mt.core.LifetimeStats
import org.json.JSONObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RestoreRulesTest {

    private fun lifetime(miles: Double) = LifetimeStats(totalMiles = miles)
    private fun oil(resetAt: Long, revolutions: Double) = parseOilProfile(JSONObject())
        .copy(lastResetTimestamp = resetAt, accumulatedRevolutions = revolutions)

    @Test
    @DisplayName("the real lifetime record replaces the August figures a fresh install starts with")
    fun lifetimeOnNewPhone() {
        assertTrue(lifetimeIsAhead(backup = lifetime(6368.3), local = lifetime(400.0)))
        assertTrue(lifetimeIsAhead(backup = lifetime(6368.3), local = null))
    }

    @Test
    @DisplayName("a backup never winds the lifetime record back")
    fun lifetimeOnLivePhone() {
        assertFalse(lifetimeIsAhead(backup = lifetime(6000.0), local = lifetime(6368.3)))
        assertFalse(lifetimeIsAhead(backup = lifetime(6368.3), local = lifetime(6368.3)))
    }

    @Test
    @DisplayName("an oil change is not undone by a backup made before it")
    fun oilReset() {
        assertFalse(oilIsAhead(backup = oil(100, 17e6), local = oil(200, 0.0)))
        assertTrue(oilIsAhead(backup = oil(200, 0.0), local = oil(100, 17e6)))
        assertTrue(oilIsAhead(backup = oil(100, 17e6), local = oil(100, 5e6)))
        assertFalse(oilIsAhead(backup = oil(100, 5e6), local = oil(100, 17e6)))
    }

    @Test
    @DisplayName("the bench and a restore are refused while a drive is open, tunnels included")
    fun idle() {
        assertEquals(
            setOf(ConnectionStatus.DISCONNECTED, ConnectionStatus.ERROR),
            ConnectionStatus.entries.filter { it.isIdle }.toSet(),
        )
    }
}
