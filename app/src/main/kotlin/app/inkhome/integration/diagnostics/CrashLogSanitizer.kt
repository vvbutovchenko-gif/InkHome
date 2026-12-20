package app.inkhome.integration.diagnostics

/**
 * Pure-Kotlin sanitizer ensuring crash/diagnostic reports never leak OAuth credentials,
 * API keys, authorization codes, or personal book file paths/URIs.
 */
object CrashLogSanitizer {
    const val MAX_REPORT_CHARS: Int = 16_000

    private val AUTH_HEADER_REGEX = Regex("""(?i)\b(OAuth|Bearer)\s+[A-Za-z0-9._~+/=-]+""")
    private val TOKEN_PREFIX_REGEX = Regex("""\b(ya29\.[A-Za-z0-9._-]+|y0_[A-Za-z0-9._-]+|1//[A-Za-z0-9._-]+|AIza[0-9A-Za-z_-]{10,}|GOCSPX-[A-Za-z0-9_-]+)""")
    private val QUERY_SECRET_REGEX = Regex("""(?i)\b(access_token|refresh_token|client_secret|code_verifier|authorization_code|code|key)=([^&\s"']+)""")
    private val CONTENT_URI_REGEX = Regex("""content://[^\s"',)\]]+""")
    private val STORAGE_PATH_REGEX = Regex("""(/storage/[^\s"',)\]]+|/sdcard/[^\s"',)\]]+|/mnt/[^\s"',)\]]+)""")

    fun sanitize(raw: String): String {
        if (raw.isEmpty()) return ""
        var out = raw
        out = AUTH_HEADER_REGEX.replace(out) { "${it.groupValues[1]} <redacted>" }
        out = TOKEN_PREFIX_REGEX.replace(out, "<redacted-token>")
        out = QUERY_SECRET_REGEX.replace(out) { "${it.groupValues[1]}=<redacted>" }
        out = CONTENT_URI_REGEX.replace(out, "<redacted-uri>")
        out = STORAGE_PATH_REGEX.replace(out, "<redacted-path>")
        return if (out.length > MAX_REPORT_CHARS) {
            out.substring(0, MAX_REPORT_CHARS) + "\n... [truncated]"
        } else {
            out
        }
    }

    fun formatReport(
        kind: String,
        timestampIso: String,
        appVersion: String,
        versionCode: Long,
        manufacturer: String,
        model: String,
        firmware: String,
        androidRelease: String,
        sdkInt: Int,
        threadName: String? = null,
        details: String
    ): String {
        val header = buildString {
            appendLine("=== InkHome Diagnostic Report ===")
            appendLine("Type: $kind")
            appendLine("Time (UTC): $timestampIso")
            appendLine("App: $appVersion ($versionCode)")
            appendLine("Device: $manufacturer $model")
            appendLine("Firmware: $firmware")
            appendLine("Android: $androidRelease (API $sdkInt)")
            if (!threadName.isNullOrBlank()) {
                appendLine("Thread: $threadName")
            }
            appendLine("---")
        }
        return sanitize(header + details.trim())
    }
}
