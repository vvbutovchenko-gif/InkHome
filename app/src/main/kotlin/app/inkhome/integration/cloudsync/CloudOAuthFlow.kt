package app.inkhome.integration.cloudsync

import app.inkhome.i18n.I18n
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class OAuthPendingRequest(
    val provider: CloudProvider,
    val clientId: String,
    val state: String,
    val codeVerifier: String,
    val redirectUri: String = ""
)

sealed interface OAuthCallbackResult {
    data class TokenReady(val provider: CloudProvider, val accessToken: String) : OAuthCallbackResult
    data class AuthorizationCode(val provider: CloudProvider, val code: String) : OAuthCallbackResult
    data class Error(val message: String) : OAuthCallbackResult
}

sealed interface OAuthTokenResult {
    data class Success(
        val accessToken: String,
        val refreshToken: String? = null,
        val expiresInSeconds: Long? = null
    ) : OAuthTokenResult

    data class Failure(
        val message: String,
        val isInvalidGrant: Boolean = false
    ) : OAuthTokenResult
}

/**
 * Pure-Kotlin browser OAuth 2.0 helper for Yandex Disk (redirect token flow) and
 * Google Drive (Authorization Code + PKCE S256 with automatic refresh token support).
 *
 * Uses custom redirect URIs (`inkhome://oauth/yandex`, `inkhome://oauth/google`),
 * CSPRNG CSRF `state`, and zero hardcoded application secrets.
 */
object CloudOAuthFlow {
    const val REDIRECT_YANDEX: String = "inkhome://oauth/yandex"
    const val REDIRECT_YANDEX_CODE: String = "https://oauth.yandex.ru/verification_code"
    const val REDIRECT_GOOGLE: String = "inkhome://oauth/google"
    private const val YANDEX_AUTH_ENDPOINT = "https://oauth.yandex.ru/authorize"
    private const val YANDEX_TOKEN_ENDPOINT = "https://oauth.yandex.ru/token"
    private const val GOOGLE_AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val GOOGLE_DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.readonly"

    private val rng = SecureRandom()

    fun redirectUriFor(provider: CloudProvider): String = when (provider) {
        CloudProvider.YANDEX_DISK -> REDIRECT_YANDEX
        CloudProvider.GOOGLE_DRIVE -> REDIRECT_GOOGLE
        CloudProvider.WEBDAV -> ""
    }

    fun googleAndroidRedirectUri(rawClientId: String): String? {
        val cid = rawClientId.trim()
        val suffix = ".apps.googleusercontent.com"
        if (!cid.endsWith(suffix) || cid.length <= suffix.length) return null
        val prefix = cid.substring(0, cid.length - suffix.length)
        if (prefix.any { it <= ' ' || it == '/' || it == ':' }) return null
        return "com.googleusercontent.apps.$prefix:/oauth2redirect"
    }

    fun startGoogleAndroidAuth(
        rawClientId: String,
        stateOverride: String? = null,
        verifierOverride: String? = null
    ): Pair<OAuthPendingRequest, String> {
        val clientId = rawClientId.trim()
        val redirectUri = googleAndroidRedirectUri(clientId)
            ?: throw IllegalArgumentException("Некорректный Android Client ID Google")
        val state = stateOverride ?: randomBase64Url(24)
        val verifier = verifierOverride ?: randomBase64Url(32)
        val challenge = pkceS256(verifier)
        val pending = OAuthPendingRequest(
            provider = CloudProvider.GOOGLE_DRIVE,
            clientId = clientId,
            state = state,
            codeVerifier = verifier,
            redirectUri = redirectUri
        )
        val url = buildString {
            append(GOOGLE_AUTH_ENDPOINT)
            append("?response_type=code")
            append("&client_id=").append(urlEncodeUtf8(clientId))
            append("&redirect_uri=").append(urlEncodeUtf8(redirectUri))
            append("&scope=").append(urlEncodeUtf8(GOOGLE_DRIVE_SCOPE))
            append("&code_challenge=").append(urlEncodeUtf8(challenge))
            append("&code_challenge_method=S256")
            append("&access_type=offline")
            append("&prompt=consent")
            append("&state=").append(urlEncodeUtf8(state))
        }
        return pending to url
    }

