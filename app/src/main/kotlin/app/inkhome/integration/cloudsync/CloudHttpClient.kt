package app.inkhome.integration.cloudsync

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class CloudHttpResponse(
    val statusCode: Int,
    val body: String
)

interface CloudHttpClient {
    fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        isCancelled: () -> Boolean = { false }
    ): CloudHttpResponse

    fun postForm(
        url: String,
        formParams: Map<String, String>,
        isCancelled: () -> Boolean = { false }
    ): CloudHttpResponse = throw UnsupportedOperationException("POST form not implemented")

    fun propfind(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
        isCancelled: () -> Boolean = { false }
    ): CloudHttpResponse = throw UnsupportedOperationException("PROPFIND not implemented")

    fun downloadTo(
        url: String,
        headers: Map<String, String> = emptyMap(),
        output: OutputStream,
        isCancelled: () -> Boolean = { false }
    ): Long
}

/**
 * Zero-dependency HTTPS-only HTTP client built on JDK [HttpURLConnection].
 *
 * Security & E-Ink guarantees:
 * - Rejects any non-HTTPS URL (initial request and every redirect).
 * - Strips Authorization header across host redirects so OAuth tokens never leak to CDN hosts.
 * - Explicit connect/read timeouts, bounded response sizes, streaming 8 KB download chunks.
 */
