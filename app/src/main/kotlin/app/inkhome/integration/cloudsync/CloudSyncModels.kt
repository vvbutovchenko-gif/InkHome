package app.inkhome.integration.cloudsync

import app.inkhome.i18n.I18n
import java.net.URI

enum class CloudProvider(private val ruName: String, private val enName: String) {
    YANDEX_DISK("Яндекс Диск", "Yandex Disk"),
    GOOGLE_DRIVE("Google Диск", "Google Drive"),
    WEBDAV("WebDAV", "WebDAV");

    val displayName: String get() = I18n.tr(ruName, enName)
}

/**
 * Persisted one-way cloud sync configuration (Cloud -> local SAF folder).
 * Never logged with raw [credential].
 */
data class CloudSyncConfig(
    val provider: CloudProvider = CloudProvider.YANDEX_DISK,
    val enabled: Boolean = true,
    val remoteFolder: String = "",
    val remoteFolderLabel: String = "",
    val credential: String = "",
    val refreshToken: String = "",
    val yandexClientId: String = "",
    val googleClientId: String = "",
    val yandexClientSecret: String = "",
    val googleClientSecret: String = "",
    val localTreeUri: String = "",
    val localFolderLabel: String = "",
    val tokenExpiresAtMillis: Long = 0L,
    val webDavUrl: String = "",
    val webDavUsername: String = ""
) {
    val isConfigured: Boolean
        get() = remoteFolder.isNotBlank() && localTreeUri.isNotBlank() &&
            CloudInputParser.validateConfig(this) == null

    val hasCredential: Boolean
        get() = if (provider == CloudProvider.WEBDAV) {
            webDavUrl.isNotBlank() && webDavUsername.isNotBlank() && credential.isNotBlank()
        } else {
            CloudInputParser.cleanCredential(credential).isNotEmpty()
        }

    fun clientIdFor(target: CloudProvider = provider): String = when (target) {
        CloudProvider.YANDEX_DISK -> yandexClientId.trim()
        CloudProvider.GOOGLE_DRIVE -> googleClientId.trim()
        CloudProvider.WEBDAV -> ""
    }

    fun clientSecretFor(target: CloudProvider = provider): String = when (target) {
        CloudProvider.YANDEX_DISK -> yandexClientSecret.trim()
        CloudProvider.GOOGLE_DRIVE -> googleClientSecret.trim()
        CloudProvider.WEBDAV -> ""
    }

    fun displayRemoteLabel(): String = when {
        remoteFolderLabel.isNotBlank() -> remoteFolderLabel
        remoteFolder.equals("root", ignoreCase = true) -> I18n.tr("Мой диск", "My Drive")
        CloudInputParser.isYandexPublicLink(remoteFolder) -> I18n.tr("Публичная ссылка", "Public link")
        CloudInputParser.isGoogleDrivePublicLink(remoteFolder) -> I18n.tr("Публичная ссылка Google", "Google public link")
        remoteFolder.isNotBlank() -> remoteFolder
        else -> I18n.tr("не выбрана", "not selected")
    }
}

data class CloudFolderEntry(
    val id: String,
    val name: String
)

data class CloudRemoteFile(
    val id: String,
    val relativeDir: List<String>,
    val name: String,
    val size: Long,
    val mimeType: String,
    val downloadUrl: String? = null
)

data class LocalFileEntry(
    val name: String,
    val size: Long,
    val documentId: String
)

data class CloudSyncProgress(
    val phase: String,
    val completed: Int = 0,
    val total: Int = 0
)

data class ProviderSyncReport(
    val provider: CloudProvider,
    val outcome: CloudSyncOutcome
)

sealed interface CloudSyncOutcome {
    data class Completed(
        val downloaded: Int,
        val skipped: Int,
        val failed: Int,
        val totalFound: Int,
        val catalogUpdated: Boolean,
        val catalogMessage: String? = null,
        val providerReports: List<ProviderSyncReport> = emptyList()
    ) : CloudSyncOutcome

    data class Cancelled(
        val downloaded: Int,
        val skipped: Int
    ) : CloudSyncOutcome

