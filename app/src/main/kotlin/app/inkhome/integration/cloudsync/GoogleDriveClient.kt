package app.inkhome.integration.cloudsync

import java.io.OutputStream

/**
 * Google Drive REST API v3 one-way read-only client.
 *
 * Supports:
 * 1. Shared folder (URL or folder ID) + Google API key (`AIza...`).
 * 2. Private folder (URL or folder ID) + OAuth access token (`Authorization: Bearer <token>`).
 *
 * Never uploads, modifies, or deletes anything in Google Drive.
 */
class GoogleDriveClient(
    private val http: CloudHttpClient,
    private val builtInPublicApiKey: String = "",
    private val androidPackageName: String = "",
    private val androidCertSha1Hex: String = ""
) : CloudProviderClient {

    override fun listBooks(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean
    ): List<CloudRemoteFile> {
        val rootFolderId = CloudInputParser.extractGoogleDriveFolderId(config.remoteFolder)
            ?: throw CloudApiException("Некорректная ссылка или ID папки Google Диска")
        val auth = resolveAuth(config.credential, config.remoteFolder)

        val out = ArrayList<CloudRemoteFile>()
        val queue = ArrayDeque<FolderTask>()
        val visited = HashSet<String>()
        queue.add(FolderTask(folderId = rootFolderId, relativeDir = emptyList(), depth = 0))

        while (queue.isNotEmpty()) {
            if (isCancelled()) throw CloudCancelledException()
            val task = queue.removeFirst()
            if (!visited.add(task.folderId) || task.depth > MAX_DEPTH) continue

            var pageToken: String? = null
            while (true) {
                if (isCancelled()) throw CloudCancelledException()
                val query = "'${task.folderId}' in parents and trashed = false"
                val url = buildString {
                    append(BASE_URL)
                    append("/files?q=")
                    append(urlEncodeUtf8(query))
                    append("&fields=")
                    append(urlEncodeUtf8("nextPageToken,files(id,name,mimeType,size)"))
                    append("&pageSize=")
                    append(PAGE_SIZE)
                    append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                    if (!pageToken.isNullOrBlank()) {
                        append("&pageToken=")
                        append(urlEncodeUtf8(pageToken))
                    }
                    if (auth.apiKeyQuery != null) {
                        append("&key=")
                        append(auth.apiKeyQuery)
                    }
                }
                val resp = http.getText(url, auth.headers, isCancelled)
                checkStatus(resp, auth.usingBuiltInPublicKey)

                val rootObj = parseJsonObject(resp.body)
                val files = rootObj.arr("files")?.items.orEmpty()
                for (entry in files) {
                    val item = entry as? JsonVal.Obj ?: continue
                    val id = item.str("id")?.takeIf { it.isNotBlank() } ?: continue
                    val rawName = item.str("name").orEmpty()
                    val cleanName = CloudInputParser.sanitizeSegment(rawName) ?: continue
                    val mimeType = item.str("mimeType").orEmpty()

                    if (mimeType == FOLDER_MIME) {
                        if (task.depth + 1 <= MAX_DEPTH) {
                            queue.add(
                                FolderTask(
                                    folderId = id,
                                    relativeDir = task.relativeDir + cleanName,
                                    depth = task.depth + 1
                                )
                            )
                        }
                    } else if (!mimeType.startsWith(GOOGLE_APPS_MIME_PREFIX) &&
                        CloudInputParser.isSupportedBookFile(cleanName)
                    ) {
                        val size = item.long("size") ?: -1L
                        if (size <= HttpsUrlCloudHttpClient.MAX_FILE_BYTES) {
                            out += CloudRemoteFile(
                                id = id,
                                relativeDir = task.relativeDir,
                                name = cleanName,
                                size = size,
                                mimeType = mimeType.ifBlank { CloudInputParser.inferMimeType(cleanName) }
                            )
                            if (out.size >= MAX_FILES) return out
                        }
                    }
                }

                pageToken = rootObj.str("nextPageToken")?.takeIf { it.isNotBlank() }
                if (pageToken == null) break
            }
        }
        return out
    }

    override fun listSubfolders(
        config: CloudSyncConfig,
        parentId: String,
        isCancelled: () -> Boolean
    ): List<CloudFolderEntry> {
        val auth = resolveAuth(config.credential, config.remoteFolder)
        val cleanParent = parentId.trim().ifEmpty { "root" }
        val folders = ArrayList<CloudFolderEntry>()
        var pageToken: String? = null
        while (true) {
            if (isCancelled()) throw CloudCancelledException()
            val query = "'$cleanParent' in parents and mimeType = '$FOLDER_MIME' and trashed = false"
            val url = buildString {
                append(BASE_URL)
                append("/files?q=").append(urlEncodeUtf8(query))
                append("&fields=").append(urlEncodeUtf8("nextPageToken,files(id,name)"))
                append("&pageSize=").append(PAGE_SIZE)
                append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                if (!pageToken.isNullOrBlank()) {
                    append("&pageToken=").append(urlEncodeUtf8(pageToken))
                }
                if (auth.apiKeyQuery != null) {
                    append("&key=").append(auth.apiKeyQuery)
                }
            }
            val resp = http.getText(url, auth.headers, isCancelled)
            checkStatus(resp, auth.usingBuiltInPublicKey)
            val rootObj = parseJsonObject(resp.body)
            val files = rootObj.arr("files")?.items.orEmpty()
            for (entry in files) {
                val item = entry as? JsonVal.Obj ?: continue
                val id = item.str("id")?.takeIf { it.isNotBlank() } ?: continue
                val name = CloudInputParser.sanitizeSegment(item.str("name").orEmpty()) ?: continue
                folders += CloudFolderEntry(id = id, name = name)
            }
            pageToken = rootObj.str("nextPageToken")?.takeIf { it.isNotBlank() }
            if (pageToken == null) break
        }
        return folders.sortedBy { it.name.lowercase() }
    }

    override fun downloadBook(
        config: CloudSyncConfig,
        file: CloudRemoteFile,
        output: OutputStream,
        isCancelled: () -> Boolean
    ): Long {
        if (isCancelled()) throw CloudCancelledException()
        val auth = resolveAuth(config.credential, config.remoteFolder)
        val url = buildString {
            append(BASE_URL)
            append("/files/")
            append(urlEncodeUtf8(file.id))
            append("?alt=media&supportsAllDrives=true")
            if (auth.apiKeyQuery != null) {
                append("&key=")
                append(auth.apiKeyQuery)
            }
        }
        return http.downloadTo(url, auth.headers, output, isCancelled)
    }

    private fun resolveAuth(rawCredential: String, remoteFolder: String): DriveAuth {
        val cred = CloudInputParser.cleanCredential(rawCredential)
        if (cred.isEmpty()) {
            val pubKey = builtInPublicApiKey.trim()
            if (pubKey.isNotEmpty() && CloudInputParser.isGoogleDrivePublicLink(remoteFolder)) {
                val headers = LinkedHashMap<String, String>()
                if (androidPackageName.isNotBlank()) headers["X-Android-Package"] = androidPackageName.trim()
                if (androidCertSha1Hex.isNotBlank()) headers["X-Android-Cert"] = androidCertSha1Hex.trim().lowercase()
                return DriveAuth(apiKeyQuery = urlEncodeUtf8(pubKey), headers = headers, usingBuiltInPublicKey = true)
            }
            throw CloudApiException("Для Google Диска войдите через браузер или укажите публичную ссылку на папку")
        }
        return if (CloudInputParser.isGoogleApiKey(cred)) {
            DriveAuth(apiKeyQuery = urlEncodeUtf8(cred), headers = emptyMap(), usingBuiltInPublicKey = false)
        } else {
            DriveAuth(apiKeyQuery = null, headers = mapOf("Authorization" to "Bearer $cred"), usingBuiltInPublicKey = false)
        }
    }

    private fun checkStatus(resp: CloudHttpResponse, usingPublicKey: Boolean) {
        if (resp.statusCode in 200..299) return
        val msg = when {
            usingPublicKey && (resp.statusCode == 403 || resp.statusCode == 404) ->
                "Папка Google Диска недоступна по публичной ссылке (HTTP ${resp.statusCode}). Проверьте, что включён доступ «Все, у кого есть ссылка → Читатель», или войдите в Google через браузер."
            resp.statusCode == 401 -> "Google Диск отклонил токен доступа (HTTP 401)"
            resp.statusCode == 403 -> "Нет доступа к папке Google Диска или неверный API-ключ (HTTP 403)"
            resp.statusCode == 404 -> "Папка не найдена на Google Диске (HTTP 404)"
            resp.statusCode == 429 -> "Превышен лимит запросов Google Диска (HTTP 429). Повторите позже"
            else -> "Ошибка Google Диска (HTTP ${resp.statusCode})"
        }
        throw CloudApiException(msg, resp.statusCode)
    }

    private fun parseJsonObject(body: String): JsonVal.Obj = try {
        CloudJson.parseObject(body)
    } catch (e: Exception) {
        throw CloudApiException("Некорректный ответ Google Диска", cause = e)
    }

    private data class DriveAuth(
        val apiKeyQuery: String?,
        val headers: Map<String, String>,
        val usingBuiltInPublicKey: Boolean
    )

    private data class FolderTask(
        val folderId: String,
        val relativeDir: List<String>,
        val depth: Int
    )

    companion object {
        const val BASE_URL: String = "https://www.googleapis.com/drive/v3"
        const val FOLDER_MIME: String = "application/vnd.google-apps.folder"
        private const val GOOGLE_APPS_MIME_PREFIX = "application/vnd.google-apps."
        private const val PAGE_SIZE = 100
        private const val MAX_DEPTH = 10
        private const val MAX_FILES = 2000
    }
}
