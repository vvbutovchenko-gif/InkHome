package app.inkhome.integration.cloudsync

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import app.inkhome.data.catalog.LibraryIO
import app.inkhome.data.catalog.LocalCatalog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface OAuthDelivery {
    data class Completed(val draft: CloudSyncConfig) : OAuthDelivery
    data class Failed(val draft: CloudSyncConfig, val message: String) : OAuthDelivery
}

internal sealed interface FolderBrowseResult {
    data class Loaded(val folders: List<CloudFolderEntry>, val updatedConfig: CloudSyncConfig) : FolderBrowseResult
    data class NetworkUnavailable(val message: String) : FolderBrowseResult
    data class Failure(val message: String) : FolderBrowseResult
}

/**
 * Process-scoped manual cloud sync session (Yandex Disk & Google Drive).
 * Handles browser OAuth 2.0 (Yandex token + Google PKCE/refresh), visual folder
 * browsing, one-way SAF downloads, and local catalog refresh.
 * Zero background services, zero polling, explicit cancellation support.
 */
internal class CloudSyncSession private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val debug = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val store = SharedPrefsCloudSyncStore(appContext)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    private val httpClient = HttpsUrlCloudHttpClient()
    private val yandexClient = YandexDiskClient(httpClient)
    private val googleClient = GoogleDriveClient(
        http = httpClient,
        builtInPublicApiKey = app.inkhome.BuildConfig.GOOGLE_DRIVE_API_KEY,
        androidPackageName = appContext.packageName,
        androidCertSha1Hex = computeSigningCertSha1Hex(appContext)
    )
    private val webDavClient = WebDavClient(httpClient)
    private val engine = CloudSyncEngine(
        yandexClient = yandexClient,
        googleClient = googleClient,
        localTarget = SafLocalSyncTarget(appContext),
        isNetworkAvailable = ::isNetworkConnected,
        refreshCatalog = { uri -> attachAndRefreshCatalogs(listOf(uri)) },
        refreshAccessToken = { cfg, cancel ->
            (refreshCloudAccessTokenDetailed(cfg, cancel) as? CloudTokenRefreshResult.Refreshed)?.config
        },
        refreshCatalogs = ::attachAndRefreshCatalogs,
        refreshTokenDetailed = ::refreshCloudAccessTokenDetailed,
        webDavClient = webDavClient
    )

    private val authLock = Any()
    private var pendingOAuth: OAuthPendingRequest? = null
    private var pendingAuthDraft: CloudSyncConfig? = null
    private var pendingDelivery: OAuthDelivery? = null
    private var authListener: ((OAuthDelivery) -> Unit)? = null
    private var activeLoopbackServer: LoopbackOAuthServer? = null

    init {
        CloudInputParser.hasBuiltInGooglePublicApiKey =
            app.inkhome.BuildConfig.GOOGLE_DRIVE_API_KEY.isNotBlank()
        store.migrateBuiltInCredentialsIfNeeded(
            yandexId = app.inkhome.BuildConfig.YANDEX_CLIENT_ID,
            yandexSecret = app.inkhome.BuildConfig.YANDEX_CLIENT_SECRET,
            googleId = app.inkhome.BuildConfig.GOOGLE_CLIENT_ID,
            googleSecret = app.inkhome.BuildConfig.GOOGLE_CLIENT_SECRET
        )
    }

    fun loadConfig(): CloudSyncConfig = store.load()

    fun loadProviderConfig(provider: CloudProvider): CloudSyncConfig = store.load(provider)

    fun loadAllConfigs(): List<CloudSyncConfig> = store.loadAll()

    fun loadActiveConfigs(): List<CloudSyncConfig> =
        store.loadAll().filter { it.enabled && it.isConfigured }

    fun loadProviderDraft(provider: CloudProvider, base: CloudSyncConfig): CloudSyncConfig =
        store.loadForProvider(provider, base)

    fun saveConfig(config: CloudSyncConfig): String? {
        val err = CloudInputParser.validateConfig(config)
        if (err != null) return err
        store.save(config)
        trace("saved provider=${config.provider.name} enabled=${config.enabled} local=${config.localFolderLabel.ifBlank { "set" }}")
        return null
    }

    fun clearProviderConfig(provider: CloudProvider) {
        store.clearProvider(provider)
        trace("cleared provider=${provider.name}")
    }

    fun saveClientIdOnly(provider: CloudProvider, clientId: String) {
        store.saveClientCredentials(provider, clientId)
    }

    fun saveClientCredentials(provider: CloudProvider, clientId: String, clientSecret: String) {
        store.saveClientCredentials(provider, clientId, clientSecret)
    }

    fun clearConfig() {
        store.clear()
        trace("cleared")
    }

    fun isRunning(): Boolean = running.get()

    fun cancel() {
        cancelled.set(true)
    }

    fun isNetworkConnected(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun setAuthListener(listener: ((OAuthDelivery) -> Unit)?) {
        val delivery = synchronized(authLock) {
            authListener = listener
            if (listener != null) {
                pendingDelivery.also { pendingDelivery = null }
            } else {
                null
            }
        }
        if (delivery != null && listener != null) {
            main.post { listener(delivery) }
        }
    }

    fun hasBuiltInGooglePublicApiKey(): Boolean =
        app.inkhome.BuildConfig.GOOGLE_DRIVE_API_KEY.isNotBlank()

    fun builtInGoogleAndroidClientId(): String = app.inkhome.BuildConfig.GOOGLE_ANDROID_CLIENT_ID.trim()

    fun builtInClientId(provider: CloudProvider): String = when (provider) {
        CloudProvider.YANDEX_DISK -> app.inkhome.BuildConfig.YANDEX_CLIENT_ID.trim()
        CloudProvider.GOOGLE_DRIVE -> builtInGoogleAndroidClientId()
            .ifBlank { app.inkhome.BuildConfig.GOOGLE_CLIENT_ID.trim() }
        CloudProvider.WEBDAV -> ""
    }

    fun effectiveClientId(provider: CloudProvider, config: CloudSyncConfig = store.load(provider)): String =
        config.clientIdFor(provider).trim()
            .ifBlank { store.load(provider).clientIdFor(provider).trim() }
            .ifBlank { builtInClientId(provider) }

    fun effectiveClientSecret(
        provider: CloudProvider,
        config: CloudSyncConfig = store.load(provider),
        activeClientId: String = effectiveClientId(provider, config)
    ): String {
        val cid = activeClientId.trim()
        // Built-in Android Google client and public Yandex PKCE client intentionally use NO client_secret.
        if (provider == CloudProvider.GOOGLE_DRIVE && cid.isNotEmpty() && cid == builtInGoogleAndroidClientId()) {
            return ""
        }
        val builtIn = when (provider) {
            CloudProvider.YANDEX_DISK -> app.inkhome.BuildConfig.YANDEX_CLIENT_SECRET.trim()
            CloudProvider.GOOGLE_DRIVE -> app.inkhome.BuildConfig.GOOGLE_CLIENT_SECRET.trim()
            CloudProvider.WEBDAV -> ""
        }
        return config.clientSecretFor(provider).trim()
            .ifBlank { store.load(provider).clientSecretFor(provider).trim() }
            .ifBlank { builtIn }
    }

    fun pendingYandexCodeDraft(): CloudSyncConfig? = synchronized(authLock) {
        if (pendingOAuth?.provider == CloudProvider.YANDEX_DISK) pendingAuthDraft else null
    }

    fun clearPendingYandexCode() {
        synchronized(authLock) {
            if (pendingOAuth?.provider == CloudProvider.YANDEX_DISK) {
                pendingOAuth = null
                pendingAuthDraft = null
            }
        }
    }

    fun startYandexCodeAuth(clientId: String, draft: CloudSyncConfig): String {
        val (pending, authUrl) = CloudOAuthFlow.startYandexVerificationCodeAuth(clientId)
        val updatedDraft = draft.copy(provider = CloudProvider.YANDEX_DISK, yandexClientId = clientId.trim())
        if (builtInClientId(CloudProvider.YANDEX_DISK).isEmpty()) {
            saveClientIdOnly(CloudProvider.YANDEX_DISK, clientId)
        }
        synchronized(authLock) {
            pendingOAuth = pending
            pendingAuthDraft = updatedDraft
            pendingDelivery = null
        }
        trace("oauth_code_start provider=YANDEX_DISK")
        return authUrl
    }

    fun submitYandexCode(code: String, onDone: (OAuthDelivery) -> Unit) {
        val (pending, draft) = synchronized(authLock) {
            val p = pendingOAuth
            val d = pendingAuthDraft ?: store.load()
            p to d
        }
        if (pending == null || pending.provider != CloudProvider.YANDEX_DISK) {
            main.post { onDone(OAuthDelivery.Failed(draft, "Сначала нажмите «Открыть Яндекс» для получения кода")) }
            return
        }
        worker.execute {
            val exchanged = CloudOAuthFlow.exchangeYandexCode(
                http = httpClient,
                pending = pending,
                rawCode = code,
                clientSecret = effectiveClientSecret(CloudProvider.YANDEX_DISK, draft, pending.clientId)
            )
            val delivery = when (exchanged) {
                is OAuthTokenResult.Success -> {
                    synchronized(authLock) {
                        pendingOAuth = null
                        pendingAuthDraft = null
                    }
                    val nextRefresh = exchanged.refreshToken ?: draft.refreshToken
                    val expiresAt = computeExpiresAtMillis(exchanged.expiresInSeconds)
                    store.saveProviderAuth(
                        provider = CloudProvider.YANDEX_DISK,
                        credential = exchanged.accessToken,
                        refreshToken = nextRefresh,
                        clientId = if (builtInClientId(CloudProvider.YANDEX_DISK).isEmpty()) pending.clientId else "",
                        tokenExpiresAtMillis = expiresAt
                    )
                    trace("oauth_code_exchanged provider=YANDEX_DISK hasRefresh=${exchanged.refreshToken != null}")
                    OAuthDelivery.Completed(
                        draft.copy(
                            provider = CloudProvider.YANDEX_DISK,
                            credential = exchanged.accessToken,
                            refreshToken = nextRefresh,
                            tokenExpiresAtMillis = expiresAt
                        )
                    )
                }
                is OAuthTokenResult.Failure -> {
                    trace("oauth_yandex_code_failed")
                    OAuthDelivery.Failed(draft, exchanged.message)
                }
            }
            main.post { onDone(delivery) }
        }
    }

    fun startBrowserAuth(provider: CloudProvider, clientId: String, draft: CloudSyncConfig): String {
        val oldServer = synchronized(authLock) {
            activeLoopbackServer.also { activeLoopbackServer = null }
        }
        oldServer?.close()

        if (provider == CloudProvider.GOOGLE_DRIVE) {
            val cid = clientId.trim()
            val androidBuiltIn = builtInGoogleAndroidClientId()
            if (androidBuiltIn.isNotEmpty() && cid == androidBuiltIn) {
                val (pending, authUrl) = CloudOAuthFlow.startGoogleAndroidAuth(cid)
                val updatedDraft = draft.copy(provider = CloudProvider.GOOGLE_DRIVE)
                synchronized(authLock) {
                    pendingOAuth = pending
                    pendingAuthDraft = updatedDraft
                    pendingDelivery = null
                }
                trace("oauth_android_start provider=GOOGLE_DRIVE")
                return authUrl
            }

            val server = try {
                LoopbackOAuthServer()
            } catch (_: Exception) {
                throw IllegalStateException("Не удалось открыть локальный порт для входа в Google")
            }
            val (pending, authUrl) = try {
                CloudOAuthFlow.startGoogleLoopbackAuth(cid, server.port)
            } catch (e: Exception) {
                server.close()
                throw e
            }
            val updatedDraft = draft.copy(
                provider = CloudProvider.GOOGLE_DRIVE,
                googleClientId = cid
            )
            saveClientIdOnly(CloudProvider.GOOGLE_DRIVE, cid)
            synchronized(authLock) {
                pendingOAuth = pending
                pendingAuthDraft = updatedDraft
                pendingDelivery = null
                activeLoopbackServer = server
            }
            server.startAsync(
                onCallbackUri = { uri -> handleOAuthCallback(uri) },
                onTimeoutOrClosed = {
                    synchronized(authLock) {
                        if (activeLoopbackServer === server) {
                            activeLoopbackServer = null
                        }
                    }
                }
            )
            trace("oauth_loopback_start provider=GOOGLE_DRIVE")
            return authUrl
        }

        val (pending, authUrl) = CloudOAuthFlow.startAuth(provider, clientId)
        val updatedDraft = draft.copy(provider = provider, yandexClientId = clientId.trim())
        saveClientIdOnly(provider, clientId)
        synchronized(authLock) {
            pendingOAuth = pending
            pendingAuthDraft = updatedDraft
            pendingDelivery = null
        }
        trace("oauth_start provider=${provider.name}")
        return authUrl
    }

    fun handleOAuthCallback(rawUri: String) {
        val (pending, draft, serverToClose) = synchronized(authLock) {
            val p = pendingOAuth
            val d = pendingAuthDraft ?: store.load()
            val s = activeLoopbackServer
            pendingOAuth = null
            activeLoopbackServer = null
            Triple(p, d, s)
        }
        serverToClose?.close()
        val parsed = CloudOAuthFlow.parseCallback(rawUri, pending)
        when (parsed) {
            is OAuthCallbackResult.TokenReady -> {
                val updated = draft.copy(
                    provider = parsed.provider,
                    credential = parsed.accessToken,
                    refreshToken = ""
                )
                store.saveProviderAuth(parsed.provider, parsed.accessToken, "")
                trace("oauth_token_ready provider=${parsed.provider.name}")
                deliverAuth(OAuthDelivery.Completed(updated))
            }
            is OAuthCallbackResult.AuthorizationCode -> {
                val p = pending ?: run {
                    deliverAuth(OAuthDelivery.Failed(draft, "Сессия авторизации истекла"))
                    return
                }
                worker.execute {
                    val exchanged = CloudOAuthFlow.exchangeGoogleCode(
                        http = httpClient,
                        pending = p,
                        code = parsed.code,
                        clientSecret = effectiveClientSecret(CloudProvider.GOOGLE_DRIVE, draft, p.clientId)
                    )
                    val delivery = when (exchanged) {
                        is OAuthTokenResult.Success -> {
                            val nextRefresh = exchanged.refreshToken ?: draft.refreshToken
                            val expiresAt = computeExpiresAtMillis(exchanged.expiresInSeconds)
                            val customIdToSave = if (p.clientId == builtInGoogleAndroidClientId()) "" else p.clientId
                            store.saveProviderAuth(
                                provider = CloudProvider.GOOGLE_DRIVE,
                                credential = exchanged.accessToken,
                                refreshToken = nextRefresh,
                                clientId = customIdToSave,
                                tokenExpiresAtMillis = expiresAt
                            )
                            trace("oauth_code_exchanged provider=GOOGLE_DRIVE hasRefresh=${exchanged.refreshToken != null}")
                            OAuthDelivery.Completed(
                                draft.copy(
                                    provider = CloudProvider.GOOGLE_DRIVE,
                                    credential = exchanged.accessToken,
                                    refreshToken = nextRefresh,
                                    tokenExpiresAtMillis = expiresAt
                                )
                            )
                        }
                        is OAuthTokenResult.Failure -> {
                            trace("oauth_code_failed")
                            OAuthDelivery.Failed(draft, exchanged.message)
                        }
                    }
                    deliverAuth(delivery)
                }
            }
            is OAuthCallbackResult.Error -> {
                trace("oauth_error")
                deliverAuth(OAuthDelivery.Failed(draft, parsed.message))
            }
        }
    }

    private fun deliverAuth(delivery: OAuthDelivery) {
        val listener = synchronized(authLock) {
            pendingAuthDraft = null
            val current = authListener
            if (current == null) {
                pendingDelivery = delivery
            }
            current
        }
        if (listener != null) {
            main.post { listener(delivery) }
        }
    }

    fun loadSubfolders(
        config: CloudSyncConfig,
        parentId: String,
        onResult: (FolderBrowseResult) -> Unit
    ) {
        if (!isNetworkConnected()) {
            onResult(FolderBrowseResult.NetworkUnavailable("Нет подключения к сети. Включите Wi-Fi"))
            return
        }
        worker.execute {
            val client: CloudProviderClient = when (config.provider) {
                CloudProvider.YANDEX_DISK -> yandexClient
                CloudProvider.GOOGLE_DRIVE -> googleClient
                CloudProvider.WEBDAV -> webDavClient
            }
            var active = config
            val result = try {
                if (active.refreshToken.isNotBlank() &&
                    active.tokenExpiresAtMillis > 0L &&
                    System.currentTimeMillis() >= active.tokenExpiresAtMillis - 60_000L
                ) {
                    when (val pre = refreshCloudAccessTokenDetailed(active) { false }) {
                        is CloudTokenRefreshResult.Refreshed -> active = pre.config
                        is CloudTokenRefreshResult.ReauthRequired -> throw CloudApiException(pre.message, 401)
                        is CloudTokenRefreshResult.TransientFailure,
                        CloudTokenRefreshResult.Unavailable -> Unit
                    }
                }
                val folders = try {
                    client.listSubfolders(active, parentId)
                } catch (e: CloudApiException) {
                    if (e.httpStatus == 401) {
                        when (val refreshed = refreshCloudAccessTokenDetailed(active) { false }) {
                            is CloudTokenRefreshResult.Refreshed -> {
                                active = refreshed.config
                                client.listSubfolders(active, parentId)
                            }
                            is CloudTokenRefreshResult.ReauthRequired -> throw CloudApiException(refreshed.message, 401)
                            is CloudTokenRefreshResult.TransientFailure -> throw CloudApiException(refreshed.message, 401)
                            CloudTokenRefreshResult.Unavailable -> throw e
                        }
                    } else {
                        throw e
                    }
                }
                FolderBrowseResult.Loaded(folders, active)
            } catch (e: CloudApiException) {
                FolderBrowseResult.Failure(e.userMessage)
            } catch (_: Exception) {
                FolderBrowseResult.Failure("Не удалось загрузить список папок")
            }
            main.post { onResult(result) }
        }
    }

    fun persistFolderChoice(uri: Uri): Pair<String, String>? {
        if (!DocumentsContract.isTreeUri(uri)) return null
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        return try {
            appContext.contentResolver.takePersistableUriPermission(uri, flags)
            val label = formatFolderLabel(uri)
            uri.toString() to label
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    fun rescanLocalBooks(onDone: (String) -> Unit) {
        LibraryIO.submit {
            val message = try {
                val counts = LocalCatalog.get(appContext).rescan()
                if (counts.offline > 0) {
                    "Проверка завершена. Недоступно папок: ${counts.offline}"
                } else {
                    "Библиотека обновлена (новых: ${counts.added}, изменено: ${counts.updated})"
                }
            } catch (_: Exception) {
                "Ошибка проверки библиотеки"
            }
            main.post { onDone(message) }
        }
    }

    fun startSync(
        onlyProvider: CloudProvider? = null,
        onProgress: (CloudSyncProgress) -> Unit,
        onFinished: (CloudSyncOutcome) -> Unit
    ): Boolean {
        if (!running.compareAndSet(false, true)) return false
        cancelled.set(false)
        val targets = if (onlyProvider != null) {
            listOf(store.load(onlyProvider))
        } else {
            loadActiveConfigs().ifEmpty { listOf(store.load()) }
        }
        trace("start providers=${targets.joinToString(",") { it.provider.name }}")
        worker.execute {
            val outcome = try {
                engine.syncAll(
                    configs = targets,
                    isCancelled = { cancelled.get() },
                    onProgress = { progress ->
                        main.post { onProgress(progress) }
                    }
                )
            } catch (_: Exception) {
                CloudSyncOutcome.Failure("Непредвиденная ошибка синхронизации")
            } finally {
                running.set(false)
            }
            trace("done outcome=${outcome.javaClass.simpleName}")
            main.post { onFinished(outcome) }
        }
        return true
    }

    private fun computeExpiresAtMillis(expiresInSeconds: Long?): Long =
        if (expiresInSeconds != null && expiresInSeconds > 0L) {
            System.currentTimeMillis() + expiresInSeconds * 1000L
        } else {
            0L
        }

    private fun refreshCloudAccessTokenDetailed(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean
    ): CloudTokenRefreshResult {
        if (config.provider == CloudProvider.WEBDAV) {
            return CloudTokenRefreshResult.Unavailable
        }
        val stored = store.load(config.provider)
        val refresh = config.refreshToken.trim().ifEmpty { stored.refreshToken.trim() }
        if (refresh.isEmpty()) {
            if (config.provider == CloudProvider.GOOGLE_DRIVE &&
                !CloudInputParser.isGoogleApiKey(config.credential)
            ) {
                return CloudTokenRefreshResult.ReauthRequired(
                    app.inkhome.i18n.I18n.tr(
                        "Токен Google Диска истёк, а refresh-токен отсутствует. Войдите снова через браузер.",
                        "Google Drive access token expired and no refresh token is saved. Please sign in again."
                    )
                )
            }
            return CloudTokenRefreshResult.Unavailable
        }
        val clientId = effectiveClientId(config.provider, config)
        if (clientId.isEmpty()) {
            return CloudTokenRefreshResult.ReauthRequired(
                app.inkhome.i18n.I18n.tr(
                    "Не задан OAuth Client ID для обновления токена ${config.provider.displayName}. Войдите снова в настройках синхронизации.",
                    "Missing OAuth Client ID to refresh ${config.provider.displayName} token. Sign in again in Sync settings."
                )
            )
        }
        val clientSecret = effectiveClientSecret(config.provider, config, clientId)
        val res = when (config.provider) {
            CloudProvider.YANDEX_DISK -> CloudOAuthFlow.refreshYandexToken(
                http = httpClient,
                clientId = clientId,
                refreshToken = refresh,
                clientSecret = clientSecret,
                isCancelled = isCancelled
            )
            CloudProvider.GOOGLE_DRIVE -> CloudOAuthFlow.refreshGoogleToken(
                http = httpClient,
                clientId = clientId,
                refreshToken = refresh,
                clientSecret = clientSecret,
                isCancelled = isCancelled
            )
            CloudProvider.WEBDAV -> return CloudTokenRefreshResult.Unavailable
        }
        return when (res) {
            is OAuthTokenResult.Success -> {
                val expiresAt = computeExpiresAtMillis(res.expiresInSeconds)
                val updated = config.copy(
                    credential = res.accessToken,
                    refreshToken = res.refreshToken ?: refresh,
                    tokenExpiresAtMillis = expiresAt
                )
                store.saveProviderAuth(
                    provider = config.provider,
                    credential = updated.credential,
                    refreshToken = updated.refreshToken,
                    tokenExpiresAtMillis = expiresAt
                )
                if (store.load().provider == config.provider) {
                    store.save(updated)
                }
                trace("oauth_refreshed provider=${config.provider.name}")
                CloudTokenRefreshResult.Refreshed(updated)
            }
            is OAuthTokenResult.Failure -> {
                trace("oauth_refresh_failed provider=${config.provider.name} invalidGrant=${res.isInvalidGrant}")
                if (res.isInvalidGrant) {
                    CloudTokenRefreshResult.ReauthRequired(res.message)
                } else {
                    CloudTokenRefreshResult.TransientFailure(res.message)
                }
            }
        }
    }

    private fun attachAndRefreshCatalogs(treeUris: List<String>): CatalogRefreshSummary {
        val latch = CountDownLatch(1)
        var summary = CatalogRefreshSummary(updated = false, message = "Не удалось обновить каталог")
        LibraryIO.submit {
            try {
                val catalog = LocalCatalog.get(appContext)
                for (treeUri in treeUris.distinct()) {
                    val parsed = Uri.parse(treeUri)
                    if (DocumentsContract.isTreeUri(parsed)) {
                        runCatching { catalog.attach(parsed) }
                    }
                }
                val counts = catalog.rescan()
                summary = if (counts.offline > 0) {
                    CatalogRefreshSummary(updated = true, message = "Недоступно папок: ${counts.offline}")
                } else {
                    CatalogRefreshSummary(updated = true, message = null)
                }
            } catch (_: Exception) {
                summary = CatalogRefreshSummary(updated = false, message = "Ошибка обновления библиотеки")
            } finally {
                latch.countDown()
            }
        }
        latch.await(30, TimeUnit.SECONDS)
        return summary
    }

    private fun formatFolderLabel(uri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        val afterColon = docId.substringAfter(':', docId).trim('/')
        return afterColon.ifBlank { "Папка устройства" }
    }

    private fun trace(msg: String) {
        if (debug) Log.d(TAG, msg)
    }

    companion object {
        private const val TAG = "InkHomeCloudSync"

        @Volatile
        private var instance: CloudSyncSession? = null

        fun get(context: Context): CloudSyncSession =
            instance ?: synchronized(this) {
                instance ?: CloudSyncSession(context.applicationContext).also { instance = it }
            }

        @Suppress("DEPRECATION")
        private fun computeSigningCertSha1Hex(context: Context): String {
            return runCatching {
                val pm = context.packageManager
                val sigBytes: ByteArray? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val info = pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                    val signingInfo = info.signingInfo
                    val sigs = if (signingInfo?.hasMultipleSigners() == true) {
                        signingInfo.apkContentsSigners
                    } else {
                        signingInfo?.signingCertificateHistory
                    }
                    sigs?.firstOrNull()?.toByteArray()
                } else {
                    val info = pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNATURES)
                    info.signatures?.firstOrNull()?.toByteArray()
                }
                if (sigBytes == null) return ""
                val digest = java.security.MessageDigest.getInstance("SHA-1").digest(sigBytes)
                digest.joinToString("") { "%02x".format(it) }
            }.getOrDefault("")
        }
    }
}
