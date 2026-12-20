package app.inkhome.integration.diagnostics

import android.content.Context
import android.os.Build
import app.inkhome.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Strictly opt-in local crash log recorder.
 *
 * - Disabled by default (`isEnabled() == false`): writes nothing unless explicitly enabled by user.
 * - Zero background services, zero network calls, zero automatic upload.
 * - Stores at most one sanitized plain-text report (`last_crash_report.txt`, <= 16 KB).
 */
internal class CrashLogReporter private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val reportFile = File(appContext.filesDir, REPORT_FILE_NAME)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun developerEmail(): String =
        prefs.getString(KEY_EMAIL, null)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BuildConfig.SUPPORT_EMAIL.trim()

    fun setDeveloperEmail(email: String) {
        prefs.edit().putString(KEY_EMAIL, email.trim()).apply()
    }

    fun hasSavedReport(): Boolean = reportFile.isFile && reportFile.length() > 0L

    fun readSavedReport(): String? = runCatching {
        if (!reportFile.isFile) null else reportFile.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    fun clearSavedReport() {
        runCatching { if (reportFile.exists()) reportFile.delete() }
    }

    fun buildSystemSummary(extraDetails: String = ""): String {
        val dm = appContext.resources.displayMetrics
        val profile = app.inkhome.integration.device.EinkDeviceProfileRegistry.current(appContext)
        val body = buildString {
            appendLine("Profile: ${profile.profileId} (${profile.displayName})")
            appendLine("Screen: ${dm.widthPixels}x${dm.heightPixels} (density=${dm.density})")
            if (extraDetails.isNotBlank()) {
                appendLine(extraDetails.trim())
            }
        }
        return CrashLogSanitizer.formatReport(
            kind = "MANUAL_SUMMARY",
            timestampIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toLong(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            firmware = Build.DISPLAY.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            details = body
        )
    }

    internal fun recordCrash(thread: Thread, throwable: Throwable) {
        if (!isEnabled()) return
        runCatching {
            val sw = StringWriter()
            val profile = app.inkhome.integration.device.EinkDeviceProfileRegistry.current(appContext)
            sw.append("Profile: ${profile.profileId} (${profile.displayName})\n")
            throwable.printStackTrace(PrintWriter(sw))
            val report = CrashLogSanitizer.formatReport(
                kind = "UNCAUGHT_EXCEPTION",
                timestampIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                appVersion = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE.toLong(),
                manufacturer = Build.MANUFACTURER.orEmpty(),
                model = Build.MODEL.orEmpty(),
                firmware = Build.DISPLAY.orEmpty(),
                androidRelease = Build.VERSION.RELEASE.orEmpty(),
                sdkInt = Build.VERSION.SDK_INT,
                threadName = thread.name,
                details = sw.toString()
            )
            val tmp = File(appContext.filesDir, "$REPORT_FILE_NAME.tmp")
            tmp.writeText(report, Charsets.UTF_8)
            if (!tmp.renameTo(reportFile)) {
                reportFile.writeText(report, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "inkhome_diagnostics"
        private const val KEY_ENABLED = "crash_log_enabled"
        private const val KEY_EMAIL = "developer_email"
        private const val REPORT_FILE_NAME = "last_crash_report.txt"

        @Volatile
        private var instance: CrashLogReporter? = null
        private val handlerInstalled = AtomicBoolean(false)

        fun get(context: Context): CrashLogReporter =
            instance ?: synchronized(this) {
                instance ?: CrashLogReporter(context.applicationContext).also { instance = it }
            }

        fun install(context: Context) {
            val reporter = get(context)
            if (handlerInstalled.compareAndSet(false, true)) {
                val previous = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    reporter.recordCrash(thread, throwable)
                    previous?.uncaughtException(thread, throwable)
                }
            }
        }
    }
}
