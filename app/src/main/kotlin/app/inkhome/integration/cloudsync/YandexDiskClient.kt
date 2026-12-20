package app.inkhome.integration.cloudsync

import java.io.OutputStream
import java.net.URLEncoder

interface CloudProviderClient {
    fun listBooks(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean = { false }
    ): List<CloudRemoteFile>

    fun listSubfolders(
        config: CloudSyncConfig,
        parentId: String,
        isCancelled: () -> Boolean = { false }
    ): List<CloudFolderEntry> = emptyList()

    fun downloadBook(
        config: CloudSyncConfig,
        file: CloudRemoteFile,
        output: OutputStream,
        isCancelled: () -> Boolean = { false }
    ): Long
}

internal fun urlEncodeUtf8(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/**
 * Yandex Disk REST API v1 one-way read-only client.
 *
 * Supports:
 * 1. Public folder links (`https://disk.yandex.ru/d/...` / `https://yadi.sk/d/...`) with no token.
 * 2. Private folders (`/Книги`, `disk:/Книги`) with an OAuth token (`Authorization: OAuth <token>`).
 *
 * Never uploads, modifies, or deletes anything in Yandex Disk.
 */
class YandexDiskClient(
    private val http: CloudHttpClient
) : CloudProviderClient {

    override fun listBooks(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean
    ): List<CloudRemoteFile> {
        val remote = config.remoteFolder.trim()
        val isPublic = CloudInputParser.isYandexPublicLink(remote)
        val headers = if (isPublic) {
            emptyMap()
        } else {
            val token = CloudInputParser.cleanCredential(config.credential)
            if (token.isEmpty()) throw CloudApiException("Не указан OAuth-токен Яндекс Диска")
            mapOf("Authorization" to "OAuth $token")
        }
        val rootPath = if (isPublic) "/" else {
            CloudInputParser.normalizeYandexPath(remote)
                ?: throw CloudApiException("Некорректный путь на Яндекс Диске")
        }

        val out = ArrayList<CloudRemoteFile>()
        val queue = ArrayDeque<FolderTask>()
        val visited = HashSet<String>()
        queue.add(FolderTask(apiPath = rootPath, relativeDir = emptyList(), depth = 0))

        while (queue.isNotEmpty()) {
            if (isCancelled()) throw CloudCancelledException()
            val task = queue.removeFirst()
            if (!visited.add(task.apiPath) || task.depth > MAX_DEPTH) continue

            var offset = 0
            while (true) {
                if (isCancelled()) throw CloudCancelledException()
                val url = if (isPublic) {
                    "$BASE_URL/public/resources?public_key=${urlEncodeUtf8(remote)}" +
                        "&path=${urlEncodeUtf8(task.apiPath)}&limit=$PAGE_LIMIT&offset=$offset"
                } else {
                    "$BASE_URL/resources?path=${urlEncodeUtf8(task.apiPath)}&limit=$PAGE_LIMIT&offset=$offset"
                }
                val resp = http.getText(url, headers, isCancelled)
                checkStatus(resp)

                val rootObj = parseJsonObject(resp.body)
                val type = rootObj.str("type")
                if (type == "file" && task.depth == 0) {
                    throw CloudApiException("Указан отдельный файл, а не папка на Яндекс Диске")
                }
                val embedded = rootObj.obj("_embedded") ?: break
                val items = embedded.arr("items")?.items.orEmpty()
                if (items.isEmpty()) break

                for (entry in items) {
                    val item = entry as? JsonVal.Obj ?: continue
                    val itemType = item.str("type").orEmpty()
                    val rawName = item.str("name").orEmpty()
                    val cleanName = CloudInputParser.sanitizeSegment(rawName) ?: continue
                    val itemPath = item.str("path").orEmpty().ifBlank {
                        if (task.apiPath == "/") "/$cleanName" else "${task.apiPath}/$cleanName"
                    }
                    when (itemType) {
                        "dir" -> {
                            if (task.depth + 1 <= MAX_DEPTH) {
                                queue.add(
                                    FolderTask(
                                        apiPath = itemPath,
                                        relativeDir = task.relativeDir + cleanName,
                                        depth = task.depth + 1
                                    )
                                )
                            }
                        }
                        "file" -> {
                            if (CloudInputParser.isSupportedBookFile(cleanName)) {
                                val size = item.long("size") ?: -1L
                                if (size <= HttpsUrlCloudHttpClient.MAX_FILE_BYTES) {
                                    out += CloudRemoteFile(
                                        id = itemPath,
                                        relativeDir = task.relativeDir,
                                        name = cleanName,
                                        size = size,
                                        mimeType = item.str("mime_type")
                                            ?.takeIf { it.isNotBlank() }
                                            ?: CloudInputParser.inferMimeType(cleanName),
                                        downloadUrl = item.str("file")?.takeIf { it.startsWith("https://", ignoreCase = true) }
                                    )
                                    if (out.size >= MAX_FILES) return out
                                }
                            }
                        }
                    }
                }

                val total = embedded.long("total") ?: items.size.toLong()
                offset += items.size
                if (offset >= total || items.size < PAGE_LIMIT) break
            }
        }
        return out
    }

    override fun listSubfolders(
        config: CloudSyncConfig,
        parentId: String,
        isCancelled: () -> Boolean
    ): List<CloudFolderEntry> {
        val remote = config.remoteFolder.trim()
        val isPublic = CloudInputParser.isYandexPublicLink(remote)
        val headers = if (isPublic) {
            emptyMap()
        } else {
            val token = CloudInputParser.cleanCredential(config.credential)
            if (token.isEmpty()) throw CloudApiException("Сначала выполните вход в Яндекс Диск")
            mapOf("Authorization" to "OAuth $token")
        }
        val cleanParent = CloudInputParser.normalizeYandexPath(parentId.ifBlank { "/" }) ?: "/"
        val folders = ArrayList<CloudFolderEntry>()
        var offset = 0
        while (true) {
            if (isCancelled()) throw CloudCancelledException()
            val url = if (isPublic) {
                "$BASE_URL/public/resources?public_key=${urlEncodeUtf8(remote)}" +
                    "&path=${urlEncodeUtf8(cleanParent)}&limit=$PAGE_LIMIT&offset=$offset"
            } else {
                "$BASE_URL/resources?path=${urlEncodeUtf8(cleanParent)}&limit=$PAGE_LIMIT&offset=$offset"
            }
            val resp = http.getText(url, headers, isCancelled)
            checkStatus(resp)
            val embedded = parseJsonObject(resp.body).obj("_embedded") ?: break
            val items = embedded.arr("items")?.items.orEmpty()
            if (items.isEmpty()) break
            for (entry in items) {
                val item = entry as? JsonVal.Obj ?: continue
                if (item.str("type") != "dir") continue
                val cleanName = CloudInputParser.sanitizeSegment(item.str("name").orEmpty()) ?: continue
                val itemPath = item.str("path").orEmpty().ifBlank {
                    if (cleanParent == "/") "/$cleanName" else "$cleanParent/$cleanName"
                }
                val normalized = CloudInputParser.normalizeYandexPath(itemPath) ?: continue
                folders += CloudFolderEntry(id = normalized, name = cleanName)
            }
            val total = embedded.long("total") ?: items.size.toLong()
            offset += items.size
            if (offset >= total || items.size < PAGE_LIMIT) break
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
        val remote = config.remoteFolder.trim()
        val isPublic = CloudInputParser.isYandexPublicLink(remote)
        val headers = if (isPublic) {
            emptyMap()
        } else {
            val token = CloudInputParser.cleanCredential(config.credential)
            if (token.isEmpty()) throw CloudApiException("Не указан OAuth-токен Яндекс Диска")
            mapOf("Authorization" to "OAuth $token")
        }

        val href = file.downloadUrl ?: run {
            val linkUrl = if (isPublic) {
                "$BASE_URL/public/resources/download?public_key=${urlEncodeUtf8(remote)}" +
                    "&path=${urlEncodeUtf8(file.id)}"
            } else {
                "$BASE_URL/resources/download?path=${urlEncodeUtf8(file.id)}"
            }
            val resp = http.getText(linkUrl, headers, isCancelled)
            checkStatus(resp)
            parseJsonObject(resp.body).str("href")
                ?.takeIf { it.startsWith("https://", ignoreCase = true) }
                ?: throw CloudApiException("Яндекс Диск не вернул защищённую ссылку на скачивание")
        }
        // Direct download URLs are pre-signed CDN URLs — do not attach OAuth token.
        return http.downloadTo(href, emptyMap(), output, isCancelled)
    }

    private fun checkStatus(resp: CloudHttpResponse) {
        if (resp.statusCode in 200..299) return
        val msg = when (resp.statusCode) {
            401 -> "Яндекс Диск отклонил OAuth-токен (HTTP 401)"
            403 -> "Нет доступа к папке на Яндекс Диске (HTTP 403)"
            404 -> "Папка не найдена на Яндекс Диске (HTTP 404)"
            429 -> "Превышен лимит запросов Яндекс Диска (HTTP 429). Повторите позже"
            else -> "Ошибка Яндекс Диска (HTTP ${resp.statusCode})"
        }
        throw CloudApiException(msg, resp.statusCode)
    }

    private fun parseJsonObject(body: String): JsonVal.Obj = try {
        CloudJson.parseObject(body)
    } catch (e: Exception) {
        throw CloudApiException("Некорректный ответ Яндекс Диска", cause = e)
    }

    private data class FolderTask(
        val apiPath: String,
        val relativeDir: List<String>,
        val depth: Int
    )

    companion object {
        const val BASE_URL: String = "https://cloud-api.yandex.net/v1/disk"
        private const val PAGE_LIMIT = 100
        private const val MAX_DEPTH = 10
        private const val MAX_FILES = 2000
    }
}