    fun startAuth(
        provider: CloudProvider,
        rawClientId: String,
        stateOverride: String? = null,
        verifierOverride: String? = null
    ): Pair<OAuthPendingRequest, String> {
        val clientId = rawClientId.trim()
        require(clientId.isNotEmpty() && clientId.none { it <= ' ' }) {
            "Client ID не указан или содержит пробелы"
        }
        val state = stateOverride ?: randomBase64Url(24)
        val verifier = verifierOverride ?: randomBase64Url(32)
        val pending = OAuthPendingRequest(
            provider = provider,
            clientId = clientId,
            state = state,
            codeVerifier = verifier,
            redirectUri = redirectUriFor(provider)
        )
        val url = when (provider) {
            CloudProvider.YANDEX_DISK -> buildString {
                append(YANDEX_AUTH_ENDPOINT)
                append("?response_type=token")
                append("&client_id=").append(urlEncodeUtf8(clientId))
                append("&redirect_uri=").append(urlEncodeUtf8(REDIRECT_YANDEX))
                append("&state=").append(urlEncodeUtf8(state))
                append("&force_confirm=yes")
            }
            CloudProvider.GOOGLE_DRIVE -> {
                val challenge = pkceS256(verifier)
                buildString {
                    append(GOOGLE_AUTH_ENDPOINT)
                    append("?response_type=code")
                    append("&client_id=").append(urlEncodeUtf8(clientId))
                    append("&redirect_uri=").append(urlEncodeUtf8(REDIRECT_GOOGLE))
                    append("&scope=").append(urlEncodeUtf8(GOOGLE_DRIVE_SCOPE))
                    append("&code_challenge=").append(urlEncodeUtf8(challenge))
                    append("&code_challenge_method=S256")
                    append("&access_type=offline")
                    append("&prompt=consent")
                    append("&state=").append(urlEncodeUtf8(state))
                }
            }
            CloudProvider.WEBDAV -> throw IllegalArgumentException("WebDAV не использует OAuth")
        }
        return pending to url
    }

    fun startGoogleLoopbackAuth(
        rawClientId: String,
        port: Int,
        stateOverride: String? = null,
        verifierOverride: String? = null
    ): Pair<OAuthPendingRequest, String> {
        val clientId = rawClientId.trim()
        require(clientId.isNotEmpty() && clientId.none { it <= ' ' }) {
            "Client ID не указан или содержит пробелы"
        }
        require(port in 1..65535) { "Некорректный порт локального возврата" }
        val state = stateOverride ?: randomBase64Url(24)
        val verifier = verifierOverride ?: randomBase64Url(32)
        val challenge = pkceS256(verifier)
        val redirectUri = "http://127.0.0.1:$port/oauth/google"
        val pending = OAuthPendingRequest(
            provider = CloudProvider.GOOGLE_DRIVE,
            clientId = clientId,
            state = state,
            codeVerifier = verifier,
            redirectUri = redirectUri
        )
        val url = buildString {
            append(GOOGLE_AUTH_ENDPOINT)
            append("?response_type=code")
            append("&client_id=").append(urlEncodeUtf8(clientId))
            append("&redirect_uri=").append(urlEncodeUtf8(redirectUri))
            append("&scope=").append(urlEncodeUtf8(GOOGLE_DRIVE_SCOPE))
            append("&code_challenge=").append(urlEncodeUtf8(challenge))
            append("&code_challenge_method=S256")
            append("&access_type=offline")
            append("&prompt=consent")
            append("&state=").append(urlEncodeUtf8(state))
        }
        return pending to url
    }

