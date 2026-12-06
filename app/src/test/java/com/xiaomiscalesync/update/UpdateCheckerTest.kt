package com.xiaomiscalesync.update

import com.xiaomiscalesync.fixtures.FakeClock
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    private class MemoryPrefs(var state: CachedUpdateState = CachedUpdateState()) : UpdatePrefs {
        override suspend fun read(): CachedUpdateState = state
        override suspend fun saveResult(lastCheckMs: Long, knownVersion: String?, knownUrl: String?) {
            state = state.copy(lastCheckMs = lastCheckMs, knownVersion = knownVersion, knownUrl = knownUrl)
        }

        override suspend fun setDismissedVersion(version: String?) {
            state = state.copy(dismissedVersion = version)
        }
    }

    @Test
    fun semVerOrdersDevNumericAndPrefixedVersions() {
        assertTrue(SemVer.parse("v0.1.4")!! > SemVer.parse("0.1.3")!!)
        assertTrue(SemVer.parse("0.2.0")!! > SemVer.parse("0.1.10")!!)
        assertTrue(SemVer.parse("0.1.0")!! > SemVer.parse("0.1.0-dev")!!)
        assertEquals(SemVer.parse("v0.1.3"), SemVer.parse("0.1.3"))
        assertEquals(null, SemVer.parse("latest"))
    }

    @Test
    fun fetchLatestDetectsNewerReleaseAndPreservesReleasePageUrl() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "tag_name": "v0.1.4",
                  "html_url": "https://github.com/jizzy002/XiaomiScale-Sync/releases/tag/v0.1.4",
                  "draft": false,
                  "prerelease": false
                }
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val checker = UpdateChecker(OkHttpClient(), "0.1.3", server.url("/").toString())
            val res = checker.fetchLatest()
            assertEquals(
                UpdateCheckResult.UpdateAvailable(
                    latestVersion = "v0.1.4",
                    releaseUrl = "https://github.com/jizzy002/XiaomiScale-Sync/releases/tag/v0.1.4",
                ),
                res,
            )
            val recorded = server.takeRequest()
            assertEquals("/repos/jizzy002/XiaomiScale-Sync/releases/latest", recorded.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fetchLatestReturnsUpToDateWhenSameOrOlder() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "tag_name": "v0.1.3",
                  "html_url": "https://github.com/jizzy002/XiaomiScale-Sync/releases/tag/v0.1.3"
                }
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val checker = UpdateChecker(OkHttpClient(), "0.1.3", server.url("/").toString())
            assertEquals(UpdateCheckResult.UpToDate("v0.1.3"), checker.fetchLatest())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fetchLatestRejectsPrereleaseUntrustedUrlAndHttpErrors() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody("""{"tag_name":"v0.1.4-rc1","html_url":"https://github.com/jizzy002/XiaomiScale-Sync/releases/tag/v0.1.4-rc1","prerelease":true}"""),
        )
        server.enqueue(
            MockResponse().setBody("""{"tag_name":"v0.1.4","html_url":"https://evil.example/payload"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(403))
        server.start()
        try {
            val checker = UpdateChecker(OkHttpClient(), "0.1.3", server.url("/").toString())
            assertTrue(checker.fetchLatest() is UpdateCheckResult.Error)
            assertTrue(checker.fetchLatest() is UpdateCheckResult.Error)
            assertTrue(checker.fetchLatest() is UpdateCheckResult.Error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun updaterThrottlesAutoChecksTo24hRestoresCachedAndTracksDismissalPerVersion() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """{"tag_name":"v0.1.4","html_url":"https://github.com/jizzy002/XiaomiScale-Sync/releases/tag/v0.1.4"}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"tag_name":"v0.1.5","html_url":"https://github.com/jizzy002/XiaomiScale-Sync/releases/tag/v0.1.5"}""",
            ),
        )
        server.start()
        try {
            val clock = FakeClock(1_790_000_000_000L)
            val prefs = MemoryPrefs()
            val updater = AppUpdater(UpdateChecker(OkHttpClient(), "0.1.3", server.url("/").toString()), prefs, clock)

            // First automatic check hits GitHub and surfaces v0.1.4.
            updater.checkIfStale()
            assertEquals(1, server.requestCount)
            val available = updater.status.value as UpdateStatus.Available
            assertEquals("v0.1.4", available.notice.version)
            assertFalse(available.dismissed)

            // Dismissing hides the Home banner for v0.1.4.
            updater.dismissBanner("v0.1.4")
            assertTrue((updater.status.value as UpdateStatus.Available).dismissed)

            // Restarting inside 24h restores cached v0.1.4 as dismissed without calling GitHub.
            clock.advance(12 * 3_600_000L)
            val restarted = AppUpdater(UpdateChecker(OkHttpClient(), "0.1.3", server.url("/").toString()), prefs, clock)
            restarted.checkIfStale()
            assertEquals(1, server.requestCount)
            val restored = restarted.status.value as UpdateStatus.Available
            assertEquals("v0.1.4", restored.notice.version)
            assertTrue(restored.dismissed)

            // After 24h, automatic check hits GitHub again and un-dismisses for v0.1.5.
            clock.advance(12 * 3_600_000L + 1)
            restarted.checkIfStale()
            assertEquals(2, server.requestCount)
            val newer = restarted.status.value as UpdateStatus.Available
            assertEquals("v0.1.5", newer.notice.version)
            assertFalse(newer.dismissed)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun manualCheckSurfacesErrorWhileAutoCheckStaysSilent() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        server.start()
        try {
            val clock = FakeClock(1_790_000_000_000L)
            val prefs = MemoryPrefs()
            val updater = AppUpdater(UpdateChecker(OkHttpClient(), "0.1.3", server.url("/").toString()), prefs, clock)

            updater.checkIfStale()
            assertEquals(UpdateStatus.Idle, updater.status.value)
            assertEquals("failed auto check must not start 24h cooldown", null, prefs.state.lastCheckMs)

            updater.checkNow()
            assertTrue(updater.status.value is UpdateStatus.Failed)
        } finally {
            server.shutdown()
        }
    }
}
