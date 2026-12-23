package com.example.voiceagent

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppUpdaterTest {

    @Test
    fun `extractVersionCode parses semver and numeric tags cleanly`() {
        assertEquals(27, InAppUpdateProtocol.extractVersionCode("v1.0.27"))
        assertEquals(42, InAppUpdateProtocol.extractVersionCode("V42"))
        assertEquals(105, InAppUpdateProtocol.extractVersionCode("1.2.105"))
        assertNull(InAppUpdateProtocol.extractVersionCode("release-alpha"))
    }

    @Test
    fun `parseLatestRelease extracts apk asset skips drafts and compares versions`() {
        val releaseJson = """
            {
              "tag_name": "v1.0.18",
              "name": "CliVoice 1.0.18",
              "body": "Faster live latency & OTA updater",
              "html_url": "https://github.com/santhoshff/Cli-voice-/releases/tag/v1.0.18",
              "draft": false,
              "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://example.com/checksums.txt"},
                {"name": "cli-voice-v1.0.18.apk", "browser_download_url": "https://example.com/cli-voice-v1.0.18.apk"}
              ]
            }
        """.trimIndent()

        val parsed = InAppUpdateProtocol.parseLatestRelease(releaseJson)
        assertNotNull(parsed)
        assertEquals(18, parsed?.versionCode)
        assertEquals("1.0.18", parsed?.versionName)
        assertEquals("https://example.com/cli-voice-v1.0.18.apk", parsed?.apkDownloadUrl)

        assertTrue(InAppUpdateProtocol.isUpdateAvailable(currentVersionCode = 17, remote = parsed))
        assertFalse(InAppUpdateProtocol.isUpdateAvailable(currentVersionCode = 18, remote = parsed))
        assertFalse(InAppUpdateProtocol.isUpdateAvailable(currentVersionCode = 20, remote = parsed))

        val draftJson = releaseJson.replace("\"draft\": false", "\"draft\": true")
        assertNull(InAppUpdateProtocol.parseLatestRelease(draftJson))
    }

    @Test
    fun `checkForUpdate queries GitHub Releases API and handles up-to-date and 404`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val releaseJson = """
                {
                  "tag_name": "v1.0.30",
                  "body": "Low latency build",
                  "html_url": "https://github.com/santhoshff/Cli-voice-/releases/tag/v1.0.30",
                  "draft": false,
                  "assets": [
                    {"name": "cli-voice-v1.0.30.apk", "browser_download_url": "https://example.com/app.apk"}
                  ]
                }
            """.trimIndent()

            server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson))
            server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))

            val url = server.url("/releases/latest").toString()
            val client = OkHttpClient()

            val updateFound = InAppUpdater.checkForUpdate(currentVersionCode = 25, releaseApiUrl = url, client = client)
            assertTrue(updateFound.isSuccess)
            assertEquals(30, updateFound.getOrNull()?.versionCode)

            val upToDate = InAppUpdater.checkForUpdate(currentVersionCode = 30, releaseApiUrl = url, client = client)
            assertTrue(upToDate.isSuccess)
            assertNull(upToDate.getOrNull())

            val noReleases = InAppUpdater.checkForUpdate(currentVersionCode = 1, releaseApiUrl = url, client = client)
            assertTrue(noReleases.isSuccess)
            assertNull(noReleases.getOrNull())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `buildSetupJson includes low-latency thinkingBudget and VAD hints by default and omits when disabled`() {
        val fastSetup = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                model = "gemini-2.5-flash-native-audio-preview-12-2025",
                voiceName = "Kore",
                includeLowLatencyHints = true
            )
        ).getJSONObject("setup")

        assertEquals(
            0,
            fastSetup.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getInt("thinkingBudget")
        )
        assertEquals(
            300,
            fastSetup.getJSONObject("realtimeInputConfig")
                .getJSONObject("automaticActivityDetection")
                .getInt("silenceDurationMs")
        )

        val fallbackSetup = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                model = "gemini-2.0-flash-live-001",
                voiceName = "Aoede",
                includeLowLatencyHints = false
            )
        ).getJSONObject("setup")
        assertFalse(fallbackSetup.getJSONObject("generationConfig").has("thinkingConfig"))
        assertFalse(fallbackSetup.has("realtimeInputConfig"))
    }
}
