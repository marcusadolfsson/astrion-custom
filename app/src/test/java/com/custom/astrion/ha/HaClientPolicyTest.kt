package com.custom.astrion.ha

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaClientPolicyTest {
    @Test fun backoffDoublesToAMinute() {
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 60_000L, 60_000L),
            (0..6).map { HaClient.backoffMs(it) })
    }

    @Test fun safeCallsReplayForThirtySeconds() {
        val on = ServiceCall("light", "turn_on", "light.kitchen")
        assertTrue(on.replaysSafely)
        assertTrue(HaClient.stillWanted(on, 29_000))
        assertFalse(HaClient.stillWanted(on, 31_000))
    }

    @Test fun scriptsAndTogglesReplayOnlyBriefly() {
        val script = ServiceCall("script", "turn_on", "script.lr_av_nav_up")
        val toggle = ServiceCall("light", "toggle", "light.kitchen")
        val volUp = ServiceCall("script", "lr_sonos_volume_up")
        listOf(script, toggle, volUp).forEach {
            assertFalse(it.replaysSafely)
            assertTrue(HaClient.stillWanted(it, 2_000))
            assertFalse(HaClient.stillWanted(it, 10_000))
        }
    }

    @Test fun unlockIsNeverSafe() {
        assertFalse(ServiceCall("lock", "unlock", "lock.front").replaysSafely)
    }

    private fun attrs(vararg keys: String) = buildJsonObject {
        put("a", buildJsonObject { keys.forEach { put(it, 1) } })
        put("lu", 1.0)
    }

    @Test fun pausedPlayheadIsNoise() {
        assertTrue(HaClient.isPlayheadNoise(attrs("media_position", "media_position_updated_at"), null, "paused"))
    }

    @Test fun playingPlayheadIsNot() {
        assertFalse(HaClient.isPlayheadNoise(attrs("media_position"), null, "playing"))
    }

    @Test fun anyOtherChangeIsNot() {
        assertFalse(HaClient.isPlayheadNoise(attrs("media_position", "media_title"), null, "paused"))
        val withState = buildJsonObject { put("s", "idle"); put("a", buildJsonObject { put("media_position", 1) }) }
        assertFalse(HaClient.isPlayheadNoise(withState, null, "idle"))
        val removed = buildJsonObject { put("a", JsonArray(listOf(JsonPrimitive("media_title")))) }
        assertFalse(HaClient.isPlayheadNoise(attrs("media_position"), removed, "paused"))
    }

    @Test fun watchdogThresholds() {
        assertFalse(HaClient.isStuck(ConnectionState.CONNECTING, false, 44_000))
        assertTrue(HaClient.isStuck(ConnectionState.AUTHENTICATING, false, 45_000))
        assertFalse(HaClient.isStuck(ConnectionState.CONNECTED, false, 1_000_000))
        assertTrue(HaClient.isStuck(ConnectionState.CONNECTED, true, 90_000))
        assertTrue(HaClient.isStuck(ConnectionState.ERROR, false, 90_000))
        assertFalse(HaClient.isStuck(ConnectionState.DISCONNECTED, false, 1_000_000))
        assertFalse(HaClient.isStuck(ConnectionState.AUTH_FAILED, false, 1_000_000))
    }
}