    fun parseCallback(rawUri: String, pending: OAuthPendingRequest?): OAuthCallbackResult {
        if (pending == null) {
            return OAuthCallbackResult.Error("Сессия входа не активна. Повторите вход из настроек синхронизации")
        }
        val uri = try {
            URI(rawUri)
        } catch (_: Exception) {
            return OAuthCallbackResult.Error("Некорректный ответ браузера")
        }
        val expectedRedirect = pending.redirectUri.trim()
        if (expectedRedirect.startsWith("http://127.0.0.1:")) {
            val expected = runCatching { URI(expectedRedirect) }.getOrNull()
            if (expected == null ||
                !uri.scheme.equals("http", ignoreCase = true) ||
                uri.host != "127.0.0.1" ||
                uri.port != expected.port ||
                uri.path != expected.path
            ) {
                return OAuthCallbackResult.Error("Неизвестный адрес возврата авторизации")
            }
        } else if (expectedRedirect.startsWith("com.googleusercontent.apps.")) {
            val expected = runCatching { URI(expectedRedirect) }.getOrNull()
            if (expected == null ||
                !uri.scheme.equals(expected.scheme, ignoreCase = true) ||
                uri.path != expected.path
            ) {
                return OAuthCallbackResult.Error("Неизвестный адрес возврата авторизации")
            }
        } else {
            if (!uri.scheme.equals("inkhome", ignoreCase = true) ||
                !uri.host.equals("oauth", ignoreCase = true)
            ) {
                return OAuthCallbackResult.Error("Неизвестный адрес возврата авторизации")
            }
            val expectedPath = when (pending.provider) {
                CloudProvider.YANDEX_DISK -> "/yandex"
                CloudProvider.GOOGLE_DRIVE -> "/google"
                CloudProvider.WEBDAV -> ""
            }
            if (uri.path != expectedPath) {
                return OAuthCallbackResult.Error("Ответ авторизации относится к другому облаку")
            }
        }

        val params = LinkedHashMap<String, String>()
        parseParams(uri.rawQuery, params)
        parseParams(uri.rawFragment, params)

        val returnedState = params["state"]
        if (returnedState != pending.state) {
            return OAuthCallbackResult.Error("Проверка безопасности входа (state) не пройдена. Повторите вход")
        }

        val error = params["error"]
        if (!error.isNullOrBlank()) {
            val desc = params["error_description"]?.takeIf { it.isNotBlank() }
            val msg = if (error == "access_denied") {
                "Вход отменён пользователем"
            } else {
                desc?.let { "Ошибка авторизации: $it" } ?: "Ошибка авторизации ($error)"
            }
            return OAuthCallbackResult.Error(msg)
        }

        return when (pending.provider) {
            CloudProvider.YANDEX_DISK -> {
                val token = params["access_token"]?.trim().orEmpty()
                if (token.isEmpty()) {
                    OAuthCallbackResult.Error("Яндекс не вернул токен доступа")
                } else {
                    OAuthCallbackResult.TokenReady(CloudProvider.YANDEX_DISK, token)
                }
            }
            CloudProvider.GOOGLE_DRIVE -> {
                val code = params["code"]?.trim().orEmpty()
                if (code.isEmpty()) {
                    OAuthCallbackResult.Error("Google не вернул код подтверждения")
                } else {
                    OAuthCallbackResult.AuthorizationCode(CloudProvider.GOOGLE_DRIVE, code)
                }
            }
            CloudProvider.WEBDAV -> OAuthCallbackResult.Error("WebDAV не использует OAuth")
        }
    }