    data class NetworkUnavailable(val message: String) : CloudSyncOutcome
    data class ConfigurationError(val message: String) : CloudSyncOutcome
    data class AuthRequired(val provider: CloudProvider, val message: String) : CloudSyncOutcome
    data class Failure(val message: String) : CloudSyncOutcome
}

sealed interface CloudTokenRefreshResult {
    data class Refreshed(val config: CloudSyncConfig) : CloudTokenRefreshResult
    data class ReauthRequired(val message: String) : CloudTokenRefreshResult
    data class TransientFailure(val message: String) : CloudTokenRefreshResult
    data object Unavailable : CloudTokenRefreshResult
}

class CloudApiException(
    val userMessage: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null
) : RuntimeException(userMessage, cause)

class CloudCancelledException : RuntimeException("Синхронизация отменена")

object CloudInputParser {
    private val BOOK_EXTENSIONS = setOf(
        "epub", "fb2", "pdf", "txt", "djvu", "mobi", "azw3", "rtf", "doc", "docx"
    )
    private val YANDEX_PUBLIC_HOSTS = setOf(
        "disk.yandex.ru", "disk.yandex.com", "disk.yandex.by", "disk.yandex.kz", "yadi.sk"
    )
    private val DRIVE_ID_REGEX = Regex("^[A-Za-z0-9_-]{10,128}$")
    private val DRIVE_URL_FOLDER_REGEX = Regex("/folders/([A-Za-z0-9_-]{10,128})")
    private val DRIVE_URL_ID_PARAM_REGEX = Regex("[?&]id=([A-Za-z0-9_-]{10,128})")

    fun isSupportedBookFile(fileName: String): Boolean {
        val clean = sanitizeSegment(fileName) ?: return false
        val lower = clean.lowercase()
        if (lower.endsWith(".fb2.zip")) return true
        val dot = lower.lastIndexOf('.')
        if (dot <= 0 || dot == lower.lastIndex) return false
        return lower.substring(dot + 1) in BOOK_EXTENSIONS
    }

