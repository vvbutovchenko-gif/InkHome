package app.inkhome.integration.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLogTest {
    @Test
    fun sanitizerRedactsOAuthTokensSecretsAndPersonalPaths() {
        val raw = """
            java.io.IOException: Failed downloading from https://cloud-api.yandex.net?access_token=y0_secret123&refresh_token=1//ref999&client_secret=GOCSPX-abcdef12345&key=AIzaSyTestKey123456
            Authorization: Bearer ya29.super_secret_token
            Authorization: OAuth y0_another_token
            Book URI: content://com.android.externalstorage.documents/tree/primary%3ABooks/SecretBook.epub
            Local path: /storage/emulated/0/Books/PrivateNovel.fb2
        """.trimIndent()

        val report = CrashLogSanitizer.formatReport(
            kind = "UNCAUGHT_EXCEPTION",
            timestampIso = "2026-12-20T18:00:00Z",
            appVersion = "1.0.23",
            versionCode = 47,
            manufacturer = "Meebook",
            model = "E6",
            firmware = "V2.0.0-2026091515",
            androidRelease = "11",
            sdkInt = 30,
            threadName = "main",
            details = raw
        )

        assertTrue(report.contains("App: 1.0.23 (47)"))
        assertTrue(report.contains("Device: Meebook E6"))
        assertFalse(report.contains("y0_secret123"))
        assertFalse(report.contains("1//ref999"))
        assertFalse(report.contains("GOCSPX-abcdef12345"))
        assertFalse(report.contains("AIzaSyTestKey123456"))
        assertFalse(report.contains("ya29.super_secret_token"))
        assertFalse(report.contains("y0_another_token"))
        assertFalse(report.contains("SecretBook.epub"))
        assertFalse(report.contains("PrivateNovel.fb2"))
        assertTrue(report.contains("<redacted-uri>"))
        assertTrue(report.contains("<redacted-path>"))
    }

    @Test
    fun sanitizerTruncatesOversizedReportsSafely() {
        val huge = "A".repeat(CrashLogSanitizer.MAX_REPORT_CHARS + 5000)
        val out = CrashLogSanitizer.sanitize(huge)
        assertTrue(out.endsWith("... [truncated]"))
        assertTrue(out.length <= CrashLogSanitizer.MAX_REPORT_CHARS + 32)
    }
}