class HttpsUrlCloudHttpClient(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000
) : CloudHttpClient {

    override fun getText(
        url: String,
        headers: Map<String, String>,
        isCancelled: () -> Boolean
    ): CloudHttpResponse {
        val conn = openFollowingHttpsRedirects(url, headers, isCancelled)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = if (stream == null) "" else stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(BUFFER_SIZE)
                var total = 0L
                while (true) {
                    if (isCancelled()) throw CloudCancelledException()
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_JSON_BYTES) {
                        throw CloudApiException("Слишком большой ответ облачного сервера")
                    }
                    out.write(buf, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
            return CloudHttpResponse(code, body)
        } finally {
            conn.disconnect()
        }
    }

    override fun postForm(
        url: String,
        formParams: Map<String, String>,
        isCancelled: () -> Boolean
    ): CloudHttpResponse {
        if (isCancelled()) throw CloudCancelledException()
        parseHttpsHost(url)
        val payload = formParams.entries.joinToString("&") { (k, v) ->
            "${urlEncodeUtf8(k)}=${urlEncodeUtf8(v)}"
        }.toByteArray(Charsets.UTF_8)

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "POST"
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setFixedLengthStreamingMode(payload.size)
        }
        try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = if (stream == null) "" else stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(BUFFER_SIZE)
                var total = 0L
                while (true) {
                    if (isCancelled()) throw CloudCancelledException()
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_JSON_BYTES) {
                        throw CloudApiException("Слишком большой ответ сервера авторизации")
                    }
                    out.write(buf, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
            return CloudHttpResponse(code, body)
        } catch (e: IOException) {
            throw CloudApiException("Ошибка сети при авторизации", cause = e)
        } finally {
            conn.disconnect()
        }
    }

    override fun propfind(
        url: String,
        headers: Map<String, String>,
        body: String,
        isCancelled: () -> Boolean
    ): CloudHttpResponse {
        var currentUrl = url
        var currentHeaders = headers
        val initialHost = parseHttpsHost(url)
        val payload = body.toByteArray(Charsets.UTF_8)

        repeat(MAX_REDIRECTS + 1) { hop ->
            if (isCancelled()) throw CloudCancelledException()
            val uri = try {
                URI(currentUrl)
            } catch (e: Exception) {
                throw CloudApiException("Некорректный адрес WebDAV", cause = e)
            }
            val host = parseHttpsHost(currentUrl)
            val port = if (uri.port > 0) uri.port else 443
            val rawTarget = buildString {
                val p = uri.rawPath.orEmpty().ifEmpty { "/" }
                append(p)
                if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
            }
            val (statusCode, respHeaders, respBody) = executeHttpsRawRequest(
                method = "PROPFIND",
                host = host,
                port = port,
                target = rawTarget,
                headers = currentHeaders.filterKeys {
                    !it.equals("Authorization", ignoreCase = true) || host == initialHost
                },
                payload = payload,
                isCancelled = isCancelled
            )
            if (statusCode in REDIRECT_CODES) {
                val location = respHeaders["location"]
                if (location.isNullOrBlank() || hop >= MAX_REDIRECTS) {
                    throw CloudApiException("Слишком много перенаправлений WebDAV-сервера", httpStatus = statusCode)
                }
                val resolved = uri.resolve(location).toString()
                val nextHost = parseHttpsHost(resolved)
                if (nextHost != initialHost) {
                    currentHeaders = currentHeaders.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                }
                currentUrl = resolved
            } else {
                return CloudHttpResponse(statusCode, respBody)
            }
        }
        throw CloudApiException("Слишком много перенаправлений WebDAV-сервера")
    }

    private fun executeHttpsRawRequest(
        method: String,
        host: String,
        port: Int,
        target: String,
        headers: Map<String, String>,
        payload: ByteArray,
        isCancelled: () -> Boolean
    ): Triple<Int, Map<String, String>, String> {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val socket = (factory.createSocket() as SSLSocket)
        try {
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val params = socket.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            runCatching { params.serverNames = listOf(SNIHostName(host)) }
            socket.sslParameters = params
            socket.startHandshake()

            val reqHead = buildString {
                append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(if (port == 443) host else "$host:$port").append("\r\n")
                append("User-Agent: ").append(USER_AGENT).append("\r\n")
                append("Accept: application/xml, text/xml, */*\r\n")
                append("Connection: close\r\n")
                headers.forEach { (k, v) ->
                    if (k.none { it == '\r' || it == '\n' } && v.none { it == '\r' || it == '\n' }) {
                        append(k).append(": ").append(v).append("\r\n")
                    }
                }
                if (payload.isNotEmpty()) {
                    append("Content-Length: ").append(payload.size).append("\r\n")
                }
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)

            val out = socket.outputStream
            out.write(reqHead)
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()

            val input = BufferedInputStream(socket.inputStream, BUFFER_SIZE)
            val statusLine = readHttpLine(input, isCancelled)
                ?: throw CloudApiException("Пустой ответ WebDAV-сервера")
            val parts = statusLine.split(' ', limit = 3)
            val code = parts.getOrNull(1)?.toIntOrNull()
                ?: throw CloudApiException("Некорректный HTTP-статус WebDAV")

            val respHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = readHttpLine(input, isCancelled) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    respHeaders[k] = v
                }
            }

            val transferEncoding = respHeaders["transfer-encoding"].orEmpty()
            val contentLength = respHeaders["content-length"]?.toLongOrNull()
            val bodyBytes = when {
                transferEncoding.contains("chunked", ignoreCase = true) -> readChunkedBody(input, isCancelled)
                contentLength != null && contentLength >= 0L -> readFixedBody(input, contentLength, isCancelled)
                else -> readUntilEof(input, isCancelled)
            }
            return Triple(code, respHeaders, String(bodyBytes, Charsets.UTF_8))
        } catch (e: CloudCancelledException) {
            throw e
        } catch (e: CloudApiException) {
            throw e
        } catch (e: IOException) {
            throw CloudApiException("Ошибка сети при подключении к WebDAV", cause = e)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readHttpLine(input: InputStream, isCancelled: () -> Boolean): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            if (isCancelled()) throw CloudCancelledException()
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name()).trimEnd('\r')
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.UTF_8)
            }
            if (buf.size() > 16 * 1024) throw CloudApiException("Слишком длинный заголовок WebDAV")
            buf.write(b)
            prev = b
        }
    }

    private fun readChunkedBody(input: InputStream, isCancelled: () -> Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val sizeLine = readHttpLine(input, isCancelled)?.substringBefore(';')?.trim() ?: break
            if (sizeLine.isEmpty()) continue
            val chunkSize = sizeLine.toLongOrNull(16)
                ?: throw CloudApiException("Некорректный chunked-ответ WebDAV")
            if (chunkSize == 0L) break
            var remaining = chunkSize
            while (remaining > 0L) {
                if (isCancelled()) throw CloudCancelledException()
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val r = input.read(buf, 0, toRead)
                if (r < 0) throw CloudApiException("Неполный ответ WebDAV-сервера")
                total += r
                if (total > MAX_JSON_BYTES) throw CloudApiException("Слишком большой ответ WebDAV-сервера")
                out.write(buf, 0, r)
                remaining -= r
            }
            readHttpLine(input, isCancelled) // trailing CRLF
        }
        return out.toByteArray()
    }

    private fun readFixedBody(input: InputStream, length: Long, isCancelled: () -> Boolean): ByteArray {
        if (length > MAX_JSON_BYTES) throw CloudApiException("Слишком большой ответ WebDAV-сервера")
        val out = ByteArrayOutputStream(length.toInt().coerceAtMost(65536))
        val buf = ByteArray(BUFFER_SIZE)
        var remaining = length
        while (remaining > 0L) {
            if (isCancelled()) throw CloudCancelledException()
            val r = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (r < 0) break
            out.write(buf, 0, r)
            remaining -= r
        }
        return out.toByteArray()
    }

    private fun readUntilEof(input: InputStream, isCancelled: () -> Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            if (isCancelled()) throw CloudCancelledException()
            val r = input.read(buf)
            if (r < 0) break
            total += r
            if (total > MAX_JSON_BYTES) throw CloudApiException("Слишком большой ответ WebDAV-сервера")
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    override fun downloadTo(
        url: String,
        headers: Map<String, String>,
        output: OutputStream,
        isCancelled: () -> Boolean
    ): Long {
        val conn = openFollowingHttpsRedirects(url, headers, isCancelled)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw CloudApiException(
                    userMessage = "Не удалось скачать файл (HTTP $code)",
                    httpStatus = code
                )
            }
            val declaredLength = conn.contentLengthLong
            if (declaredLength > MAX_FILE_BYTES) {
                throw CloudApiException("Файл превышает допустимый размер (250 МБ)")
            }
            val input = conn.inputStream ?: throw IOException("Пустой поток ответа")
            return input.use { stream ->
                val buf = ByteArray(BUFFER_SIZE)
                var total = 0L
                while (true) {
                    if (isCancelled()) throw CloudCancelledException()
                    val read = stream.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_FILE_BYTES) {
                        throw CloudApiException("Файл превышает допустимый размер (250 МБ)")
                    }
                    output.write(buf, 0, read)
                }
                output.flush()
                total
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingHttpsRedirects(
        initialUrl: String,
        initialHeaders: Map<String, String>,
        isCancelled: () -> Boolean
    ): HttpURLConnection {
        var currentUrl = initialUrl
        var currentHeaders = initialHeaders
        val initialHost = parseHttpsHost(initialUrl)

        repeat(MAX_REDIRECTS + 1) { hop ->
            if (isCancelled()) throw CloudCancelledException()
            val currentHost = parseHttpsHost(currentUrl)
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
                currentHeaders.forEach { (k, v) ->
                    // Never send Authorization to a different host after redirect.
                    if (!k.equals("Authorization", ignoreCase = true) || currentHost == initialHost) {
                        setRequestProperty(k, v)
                    }
                }
            }
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw CloudApiException("Ошибка сети при обращении к облаку", cause = e)
            }
            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || hop >= MAX_REDIRECTS) {
                    throw CloudApiException("Слишком много перенаправлений облачного сервера", httpStatus = code)
                }
                val resolved = URI(currentUrl).resolve(location).toString()
                val nextHost = parseHttpsHost(resolved)
                if (nextHost != initialHost) {
                    currentHeaders = currentHeaders.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                }
                currentUrl = resolved
            } else {
                return conn
            }
        }
        throw CloudApiException("Слишком много перенаправлений облачного сервера")
    }

    private fun parseHttpsHost(rawUrl: String): String {
        val uri = try {
            URI(rawUrl)
        } catch (e: Exception) {
            throw CloudApiException("Некорректный адрес облачного ресурса", cause = e)
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
            throw CloudApiException("Разрешены только защищённые HTTPS-адреса")
        }
        return uri.host.lowercase()
    }

    companion object {
        private const val USER_AGENT = "InkHome-EInk/1.0"
        private const val BUFFER_SIZE = 8192
        private const val MAX_REDIRECTS = 5
        private const val MAX_JSON_BYTES = 4L * 1024L * 1024L
        const val MAX_FILE_BYTES: Long = 250L * 1024L * 1024L
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
