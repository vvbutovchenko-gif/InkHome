package app.inkhome.integration.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {

    @Test
    fun semVerParsesAndComparesVersionsCorrectly() {
        assertEquals(SemVer(1, 3, 0), SemVer.parse("v1.3.0"))
        assertEquals(SemVer(1, 3, 0), SemVer.parse("1.3"))
        assertEquals(SemVer(2, 0, 1), SemVer.parse("v2.0.1-rc1"))
        assertNull(SemVer.parse("invalid"))

        assertTrue(AppUpdateParser.isNewerVersion("1.2.1", "v1.3.0"))
        assertTrue(AppUpdateParser.isNewerVersion("1.3.0", "1.3.1"))
        assertTrue(AppUpdateParser.isNewerVersion("1.9.9", "2.0.0"))
        assertFalse(AppUpdateParser.isNewerVersion("1.3.0", "v1.3.0"))
        assertFalse(AppUpdateParser.isNewerVersion("1.3.0", "v1.2.1"))
    }

    @Test
    fun parsesValidGitHubReleaseAndRejectsDraftPrereleaseOrUntrustedUrls() {
        val validJson = """
            {
              "tag_name": "v1.3.1",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/vvbutovchenko-gif/InkHome/releases/tag/v1.3.1",
              "body": "## InkHome 1.3.1\n- Bug fixes",
              "assets": [
                {
                  "name": "InkHome-1.3.1-release.apk",
                  "size": 590000,
                  "browser_download_url": "https://github.com/vvbutovchenko-gif/InkHome/releases/download/v1.3.1/InkHome-1.3.1-release.apk"
                },
                {
                  "name": "InkHome-1.3.1-release.apk.sha256",
                  "size": 93,
                  "browser_download_url": "https://github.com/vvbutovchenko-gif/InkHome/releases/download/v1.3.1/InkHome-1.3.1-release.apk.sha256"
                }
              ]
            }
        """.trimIndent()

        val parsed = AppUpdateParser.parseLatestRelease(validJson)
        assertNotNull(parsed)
        assertEquals("1.3.1", parsed!!.version)
        assertEquals("InkHome-1.3.1-release.apk", parsed.apkName)
        assertEquals(590000L, parsed.apkSizeBytes)
        assertNotNull(parsed.sha256Url)

        // Draft and prerelease must be ignored
        assertNull(AppUpdateParser.parseLatestRelease(validJson.replace("\"draft\": false", "\"draft\": true")))
        assertNull(AppUpdateParser.parseLatestRelease(validJson.replace("\"prerelease\": false", "\"prerelease\": true")))

        // Untrusted host or plain HTTP must be rejected
        assertFalse(AppUpdateParser.isTrustedHttpsUrl("http://github.com/a.apk"))
        assertFalse(AppUpdateParser.isTrustedHttpsUrl("https://evil.example.com/a.apk"))
        assertTrue(AppUpdateParser.isTrustedHttpsUrl("https://objects.githubusercontent.com/github-production-release-asset/a.apk"))
    }

    @Test
    fun parsesSha256AssetFormat() {
        val sample = "2350DC769F64C22D0DE26D2731A99B4097DFC57011B114ED3391D762A7F1A385  InkHome-1.2.1-release.apk\n"
        assertEquals(
            "2350dc769f64c22d0de26d2731a99b4097dfc57011b114ed3391d762a7f1a385",
            AppUpdateParser.parseSha256(sample)
        )
        assertNull(AppUpdateParser.parseSha256("not-a-hash"))
    }

    @Test
    fun resolvesHomeUpdateBadgeAcrossAllStates() {
        val release = GitHubReleaseInfo(
            tagName = "v1.3.2",
            version = "1.3.2",
            releaseNotes = "",
            apkName = "InkHome-1.3.2-release.apk",
            apkUrl = "https://github.com/vvbutovchenko-gif/InkHome/releases/download/v1.3.2/InkHome-1.3.2-release.apk",
            apkSizeBytes = 600_000L,
            sha256Url = null,
            htmlUrl = "https://github.com/vvbutovchenko-gif/InkHome/releases/tag/v1.3.2"
        )

        // Default / up-to-date states show UpToDate badge
        assertEquals(UpdateBadge.UpToDate, UpdateBadgeResolver.resolve(AppUpdateState.Idle, null, true, true))
        assertEquals(UpdateBadge.UpToDate, UpdateBadgeResolver.resolve(AppUpdateState.UpToDate(100L), null, true, true))

        // Available release always wins over error
        assertEquals(
            UpdateBadge.Available("1.3.2"),
            UpdateBadgeResolver.resolve(AppUpdateState.Error("err", release, silent = true), release, true, true)
        )

        // Silent failure shows CheckFailed ONLY when Wi-Fi is active and auto-check is enabled
        val silentErr = AppUpdateState.Error("timeout", null, silent = true)
        assertEquals(UpdateBadge.CheckFailed, UpdateBadgeResolver.resolve(silentErr, null, autoCheckEnabled = true, wifiActive = true))
        assertEquals(UpdateBadge.UpToDate, UpdateBadgeResolver.resolve(silentErr, null, autoCheckEnabled = true, wifiActive = false))
        assertEquals(UpdateBadge.UpToDate, UpdateBadgeResolver.resolve(silentErr, null, autoCheckEnabled = false, wifiActive = true))

        // Explicit manual failure shows CheckFailed
        val manualErr = AppUpdateState.Error("timeout", null, silent = false)
        assertEquals(UpdateBadge.CheckFailed, UpdateBadgeResolver.resolve(manualErr, null, autoCheckEnabled = false, wifiActive = false))
    }
}
