package app.inkhome.integration.update

import app.inkhome.integration.cloudsync.CloudJson
import app.inkhome.integration.cloudsync.JsonVal
import java.net.URI
import java.util.Locale

internal data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val REGEX = Regex("""^v?(\d+)\.(\d+)(?:\.(\d+))?(?:[-+].*)?$""", RegexOption.IGNORE_CASE)

        fun parse(raw: String): SemVer? {
            val clean = raw.trim()
            val m = REGEX.matchEntire(clean) ?: return null
            val major = m.groupValues[1].toIntOrNull() ?: return null
            val minor = m.groupValues[2].toIntOrNull() ?: return null
            val patch = m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null
            return SemVer(major, minor, patch)
        }
    }
}

internal data class GitHubReleaseInfo(
    val tagName: String,
    val version: String,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val sha256Url: String?,
    val htmlUrl: String
)

internal sealed interface UpdateBadge {
    data object UpToDate : UpdateBadge
    data class Available(val version: String) : UpdateBadge
    data object CheckFailed : UpdateBadge
}

internal sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val checkedAtMillis: Long) : AppUpdateState
    data class UpdateAvailable(val release: GitHubReleaseInfo, val checkedAtMillis: Long) : AppUpdateState
    data class Downloading(
        val release: GitHubReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : AppUpdateState
    data class ReadyToInstall(val release: GitHubReleaseInfo, val apkPath: String) : AppUpdateState
    data class Error(
        val message: String,
        val knownRelease: GitHubReleaseInfo? = null,
        val silent: Boolean = false
    ) : AppUpdateState
}

internal object UpdateBadgeResolver {
    fun resolve(
        state: AppUpdateState,
        availableRelease: GitHubReleaseInfo?,
        autoCheckEnabled: Boolean,
        wifiActive: Boolean
    ): UpdateBadge {
        if (availableRelease != null) return UpdateBadge.Available(availableRelease.version)
        if (state is AppUpdateState.Error) {
            if (!state.silent) return UpdateBadge.CheckFailed
            if (autoCheckEnabled && wifiActive) return UpdateBadge.CheckFailed
        }
        return UpdateBadge.UpToDate
    }
}

internal object AppUpdateParser {
    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    fun isTrustedHttpsUrl(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (host.isEmpty()) return false
        return host in ALLOWED_HOSTS || host.endsWith(".githubusercontent.com")
    }

    fun isNewerVersion(currentVersion: String, candidateVersion: String): Boolean {
        val current = SemVer.parse(currentVersion) ?: return false
        val candidate = SemVer.parse(candidateVersion) ?: return false
        return candidate > current
    }

    fun parseLatestRelease(jsonText: String): GitHubReleaseInfo? {
        val root = runCatching { CloudJson.parseObject(jsonText) }.getOrNull() ?: return null
        val isDraft = (root.map["draft"] as? JsonVal.Bool)?.value == true
        val isPre = (root.map["prerelease"] as? JsonVal.Bool)?.value == true
        if (isDraft || isPre) return null
        val tagName = root.str("tag_name")?.trim().orEmpty()
        val parsedVer = SemVer.parse(tagName) ?: return null
        val htmlUrl = root.str("html_url")?.trim().orEmpty()
        val body = root.str("body")?.trim().orEmpty()
        val assets = root.arr("assets")?.items ?: return null

        var apkName = ""
        var apkUrl = ""
        var apkSize = 0L
        var shaUrl: String? = null

        for (rawItem in assets) {
            val item = rawItem as? JsonVal.Obj ?: continue
            val name = item.str("name")?.trim().orEmpty()
            val url = item.str("browser_download_url")?.trim().orEmpty()
            if (!isTrustedHttpsUrl(url)) continue
            val lower = name.lowercase(Locale.ROOT)
            if (lower.endsWith(".apk") && !lower.endsWith(".apk.sha256")) {
                if (apkUrl.isEmpty() || lower.contains("release")) {
                    apkName = name
                    apkUrl = url
                    apkSize = (item.long("size") ?: 0L).coerceAtLeast(0L)
                }
            } else if (lower.endsWith(".apk.sha256") || lower.endsWith(".sha256")) {
                if (shaUrl == null || lower.contains("release")) {
                    shaUrl = url
                }
            }
        }
        if (apkUrl.isEmpty() || apkName.isEmpty()) return null
        return GitHubReleaseInfo(
            tagName = tagName,
            version = parsedVer.toString(),
            releaseNotes = body,
            apkName = apkName,
            apkUrl = apkUrl,
            apkSizeBytes = apkSize,
            sha256Url = shaUrl,
            htmlUrl = htmlUrl
        )
    }

    fun parseSha256(text: String): String? {
        val match = Regex("""\b([a-fA-F0-9]{64})\b""").find(text) ?: return null
        return match.groupValues[1].lowercase(Locale.ROOT)
    }
}