    fun inferMimeType(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".epub") -> "application/epub+zip"
            lower.endsWith(".fb2") -> "application/x-fb2"
            lower.endsWith(".fb2.zip") -> "application/zip"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".txt") -> "text/plain"
            lower.endsWith(".djvu") -> "image/vnd.djvu"
            lower.endsWith(".rtf") -> "application/rtf"
            else -> "application/octet-stream"
        }
    }

    fun sanitizeSegment(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
        if (trimmed.any { it == '/' || it == '\\' || it < ' ' || it == '\u007F' }) return null
        return trimmed
    }

    fun isYandexPublicLink(input: String): Boolean {
        val trimmed = input.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        if (trimmed.any { it <= ' ' }) return false
        val uri = try { URI(trimmed) } catch (_: Exception) { return false }
        val host = uri.host?.lowercase() ?: return false
        if (host !in YANDEX_PUBLIC_HOSTS) return false
        val path = uri.path.orEmpty()
        return path.startsWith("/d/") && path.length > 3
    }

    fun normalizeYandexPath(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.any { it < ' ' }) return null
        val withoutScheme = when {
            trimmed.startsWith("disk:/", ignoreCase = true) -> trimmed.substring(5)
            trimmed.startsWith("disk:", ignoreCase = true) -> "/" + trimmed.substring(5).trimStart('/')
            else -> trimmed
        }
        if (withoutScheme == "/") return "/"
        val segments = withoutScheme.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return "/"
        val cleaned = segments.map { sanitizeSegment(it) ?: return null }
        return "/" + cleaned.joinToString("/")
    }

    fun extractGoogleDriveFolderId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.any { it <= ' ' }) return null
        if (trimmed.equals("root", ignoreCase = true)) return "root"
        if (DRIVE_ID_REGEX.matches(trimmed)) return trimmed
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val uri = try { URI(trimmed) } catch (_: Exception) { return null }
        val host = uri.host?.lowercase() ?: return null
        if (host != "drive.google.com" && host != "docs.google.com") return null
        DRIVE_URL_FOLDER_REGEX.find(uri.path.orEmpty())?.groupValues?.get(1)?.let { return it }
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        DRIVE_URL_ID_PARAM_REGEX.find(query)?.groupValues?.get(1)?.let { return it }
        return null
    }

    @Volatile
    var hasBuiltInGooglePublicApiKey: Boolean = false

    fun isGoogleDrivePublicLink(input: String): Boolean {
        val trimmed = input.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val id = extractGoogleDriveFolderId(trimmed) ?: return false
        return !id.equals("root", ignoreCase = true)
    }

    fun isGoogleApiKey(credential: String): Boolean = credential.trim().startsWith("AIza")

    fun cleanCredential(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("OAuth ", ignoreCase = true) -> trimmed.substring(6).trim()
            trimmed.startsWith("Bearer ", ignoreCase = true) -> trimmed.substring(7).trim()
            else -> trimmed
        }
    }

    fun normalizeWebDavBaseUrl(input: String): String? {
        val trimmed = input.trim().trimEnd('/')
        if (trimmed.isEmpty() || trimmed.any { it <= ' ' }) return null
        val withScheme = if (!trimmed.contains("://")) "https://$trimmed" else trimmed
        val uri = try { URI(withScheme) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
        val port = if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty().trimEnd('/')
        return "https://${uri.host.lowercase()}$port$path"
    }

    fun normalizeWebDavPath(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return "/"
        return normalizeYandexPath(trimmed)
    }

    fun validateConfig(config: CloudSyncConfig): String? {
        val remote = config.remoteFolder.trim()
        if (remote.isEmpty()) {
            return when (config.provider) {
                CloudProvider.YANDEX_DISK -> "Укажите публичную ссылку или путь к папке на Яндекс Диске"
                CloudProvider.GOOGLE_DRIVE -> "Укажите ссылку или ID папки Google Диска"
                CloudProvider.WEBDAV -> "Укажите путь к папке на WebDAV-сервере (например, / или /Книги)"
            }
        }
        val cred = if (config.provider == CloudProvider.WEBDAV) config.credential else cleanCredential(config.credential)
        if (config.provider != CloudProvider.WEBDAV && cred.any { it <= ' ' }) {
            return "Токен или ключ не должен содержать пробелы и переносы строк"
        }
        when (config.provider) {
            CloudProvider.YANDEX_DISK -> {
                if (isYandexPublicLink(remote)) {
                    // Public Yandex folder needs no token.
                } else {
                    if (remote.startsWith("http://", ignoreCase = true) ||
                        remote.startsWith("https://", ignoreCase = true)
                    ) {
                        return "Для публичной папки Яндекс Диска нужна ссылка вида https://disk.yandex.ru/d/..."
                    }
                    if (normalizeYandexPath(remote) == null) {
                        return "Некорректный путь папки на Яндекс Диске (пример: /Книги)"
                    }
                    if (cred.isEmpty()) {
                        return "Для личной папки Яндекс Диска нужен OAuth-токен (или укажите публичную ссылку https://disk.yandex.ru/d/...)"
                    }
                }
            }
            CloudProvider.GOOGLE_DRIVE -> {
                if (extractGoogleDriveFolderId(remote) == null) {
                    return "Некорректная ссылка или ID папки Google Диска"
                }
                val canUsePublicKey = hasBuiltInGooglePublicApiKey && isGoogleDrivePublicLink(remote)
                if (cred.isEmpty() && !canUsePublicKey) {
                    return "Для Google Диска войдите через браузер (или вставьте публичную ссылку на папку https://drive.google.com/drive/folders/...)"
                }
            }
            CloudProvider.WEBDAV -> {
                if (normalizeWebDavBaseUrl(config.webDavUrl) == null) {
                    return "Укажите корректный HTTPS-адрес WebDAV (например, https://webdav.yandex.ru)"
                }
                if (config.webDavUsername.isBlank() || cred.isBlank()) {
                    return "Укажите логин и пароль приложения для WebDAV"
                }
                if (normalizeWebDavPath(remote) == null) {
                    return "Некорректный путь папки WebDAV (пример: /Книги)"
                }
            }
        }
        if (config.localTreeUri.isBlank()) {
            return "Выберите целевую папку на устройстве"
        }
        if (!config.localTreeUri.startsWith("content://")) {
            return "Некорректная папка устройства"
        }
        return null
    }
}
