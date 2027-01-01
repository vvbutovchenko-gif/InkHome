package app.inkhome.integration.update

import android.content.Context

internal class AppUpdateStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoCheckEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CHECK, enabled).apply()
    }

    fun lastCheckedAtMillis(): Long = prefs.getLong(KEY_LAST_CHECK_MS, 0L)

    fun lastFailedAtMillis(): Long = prefs.getLong(KEY_LAST_FAIL_MS, 0L)

    fun lastErrorMessage(): String? = prefs.getString(KEY_LAST_FAIL_MSG, null)?.takeIf { it.isNotBlank() }

    fun recordCheckSuccess(nowMillis: Long, release: GitHubReleaseInfo?) {
        val ed = prefs.edit()
            .putLong(KEY_LAST_CHECK_MS, nowMillis)
            .remove(KEY_LAST_FAIL_MS)
            .remove(KEY_LAST_FAIL_MSG)
        if (release != null) {
            ed.putString(KEY_REL_TAG, release.tagName)
                .putString(KEY_REL_VER, release.version)
                .putString(KEY_REL_NOTES, release.releaseNotes)
                .putString(KEY_REL_APK_NAME, release.apkName)
                .putString(KEY_REL_APK_URL, release.apkUrl)
                .putLong(KEY_REL_APK_SIZE, release.apkSizeBytes)
                .putString(KEY_REL_SHA_URL, release.sha256Url.orEmpty())
                .putString(KEY_REL_HTML_URL, release.htmlUrl)
        } else {
            clearCachedRelease(ed)
        }
        ed.apply()
    }

    fun recordCheckFailure(nowMillis: Long, message: String? = null) {
        val ed = prefs.edit().putLong(KEY_LAST_FAIL_MS, nowMillis)
        if (!message.isNullOrBlank()) ed.putString(KEY_LAST_FAIL_MSG, message)
        else ed.remove(KEY_LAST_FAIL_MSG)
        ed.apply()
    }

    fun clearCheckFailure() {
        prefs.edit().remove(KEY_LAST_FAIL_MS).remove(KEY_LAST_FAIL_MSG).apply()
    }

    fun loadCachedRelease(currentVersion: String): GitHubReleaseInfo? {
        val ver = prefs.getString(KEY_REL_VER, null)?.trim().orEmpty()
        val apkUrl = prefs.getString(KEY_REL_APK_URL, null)?.trim().orEmpty()
        val apkName = prefs.getString(KEY_REL_APK_NAME, null)?.trim().orEmpty()
        if (ver.isEmpty() || apkUrl.isEmpty() || apkName.isEmpty()) return null
        if (!AppUpdateParser.isNewerVersion(currentVersion, ver)) {
            clearCachedRelease()
            return null
        }
        return GitHubReleaseInfo(
            tagName = prefs.getString(KEY_REL_TAG, "v$ver").orEmpty().ifBlank { "v$ver" },
            version = ver,
            releaseNotes = prefs.getString(KEY_REL_NOTES, "").orEmpty(),
            apkName = apkName,
            apkUrl = apkUrl,
            apkSizeBytes = prefs.getLong(KEY_REL_APK_SIZE, 0L),
            sha256Url = prefs.getString(KEY_REL_SHA_URL, "").orEmpty().ifBlank { null },
            htmlUrl = prefs.getString(KEY_REL_HTML_URL, "").orEmpty()
        )
    }

    fun clearCachedRelease() {
        val ed = prefs.edit()
        clearCachedRelease(ed)
        ed.apply()
    }

    private fun clearCachedRelease(ed: android.content.SharedPreferences.Editor) {
        ed.remove(KEY_REL_TAG)
            .remove(KEY_REL_VER)
            .remove(KEY_REL_NOTES)
            .remove(KEY_REL_APK_NAME)
            .remove(KEY_REL_APK_URL)
            .remove(KEY_REL_APK_SIZE)
            .remove(KEY_REL_SHA_URL)
            .remove(KEY_REL_HTML_URL)
    }

    companion object {
        private const val PREFS_NAME = "inkhome_app_update"
        private const val KEY_AUTO_CHECK = "auto_check_wifi"
        private const val KEY_LAST_CHECK_MS = "last_check_ms"
        private const val KEY_LAST_FAIL_MS = "last_fail_ms"
        private const val KEY_LAST_FAIL_MSG = "last_fail_msg"
        private const val KEY_REL_TAG = "rel_tag"
        private const val KEY_REL_VER = "rel_ver"
        private const val KEY_REL_NOTES = "rel_notes"
        private const val KEY_REL_APK_NAME = "rel_apk_name"
        private const val KEY_REL_APK_URL = "rel_apk_url"
        private const val KEY_REL_APK_SIZE = "rel_apk_size"
        private const val KEY_REL_SHA_URL = "rel_sha_url"
        private const val KEY_REL_HTML_URL = "rel_html_url"
    }
}