    /**
     * Yandex OAuth 2.0 Authorization Code + PKCE (S256) flow using Yandex's built-in
     * `https://oauth.yandex.ru/verification_code` page (no client_secret required).
     * After login by phone/email, Yandex displays a short confirmation code that the user
     * enters in InkHome to exchange for access_token + refresh_token.
     */
    fun startYandexVerificationCodeAuth(
        rawClientId: String,
        stateOverride: String? = null,
        verifierOverride: String? = null
    ): Pair<OAuthPendingRequest, String> {
        val clientId = rawClientId.trim()
        require(clientId.isNotEmpty() && clientId.none { it <= ' ' }) {
            "Client ID не указан или содержит пробелы"
        }
        val state = stateOverride ?: randomBase64Url(24)
        val verifier = verifierOverride ?: randomBase64Url(32)
        val challenge = pkceS256(verifier)
        val pending = OAuthPendingRequest(
            provider = CloudProvider.YANDEX_DISK,
            clientId = clientId,
            state = state,
            codeVerifier = verifier
        )
        val url = buildString {
            append(YANDEX_AUTH_ENDPOINT)
            append("?response_type=code")
            append("&client_id=").append(urlEncodeUtf8(clientId))
            append("&redirect_uri=").append(urlEncodeUtf8(REDIRECT_YANDEX_CODE))
            append("&code_challenge=").append(urlEncodeUtf8(challenge))
            append("&code_challenge_method=S256")
            append("&force_confirm=yes")
        }
        return pending to url
    }

