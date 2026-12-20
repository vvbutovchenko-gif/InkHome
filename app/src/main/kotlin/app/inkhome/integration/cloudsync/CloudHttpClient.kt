package app.inkhome.integration.cloudsync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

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
