package com.example.pc.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {

    @Test
    fun evaluateOnline_upToDate() {
        val resp = UpdateCheckResponse(
            latestVersion = "2.6.0",
            latestCode = 260,
            minSupportedVersion = "2.6.0",
            minSupportedCode = 260,
            forceUpdate = false,
            updateAvailable = false
        )
        val decision = UpdatePolicy.evaluateOnline(260, resp)
        assertTrue(decision is UpdateDecision.UpToDate)
    }

    @Test
    fun evaluateOnline_softUpdate() {
        val resp = UpdateCheckResponse(
            latestVersion = "2.7.0",
            latestCode = 270,
            minSupportedVersion = "2.6.0",
            minSupportedCode = 260,
            forceUpdate = false,
            updateAvailable = true,
            downloadUrl = "https://example.com/app.apk",
            changelog = "Bug fixes"
        )
        val decision = UpdatePolicy.evaluateOnline(260, resp)
        assertTrue(decision is UpdateDecision.SoftUpdate)
        val soft = decision as UpdateDecision.SoftUpdate
        assertEquals("2.7.0", soft.latestVersion)
        assertEquals("Bug fixes", soft.changelog)
    }

    @Test
    fun evaluateOnline_forceUpdate_whenBelowMinSupported() {
        val resp = UpdateCheckResponse(
            latestVersion = "2.7.0",
            latestCode = 270,
            minSupportedVersion = "2.6.5",
            minSupportedCode = 265,
            forceUpdate = false,
            downloadUrl = "https://example.com/app.apk"
        )
        val decision = UpdatePolicy.evaluateOnline(260, resp)
        assertTrue(decision is UpdateDecision.ForceUpdate)
    }

    @Test
    fun evaluateOnline_killSwitchTakesPrecedence() {
        val resp = UpdateCheckResponse(
            latestVersion = "2.7.0",
            latestCode = 270,
            minSupportedCode = 265,
            forceUpdate = true,
            flags = UpdateFlags(killSwitch = true, killMessage = "Maintenance")
        )
        val decision = UpdatePolicy.evaluateOnline(260, resp)
        assertTrue(decision is UpdateDecision.KillSwitch)
        assertEquals("Maintenance", (decision as UpdateDecision.KillSwitch).message)
    }

    @Test
    fun evaluateOffline_withinGracePeriod_allowed() {
        val now = 1_800_000_000L
        val cached = CachedUpdateState(
            firstRunAt = now - 3 * 86400L,
            lastVerifiedAt = now - 2 * 86400L,
            graceDays = 7,
            minSupportedCode = 260
        )
        val decision = UpdatePolicy.evaluateOffline(260, now, cached)
        assertTrue(decision is UpdateDecision.UpToDate)
    }

    @Test
    fun evaluateOffline_graceExpired_blocks() {
        val now = 1_800_000_000L
        val cached = CachedUpdateState(
            firstRunAt = now - 10 * 86400L,
            lastVerifiedAt = now - 8 * 86400L,
            graceDays = 7,
            minSupportedCode = 260
        )
        val decision = UpdatePolicy.evaluateOffline(260, now, cached)
        assertTrue(decision is UpdateDecision.OfflineGraceExpired)
    }

    @Test
    fun evaluateOffline_cachedMinSupportedBlocksEvenWithinGrace() {
        val now = 1_800_000_000L
        val cached = CachedUpdateState(
            firstRunAt = now - 100L,
            lastVerifiedAt = now - 100L,
            graceDays = 7,
            minSupportedCode = 265,
            latestVersion = "2.6.5"
        )
        val decision = UpdatePolicy.evaluateOffline(260, now, cached)
        assertTrue(decision is UpdateDecision.ForceUpdate)
    }

    @Test
    fun parseFallbackJson_extractsAndroidPlatform() {
        val json = """
            {
              "android": {
                "latest_version": "2.6.0",
                "latest_code": 260,
                "min_supported_version": "2.6.0",
                "min_supported_code": 260,
                "download_url": "https://example.com/PC_Pulse.apk",
                "grace_days": 7,
                "flags": {"kill_switch": false}
              },
              "windows": {
                "latest_version": "2.6.0",
                "latest_code": 260
              }
            }
        """.trimIndent()
        val parsed = UpdatePolicy.parseFallbackJson(json, "android")
        assertNotNull(parsed)
        assertEquals(260, parsed!!.latestCode)
        assertEquals("2.6.0", parsed.latestVersion)
        assertEquals(7, parsed.graceDays)
    }
}
