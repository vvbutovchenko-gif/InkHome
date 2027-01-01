package app.inkhome.integration.cloudsync

import app.inkhome.i18n.I18n
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

internal enum class WebDavPreset(
    private val ruLabel: String,
    private val enLabel: String,
    val baseUrl: String
) {
    YANDEX("Яндекс Диск (WebDAV)", "Yandex Disk (WebDAV)", "https://webdav.yandex.ru"),
    MAIL_RU("Облако Mail.ru", "Mail.ru Cloud", "https://webdav.cloud.mail.ru"),
    CUSTOM("Nextcloud / свой сервер", "Nextcloud / custom server", "");

    val label: String get() = I18n.tr(ruLabel, enLabel)
}

/**
 * Pure-Kotlin read-only WebDAV client (PROPFIND Depth:1 + GET).
 * Works with Yandex Disk WebDAV, Mail.ru Cloud, Nextcloud/OwnCloud, pCloud, and HTTPS NAS servers
 * without requiring any developer console or OAuth client registration.
 */
class WebDavClient(
    private val http: CloudHttpClient
) : CloudProviderClient {

    override fun listSubfolders(
        config: CloudSyncConfig,
        parentId: String,
        isCancelled: () -> Boolean
    ): List<CloudFolderEntry> {
        val baseUrl = CloudInputParser.normalizeWebDavBaseUrl(config.webDavUrl)
            ?: throw CloudApiException("Некорректный адрес WebDAV-сервера")
        val parentPath = CloudInputParser.normalizeWebDavPath(parentId.ifBlank { "/" })
            ?: throw CloudApiException("Некорректный путь папки WebDAV")
        val entries = propfindDir(baseUrl, parentPath, authHeaders(config), isCancelled)
        return entries
            .filter { it.isCollection }
            .map { CloudFolderEntry(id = it.normalizedPath, name = it.displayName) }
            .sortedBy { it.name.lowercase() }
    }

    override fun listBooks(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean
    ): List<CloudRemoteFile> {
        val baseUrl = CloudInputParser.normalizeWebDavBaseUrl(config.webDavUrl)
            ?: throw CloudApiException("Некорректный адрес WebDAV-сервера")
        val rootPath = CloudInputParser.normalizeWebDavPath(config.remoteFolder)
            ?: throw CloudApiException("Некорректный путь папки WebDAV")
        val headers = authHeaders(config)

        val out = ArrayList<CloudRemoteFile>()
        val queue = ArrayDeque<FolderTask>()
        val visited = HashSet<String>()
        queue.add(FolderTask(path = rootPath, relativeDir = emptyList(), depth = 0))

        while (queue.isNotEmpty()) {
            if (isCancelled()) throw CloudCancelledException()
            val task = queue.removeFirst()
            if (!visited.add(task.path) || task.depth > MAX_DEPTH) continue

            val items = propfindDir(baseUrl, task.path, headers, isCancelled)
            for (item in items) {
                if (isCancelled()) throw CloudCancelledException()
                val safeName = CloudInputParser.sanitizeSegment(item.displayName) ?: continue
                if (item.isCollection) {
                    if (task.depth < MAX_DEPTH && queue.size < MAX_FOLDERS) {
                        queue.add(
                            FolderTask(
                                path = item.normalizedPath,
                                relativeDir = task.relativeDir + safeName,
                                depth = task.depth + 1
                            )
                        )
                    }
                } else if (CloudInputParser.isSupportedBookFile(safeName)) {
                    if (out.size >= MAX_BOOKS) return out
                    out.add(
                        CloudRemoteFile(
                            id = item.normalizedPath,
                            relativeDir = task.relativeDir,
                            name = safeName,
                            size = item.size,
                            mimeType = item.mimeType.ifBlank { CloudInputParser.inferMimeType(safeName) },
                            downloadUrl = buildFileUrl(baseUrl, item.normalizedPath)
                        )
                    )
                }
            }
        }
        return out
    }

    override fun downloadBook(
        config: CloudSyncConfig,
        file: CloudRemoteFile,
        output: OutputStream,
        isCancelled: () -> Boolean
    ): Long {
        val baseUrl = CloudInputParser.normalizeWebDavBaseUrl(config.webDavUrl)
            ?: throw CloudApiException("Некорректный адрес WebDAV-сервера")
        val url = file.downloadUrl?.takeIf { it.isNotBlank() } ?: buildFileUrl(baseUrl, file.id)
        return http.downloadTo(
            url = url,
            headers = authHeaders(config),
            output = output,
            isCancelled = isCancelled
        )
    }

    private fun propfindDir(
        baseUrl: String,
        dirPath: String,
        authHeaders: Map<String, String>,
        isCancelled: () -> Boolean
    ): List<DavItem> {
        val url = buildDirUrl(baseUrl, dirPath)
        val headers = authHeaders + mapOf(
            "Depth" to "1",
            "Content-Type" to "application/xml; charset=utf-8"
        )
        val resp = http.propfind(url, headers, PROPFIND_BODY, isCancelled)
        checkStatus(resp)
        return parseMultistatus(resp.body, baseUrl, dirPath)
    }

    internal fun parseMultistatus(xmlBody: String, baseUrl: String, requestedDirPath: String): List<DavItem> {
        if (xmlBody.isBlank()) return emptyList()
        val baseUri = URI(baseUrl)
        val basePrefixPath = decodePath(baseUri.rawPath.orEmpty()).trimEnd('/')
        val expectedSelf = requestedDirPath.trimEnd('/').ifEmpty { "/" }

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { isExpandEntityReferences = false }
        }
        val doc = try {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBody.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            throw CloudApiException("Не удалось разобрать XML-ответ WebDAV-сервера", cause = e)
        }

        val responses = doc.getElementsByTagNameNS("*", "response")
        val result = ArrayList<DavItem>()
        for (i in 0 until responses.length) {
            val el = responses.item(i) as? Element ?: continue
            val rawHref = firstChildText(el, "href")?.trim().orEmpty()
            if (rawHref.isEmpty()) continue

            val decodedFullPath = extractDecodedPathFromHref(rawHref)
            val relativePath = stripBasePrefix(decodedFullPath, basePrefixPath)
            val normalized = relativePath.trimEnd('/').ifEmpty { "/" }
            if (normalized.equals(expectedSelf, ignoreCase = false)) continue

            val prop = findOkPropElement(el) ?: continue
            val resType = firstDescendantElement(prop, "resourcetype")
            val isCollection = (resType != null && firstDescendantElement(resType, "collection") != null) ||
                rawHref.endsWith("/")
            val size = firstChildText(prop, "getcontentlength")?.trim()?.toLongOrNull() ?: -1L
            val mime = firstChildText(prop, "getcontenttype")?.trim().orEmpty()
            val segName = normalized.substringAfterLast('/').trim()
            val displayName = segName.ifEmpty { firstChildText(prop, "displayname")?.trim().orEmpty() }
            if (displayName.isEmpty()) continue

            result.add(
                DavItem(
                    normalizedPath = normalized,
                    displayName = displayName,
                    isCollection = isCollection,
                    size = size,
                    mimeType = mime
                )
            )
        }
        return result
    }

    private fun extractDecodedPathFromHref(rawHref: String): String {
        val rawPath = if (rawHref.startsWith("http://", ignoreCase = true) ||
            rawHref.startsWith("https://", ignoreCase = true)
        ) {
            runCatching { URI(rawHref).rawPath.orEmpty() }.getOrDefault(rawHref)
        } else {
            rawHref.substringBefore('?').substringBefore('#')
        }
        return decodePath(rawPath)
    }

    private fun stripBasePrefix(fullPath: String, basePrefixPath: String): String {
        if (basePrefixPath.isNotEmpty() && fullPath.startsWith(basePrefixPath)) {
            val rem = fullPath.substring(basePrefixPath.length)
            return if (rem.startsWith("/")) rem else "/$rem"
        }
        return if (fullPath.startsWith("/")) fullPath else "/$fullPath"
    }

    private fun decodePath(rawPath: String): String {
        if (rawPath.isEmpty()) return "/"
        return rawPath.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) "" else runCatching {
                URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(seg)
        }.ifEmpty { "/" }
    }

    private fun findOkPropElement(responseEl: Element): Element? {
        val propstats = responseEl.getElementsByTagNameNS("*", "propstat")
        var fallback: Element? = null
        for (i in 0 until propstats.length) {
            val ps = propstats.item(i) as? Element ?: continue
            val prop = firstDescendantElement(ps, "prop") ?: continue
            if (fallback == null) fallback = prop
            val status = firstChildText(ps, "status").orEmpty()
            if (status.contains(" 200")) return prop
        }
        return fallback ?: firstDescendantElement(responseEl, "prop")
    }

    private fun firstDescendantElement(parent: Element, localName: String): Element? {
        val list = parent.getElementsByTagNameNS("*", localName)
        return if (list.length > 0) list.item(0) as? Element else null
    }

    private fun firstChildText(parent: Element, localName: String): String? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE && n.localName.equals(localName, ignoreCase = true)) {
                return n.textContent
            }
        }
        return firstDescendantElement(parent, localName)?.textContent
    }

    private fun authHeaders(config: CloudSyncConfig): Map<String, String> {
        val user = config.webDavUsername.trim()
        val pass = config.credential
        if (user.isEmpty() || pass.isEmpty()) {
            throw CloudApiException("Не указан логин или пароль приложения WebDAV")
        }
        val raw = "$user:$pass".toByteArray(Charsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(raw)
        return mapOf("Authorization" to "Basic $encoded")
    }

    private fun buildDirUrl(baseUrl: String, dirPath: String): String {
        val base = baseUrl.trimEnd('/')
        val encoded = encodePath(dirPath)
        return if (encoded == "/") "$base/" else "$base$encoded/"
    }

    private fun buildFileUrl(baseUrl: String, filePath: String): String {
        val base = baseUrl.trimEnd('/')
        val encoded = encodePath(filePath)
        return "$base$encoded"
    }

    private fun encodePath(path: String): String {
        val clean = path.trim()
        if (clean.isEmpty() || clean == "/") return "/"
        return "/" + clean.split('/').filter { it.isNotEmpty() }.joinToString("/") { urlEncodeUtf8(it) }
    }

    private fun checkStatus(resp: CloudHttpResponse) {
        when (resp.statusCode) {
            in 200..299 -> return
            401, 403 -> throw CloudApiException(
                I18n.tr(
                    "WebDAV отклонил вход (HTTP ${resp.statusCode}). Проверьте логин и пароль приложения.",
                    "WebDAV authentication failed (HTTP ${resp.statusCode}). Check username and app password."
                ),
                httpStatus = resp.statusCode
            )
            404 -> throw CloudApiException(
                I18n.tr(
                    "Папка не найдена на WebDAV-сервере (HTTP 404). Проверьте адрес и путь к папке.",
                    "Folder not found on WebDAV server (HTTP 404). Check server URL and folder path."
                ),
                httpStatus = 404
            )
            else -> throw CloudApiException(
                I18n.tr(
                    "Ошибка WebDAV-сервера (HTTP ${resp.statusCode}).",
                    "WebDAV server error (HTTP ${resp.statusCode})."
                ),
                httpStatus = resp.statusCode
            )
        }
    }

    internal data class DavItem(
        val normalizedPath: String,
        val displayName: String,
        val isCollection: Boolean,
        val size: Long,
        val mimeType: String
    )

    private data class FolderTask(
        val path: String,
        val relativeDir: List<String>,
        val depth: Int
    )

    companion object {
        private const val MAX_DEPTH = 6
        private const val MAX_FOLDERS = 250
        private const val MAX_BOOKS = 1500
        private const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getcontenttype/><d:displayname/></d:prop></d:propfind>"""
    }
}
