package app.inkhome.integration.cloudsync

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Short-lived IPv4 loopback (`127.0.0.1`) HTTP callback receiver for Google OAuth 2.0
 * Desktop App PKCE sign-in (RFC 8252). Runs strictly on demand during active login,
 * binds only to localhost, handles at most one callback, and closes immediately.
 */
internal class LoopbackOAuthServer(
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS
) {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
        soTimeout = timeoutMs
    }
    private val closed = AtomicBoolean(false)

    val port: Int get() = server.localPort
    val redirectUri: String get() = "http://127.0.0.1:$port$CALLBACK_PATH"

    fun startAsync(
        onCallbackUri: (String) -> Unit,
        onTimeoutOrClosed: () -> Unit = {}
    ) {
        val thread = Thread({
            var delivered = false
            try {
                var attempts = 0
                while (!closed.get() && attempts < MAX_CONNECTIONS) {
                    attempts += 1
                    val socket = server.accept()
                    socket.use { client ->
                        client.soTimeout = SOCKET_READ_TIMEOUT_MS
                        val target = readRequestTarget(client)
                        if (target != null && isCallbackTarget(target)) {
                            val isError = target.contains("error=")
                            writeResponse(
                                client.getOutputStream(),
                                status = "200 OK",
                                html = buildReturnHtml(isError)
                            )
                            delivered = true
                            close()
                            onCallbackUri("http://127.0.0.1:$port$target")
                            return@Thread
                        } else {
                            writeResponse(
                                client.getOutputStream(),
                                status = "404 Not Found",
                                html = "<!doctype html><html><body>Not Found</body></html>"
                            )
                        }
                    }
                }
            } catch (_: SocketTimeoutException) {
                // Expired waiting for browser sign-in
            } catch (_: Exception) {
                // Socket closed or interrupted
            } finally {
                close()
                if (!delivered) {
                    onTimeoutOrClosed()
                }
            }
        }, "InkHome-OAuthLoopback")
        thread.isDaemon = true
        thread.start()
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { server.close() }
        }
    }

    private fun readRequestTarget(socket: java.net.Socket): String? {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
        val requestLine = reader.readLine() ?: return null
        if (requestLine.length > MAX_REQUEST_LINE_CHARS) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2 || parts[0] != "GET") return null
        return parts[1]
    }

    private fun isCallbackTarget(target: String): Boolean {
        return target == CALLBACK_PATH || target.startsWith("$CALLBACK_PATH?")
    }

    private fun writeResponse(output: java.io.OutputStream, status: String, html: String) {
        val bodyBytes = html.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        output.write(headers)
        output.write(bodyBytes)
        output.flush()
    }

    private fun buildReturnHtml(isError: Boolean): String {
        val heading = if (isError) "Вход в Google Диск отменён" else "Вход в Google Диск выполнен"
        val hint = if (isError) {
            "Можно закрыть страницу и вернуться в InkHome."
        } else {
            "Авторизация передана в InkHome. Если приложение не открылось само, нажмите кнопку ниже или кнопку «Назад»."
        }
        return """<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="refresh" content="0;url=$RETURN_DEEP_LINK">
<title>InkHome</title>
<style>
body{font-family:sans-serif;background:#fff;color:#000;margin:32px 24px;line-height:1.45;}
h1{font-size:22px;margin:0 0 12px;}
p{font-size:16px;margin:0 0 24px;}
a.btn{display:inline-block;padding:14px 22px;border:2px solid #000;color:#000;text-decoration:none;font-weight:700;font-size:17px;}
</style>
</head>
<body>
<h1>$heading</h1>
<p>$hint</p>
<a class="btn" href="$RETURN_DEEP_LINK">Вернуться в InkHome</a>
</body>
</html>"""
    }

    companion object {
        const val CALLBACK_PATH: String = "/oauth/google"
        const val RETURN_DEEP_LINK: String = "inkhome://oauth/return"
        private const val DEFAULT_TIMEOUT_MS = 180_000
        private const val SOCKET_READ_TIMEOUT_MS = 5_000
        private const val MAX_CONNECTIONS = 6
        private const val MAX_REQUEST_LINE_CHARS = 4096
    }
}
