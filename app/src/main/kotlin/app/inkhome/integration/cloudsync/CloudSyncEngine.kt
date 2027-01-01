package app.inkhome.integration.cloudsync

import java.io.OutputStream

interface LocalSyncTarget {
    fun hasWriteAccess(treeUri: String): Boolean
    fun listFiles(treeUri: String, relativeDir: List<String>): List<LocalFileEntry>
    fun writeFile(
        treeUri: String,
        relativeDir: List<String>,
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Long
    ): Boolean
}

data class CatalogRefreshSummary(
    val updated: Boolean,
    val message: String? = null
)

/**
 * Strictly one-way additive cloud sync engine (Cloud folder -> Local SAF folder).
 *
 * Guarantees:
 * - Never deletes or modifies cloud files.
 * - Never deletes local files.
 * - Skips already-present local files with matching name & size.
 * - Triggers local catalog refresh ONCE after at least one confirmed downloaded book.
 */
class CloudSyncEngine(
    private val yandexClient: CloudProviderClient,
    private val googleClient: CloudProviderClient,
    private val localTarget: LocalSyncTarget,
    private val isNetworkAvailable: () -> Boolean,
    private val refreshCatalog: (treeUri: String) -> CatalogRefreshSummary,
    private val refreshAccessToken: ((CloudSyncConfig, () -> Boolean) -> CloudSyncConfig?)? = null,
    private val refreshCatalogs: ((treeUris: List<String>) -> CatalogRefreshSummary)? = null,
    private val refreshTokenDetailed: ((CloudSyncConfig, () -> Boolean) -> CloudTokenRefreshResult)? = null,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val webDavClient: CloudProviderClient? = null
) {
    fun syncAll(
        configs: List<CloudSyncConfig>,
        isCancelled: () -> Boolean = { false },
        onProgress: (CloudSyncProgress) -> Unit = {}
    ): CloudSyncOutcome {
        if (configs.isEmpty()) {
            return CloudSyncOutcome.ConfigurationError("Нет включённых облачных папок для синхронизации")
        }
        if (configs.size == 1) {
            return sync(configs.first(), isCancelled, onProgress)
        }
        if (!isNetworkAvailable()) {
            return CloudSyncOutcome.NetworkUnavailable(
                "Нет подключения к сети. Включите Wi-Fi для синхронизации"
            )
        }

        val reports = mutableListOf<ProviderSyncReport>()
        val downloadedUris = linkedSetOf<String>()
        var totalDownloaded = 0
        var totalSkipped = 0
        var totalFailed = 0
        var totalFound = 0
        var anyCompleted = false

        for (cfg in configs) {
            if (isCancelled()) {
                return CloudSyncOutcome.Cancelled(downloaded = totalDownloaded, skipped = totalSkipped)
            }
            val single = sync(
                config = cfg,
                isCancelled = isCancelled,
                onProgress = { p ->
                    val phase = if (p.phase.contains(cfg.provider.displayName)) {
                        p.phase
                    } else {
                        "${cfg.provider.displayName} · ${p.phase}"
                    }
                    onProgress(p.copy(phase = phase))
                },
                refreshCatalogOnComplete = false
            )
            when (single) {
                is CloudSyncOutcome.Cancelled -> {
                    return CloudSyncOutcome.Cancelled(
                        downloaded = totalDownloaded + single.downloaded,
                        skipped = totalSkipped + single.skipped
                    )
                }
                is CloudSyncOutcome.Completed -> {
                    anyCompleted = true
                    totalDownloaded += single.downloaded
                    totalSkipped += single.skipped
                    totalFailed += single.failed
                    totalFound += single.totalFound
                    if (single.downloaded > 0) {
                        downloadedUris += cfg.localTreeUri
                    }
                    reports += ProviderSyncReport(cfg.provider, single)
                }
                else -> {
                    reports += ProviderSyncReport(cfg.provider, single)
                }
            }
        }

        if (!anyCompleted) {
            val authNeeded = reports.firstOrNull { it.outcome is CloudSyncOutcome.AuthRequired }
            if (authNeeded != null && reports.all { it.outcome is CloudSyncOutcome.AuthRequired }) {
                val firstAuth = authNeeded.outcome as CloudSyncOutcome.AuthRequired
                val combined = reports.joinToString("\n") { r ->
                    val o = r.outcome as CloudSyncOutcome.AuthRequired
                    "${r.provider.displayName}: ${o.message}"
                }
                return CloudSyncOutcome.AuthRequired(firstAuth.provider, combined)
            }
            val details = reports.joinToString("\n") { r ->
                val msg = when (val o = r.outcome) {
                    is CloudSyncOutcome.Failure -> o.message
                    is CloudSyncOutcome.ConfigurationError -> o.message
                    is CloudSyncOutcome.NetworkUnavailable -> o.message
                    is CloudSyncOutcome.AuthRequired -> o.message
                    else -> "Ошибка синхронизации"
                }
                "${r.provider.displayName}: $msg"
            }
            return CloudSyncOutcome.Failure(details)
        }

        val catalogSummary = if (downloadedUris.isNotEmpty()) {
            onProgress(CloudSyncProgress("Обновление библиотеки...", totalFound, totalFound))
            try {
                if (refreshCatalogs != null) {
                    refreshCatalogs.invoke(downloadedUris.toList())
                } else {
                    var updated = false
                    var lastMsg: String? = null
                    for (uri in downloadedUris) {
                        val s = refreshCatalog(uri)
                        if (s.updated) updated = true
                        if (!s.message.isNullOrBlank()) lastMsg = s.message
                    }
                    CatalogRefreshSummary(updated = updated, message = lastMsg)
                }
            } catch (_: Exception) {
                CatalogRefreshSummary(updated = false, message = "Книги скачаны, но не удалось обновить каталог")
            }
        } else {
            CatalogRefreshSummary(updated = false, message = null)
        }

        return CloudSyncOutcome.Completed(
            downloaded = totalDownloaded,
            skipped = totalSkipped,
            failed = totalFailed,
            totalFound = totalFound,
            catalogUpdated = catalogSummary.updated,
            catalogMessage = catalogSummary.message,
            providerReports = reports
        )
    }

    fun sync(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean = { false },
        onProgress: (CloudSyncProgress) -> Unit = {},
        refreshCatalogOnComplete: Boolean = true
    ): CloudSyncOutcome {
        var activeConfig = config
        CloudInputParser.validateConfig(activeConfig)?.let { err ->
            return CloudSyncOutcome.ConfigurationError(err)
        }
        if (!localTarget.hasWriteAccess(activeConfig.localTreeUri)) {
            return CloudSyncOutcome.ConfigurationError(
                "Нет доступа на запись в выбранную папку. Выберите папку устройства заново"
            )
        }
        if (!isNetworkAvailable()) {
            return CloudSyncOutcome.NetworkUnavailable(
                "Нет подключения к сети. Включите Wi-Fi для синхронизации"
            )
        }

        val client = when (activeConfig.provider) {
            CloudProvider.YANDEX_DISK -> yandexClient
            CloudProvider.GOOGLE_DRIVE -> googleClient
            CloudProvider.WEBDAV -> webDavClient ?: return CloudSyncOutcome.ConfigurationError("WebDAV недоступен")
        }

        // Proactively refresh near-expiry or expired OAuth tokens before calling the cloud API.
        if (shouldProactivelyRefresh(activeConfig)) {
            onProgress(CloudSyncProgress("Обновление авторизации (${activeConfig.provider.displayName})..."))
            when (val r = attemptTokenRefresh(activeConfig, isCancelled)) {
                is CloudTokenRefreshResult.Refreshed -> activeConfig = r.config
                is CloudTokenRefreshResult.ReauthRequired ->
                    return CloudSyncOutcome.AuthRequired(activeConfig.provider, r.message)
                is CloudTokenRefreshResult.TransientFailure,
                CloudTokenRefreshResult.Unavailable -> Unit // Fall through and let live API verify.
            }
        }

        onProgress(CloudSyncProgress("Получение списка книг (${activeConfig.provider.displayName})..."))
        val remoteFiles = try {
            listBooksWithRefresh(client, activeConfig, isCancelled) { updated -> activeConfig = updated }
        } catch (_: CloudCancelledException) {
            return CloudSyncOutcome.Cancelled(downloaded = 0, skipped = 0)
        } catch (e: CloudReauthRequiredException) {
            return CloudSyncOutcome.AuthRequired(activeConfig.provider, e.userMessage)
        } catch (e: CloudApiException) {
            return CloudSyncOutcome.Failure(e.userMessage)
        } catch (_: Exception) {
            return CloudSyncOutcome.Failure("Не удалось получить список файлов из облака")
        }

        val dirCache = HashMap<List<String>, MutableMap<String, LocalFileEntry>>()
        var downloaded = 0
        var skipped = 0
        var failed = 0

        for ((index, remote) in remoteFiles.withIndex()) {
            if (isCancelled()) {
                return CloudSyncOutcome.Cancelled(downloaded = downloaded, skipped = skipped)
            }
            onProgress(
                CloudSyncProgress(
                    phase = "Синхронизация: ${index + 1} из ${remoteFiles.size}",
                    completed = index,
                    total = remoteFiles.size
                )
            )

            val existingMap = dirCache.getOrPut(remote.relativeDir) {
                val listed = try {
                    localTarget.listFiles(activeConfig.localTreeUri, remote.relativeDir)
                } catch (_: Exception) {
                    emptyList()
                }
                listed.associateByTo(HashMap()) { it.name.lowercase() }
            }

            val existing = existingMap[remote.name.lowercase()]
            val alreadyMatches = existing != null &&
                (remote.size < 0L || existing.size == remote.size)
            if (alreadyMatches) {
                skipped += 1
                continue
            }

            try {
                var writtenBytes = 0L
                val ok = try {
                    localTarget.writeFile(
                        treeUri = activeConfig.localTreeUri,
                        relativeDir = remote.relativeDir,
                        fileName = remote.name,
                        mimeType = remote.mimeType
                    ) { out ->
                        writtenBytes = client.downloadBook(activeConfig, remote, out, isCancelled)
                        writtenBytes
                    }
                } catch (e: CloudApiException) {
                    if (e.httpStatus == 401) {
                        when (val refreshed = attemptTokenRefresh(activeConfig, isCancelled)) {
                            is CloudTokenRefreshResult.Refreshed -> {
                                activeConfig = refreshed.config
                                localTarget.writeFile(
                                    treeUri = activeConfig.localTreeUri,
                                    relativeDir = remote.relativeDir,
                                    fileName = remote.name,
                                    mimeType = remote.mimeType
                                ) { out ->
                                    writtenBytes = client.downloadBook(activeConfig, remote, out, isCancelled)
                                    writtenBytes
                                }
                            }
                            is CloudTokenRefreshResult.ReauthRequired ->
                                throw CloudReauthRequiredException(refreshed.message)
                            is CloudTokenRefreshResult.TransientFailure,
                            CloudTokenRefreshResult.Unavailable -> throw e
                        }
                    } else {
                        throw e
                    }
                }
                if (ok) {
                    downloaded += 1
                    existingMap[remote.name.lowercase()] = LocalFileEntry(
                        name = remote.name,
                        size = writtenBytes,
                        documentId = existing?.documentId.orEmpty()
                    )
                } else {
                    failed += 1
                }
            } catch (_: CloudCancelledException) {
                return CloudSyncOutcome.Cancelled(downloaded = downloaded, skipped = skipped)
            } catch (e: CloudReauthRequiredException) {
                return CloudSyncOutcome.AuthRequired(activeConfig.provider, e.userMessage)
            } catch (_: Exception) {
                failed += 1
            }
        }

        val catalogSummary = if (downloaded > 0 && refreshCatalogOnComplete) {
            onProgress(CloudSyncProgress("Обновление библиотеки...", remoteFiles.size, remoteFiles.size))
            try {
                refreshCatalog(activeConfig.localTreeUri)
            } catch (_: Exception) {
                CatalogRefreshSummary(updated = false, message = "Книги скачаны, но не удалось обновить каталог")
            }
        } else {
            CatalogRefreshSummary(updated = false, message = null)
        }

        return CloudSyncOutcome.Completed(
            downloaded = downloaded,
            skipped = skipped,
            failed = failed,
            totalFound = remoteFiles.size,
            catalogUpdated = catalogSummary.updated,
            catalogMessage = catalogSummary.message
        )
    }

    private fun shouldProactivelyRefresh(config: CloudSyncConfig): Boolean {
        if (config.refreshToken.isBlank()) return false
        if (config.tokenExpiresAtMillis <= 0L) return false
        return clockMillis() >= config.tokenExpiresAtMillis - PROACTIVE_REFRESH_MARGIN_MS
    }

    private fun attemptTokenRefresh(
        config: CloudSyncConfig,
        isCancelled: () -> Boolean
    ): CloudTokenRefreshResult {
        if (refreshTokenDetailed != null) {
            return refreshTokenDetailed.invoke(config, isCancelled)
        }
        if (config.refreshToken.isNotBlank() && refreshAccessToken != null) {
            val updated = refreshAccessToken.invoke(config, isCancelled)
            return if (updated != null) {
                CloudTokenRefreshResult.Refreshed(updated)
            } else {
                CloudTokenRefreshResult.Unavailable
            }
        }
        return CloudTokenRefreshResult.Unavailable
    }

    private fun listBooksWithRefresh(
        client: CloudProviderClient,
        config: CloudSyncConfig,
        isCancelled: () -> Boolean,
        onConfigUpdated: (CloudSyncConfig) -> Unit
    ): List<CloudRemoteFile> {
        return try {
            client.listBooks(config, isCancelled)
        } catch (e: CloudApiException) {
            if (e.httpStatus == 401) {
                when (val refreshed = attemptTokenRefresh(config, isCancelled)) {
                    is CloudTokenRefreshResult.Refreshed -> {
                        onConfigUpdated(refreshed.config)
                        client.listBooks(refreshed.config, isCancelled)
                    }
                    is CloudTokenRefreshResult.ReauthRequired ->
                        throw CloudReauthRequiredException(refreshed.message)
                    is CloudTokenRefreshResult.TransientFailure ->
                        throw CloudApiException(refreshed.message, httpStatus = 401)
                    CloudTokenRefreshResult.Unavailable -> throw e
                }
            } else {
                throw e
            }
        }
    }

    private class CloudReauthRequiredException(val userMessage: String) : RuntimeException(userMessage)

    companion object {
        private const val PROACTIVE_REFRESH_MARGIN_MS = 60_000L
    }
}