    fun exchangeYandexCode(
        http: CloudHttpClient,
        pending: OAuthPendingRequest,
        rawCode: String,
        clientSecret: String = "",
        isCancelled: () -> Boolean = { false }
    ): OAuthTokenResult {
        val code = rawCode.filterNot { it.isWhitespace() }
        if (code.isEmpty() || code.any { it < '!' || it > '~' }) {
            return OAuthTokenResult.Failure("Введите код подтверждения Яндекса (латинские буквы и цифры)")
        }
        val params = linkedMapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to pending.clientId,
            "redirect_uri" to REDIRECT_YANDEX_CODE,
            "code_verifier" to pending.codeVerifier
        )
        val secret = clientSecret.trim()
        if (secret.isNotEmpty()) params["client_secret"] = secret
        val resp = try {
            http.postForm(
                url = YANDEX_TOKEN_ENDPOINT,
                formParams = params,
                isCancelled = isCancelled
            )
        } catch (e: CloudApiException) {
            return OAuthTokenResult.Failure(e.userMessage)
        } catch (_: Exception) {
            return OAuthTokenResult.Failure("Не удалось подтвердить код Яндекса")
        }
        return parseTokenResponse(resp, "Яндекс")
    }

    fun refreshYandexToken(
        http: CloudHttpClient,
        clientId: String,
        refreshToken: String,
        clientSecret: String = "",
        isCancelled: () -> Boolean = { false }
    ): OAuthTokenResult {
        if (clientId.isBlank() || refreshToken.isBlank()) {
            return OAuthTokenResult.Failure("Нет данных для обновления токена Яндекс Диска")
        }
        val params = linkedMapOf(
            "grant_type" to "refresh_token",
            "client_id" to clientId.trim(),
            "refresh_token" to refreshToken.trim()
        )
        val secret = clientSecret.trim()
        if (secret.isNotEmpty()) params["client_secret"] = secret
        val resp = try {
            http.postForm(
                url = YANDEX_TOKEN_ENDPOINT,
                formParams = params,
                isCancelled = isCancelled
            )
        } catch (e: CloudApiException) {
            return OAuthTokenResult.Failure(e.userMessage)
        } catch (_: Exception) {
            return OAuthTokenResult.Failure("Не удалось обновить токен Яндекс Диска")
        }
        return parseTokenResponse(resp, "Яндекс")
    }

    fun exchangeGoogleCode(
        http: CloudHttpClient,
        pending: OAuthPendingRequest,
        code: String,
        clientSecret: String = "",
        isCancelled: () -> Boolean = { false }
    ): OAuthTokenResult {
        val params = linkedMapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to pending.clientId,
            "redirect_uri" to pending.redirectUri.ifBlank { REDIRECT_GOOGLE },
            "code_verifier" to pending.codeVerifier
        )
        val secret = clientSecret.trim()
        if (secret.isNotEmpty()) params["client_secret"] = secret
        val resp = try {
            http.postForm(
                url = GOOGLE_TOKEN_ENDPOINT,
                formParams = params,
                isCancelled = isCancelled
            )
        } catch (e: CloudApiException) {
            return OAuthTokenResult.Failure(e.userMessage)
        } catch (_: Exception) {
            return OAuthTokenResult.Failure("Не удалось завершить вход в Google Диск")
        }
        return parseTokenResponse(resp, "Google")
    }

    fun refreshGoogleToken(
        http: CloudHttpClient,
        clientId: String,
        refreshToken: String,
        clientSecret: String = "",
        isCancelled: () -> Boolean = { false }
    ): OAuthTokenResult {
        if (clientId.isBlank() || refreshToken.isBlank()) {
            return OAuthTokenResult.Failure("Нет данных для обновления токена Google Диска")
        }
        val params = linkedMapOf(
            "grant_type" to "refresh_token",
            "client_id" to clientId.trim(),
            "refresh_token" to refreshToken.trim()
        )
        val secret = clientSecret.trim()
        if (secret.isNotEmpty()) params["client_secret"] = secret
        val resp = try {
            http.postForm(
                url = GOOGLE_TOKEN_ENDPOINT,
                formParams = params,
                isCancelled = isCancelled
            )
        } catch (e: CloudApiException) {
            return OAuthTokenResult.Failure(e.userMessage)
        } catch (_: Exception) {
            return OAuthTokenResult.Failure("Не удалось обновить токен Google Диска")
        }
        return parseTokenResponse(resp, "Google")
    }

    private fun parseTokenResponse(resp: CloudHttpResponse, serviceName: String): OAuthTokenResult {
        if (resp.statusCode !in 200..299) {
            val errObj = runCatching { CloudJson.parseObject(resp.body) }.getOrNull()
            val errCode = errObj?.str("error")?.trim().orEmpty()
            val errDesc = errObj?.str("error_description")?.trim().orEmpty()
            if (errCode.equals("invalid_grant", ignoreCase = true)) {
                val hint = if (serviceName == "Google") {
                    I18n.tr(
                        "Сессия Google Диска истекла или отозвана (invalid_grant). Войдите снова через браузер. " +
                            "Если в Google Cloud Console статус OAuth — Testing, токен истекает каждые 7 дней (переведите в Production).",
                        "Google Drive session expired or was revoked (invalid_grant). Please sign in again. " +
                            "Note: Google Cloud OAuth apps in Testing mode expire refresh tokens every 7 days (publish to Production)."
                    )
                } else {
                    I18n.tr(
                        "Сессия $serviceName истекла или отозвана (invalid_grant). Войдите снова через браузер.",
                        "$serviceName session expired or was revoked (invalid_grant). Please sign in again."
                    )
                }
                return OAuthTokenResult.Failure(hint, isInvalidGrant = true)
            }
            val detail = listOf(errCode, errDesc).filter { it.isNotBlank() }.joinToString(": ")
            val msg = if (detail.isNotEmpty()) {
                "$serviceName: $detail (HTTP ${resp.statusCode})"
            } else {
                "$serviceName отклонил обмен кода (HTTP ${resp.statusCode})"
            }
            return OAuthTokenResult.Failure(msg, isInvalidGrant = false)
        }
        val obj = try {
            CloudJson.parseObject(resp.body)
        } catch (_: Exception) {
            return OAuthTokenResult.Failure("Некорректный ответ сервера авторизации $serviceName")
        }
        val access = obj.str("access_token")?.trim().orEmpty()
        if (access.isEmpty()) {
            return OAuthTokenResult.Failure("$serviceName не вернул токен доступа")
        }
        val refresh = obj.str("refresh_token")?.trim()?.takeIf { it.isNotEmpty() }
        val expiresIn = obj.long("expires_in")?.takeIf { it > 0L }
        return OAuthTokenResult.Success(
            accessToken = access,
            refreshToken = refresh,
            expiresInSeconds = expiresIn
        )
    }

    fun pkceS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun randomBase64Url(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        rng.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun parseParams(raw: String?, out: MutableMap<String, String>) {
        if (raw.isNullOrBlank()) return
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedVal = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            out[decodedKey] = decodedVal
        }
    }
}
