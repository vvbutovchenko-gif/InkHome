package app.inkhome.integration.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import app.inkhome.BuildConfig
import app.inkhome.i18n.I18n
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped GitHub Releases OTA updater.
 * - Zero background services or alarms: checks silently only while InkHome is open and Wi-Fi/network is active.
 * - Never shows popups during silent checks; updates listeners so UI badges/buttons reflect availability.
 * - Verifies SHA-256 against the release `.sha256` asset before handing the APK to Android's package installer.
 */
internal class AppUpdateSession private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val store = AppUpdateStore(appContext)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(AppUpdateState) -> Unit>()
    private val busy = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var currentState: AppUpdateState = initialState()

    private fun initialState(): AppUpdateState {
        val cached = store.loadCachedRelease(BuildConfig.VERSION_NAME)
        if (cached == null) {
            cleanupUpdatesDirAsync()
            val lastOk = store.lastCheckedAtMillis()
            val lastFail = store.lastFailedAtMillis()
            if (lastFail > lastOk && store.isAutoCheckEnabled() && isNetworkConnected()) {
                val msg = store.lastErrorMessage() ?: I18n.tr(
                    "Не удалось проверить обновления на GitHub.",
                    "Failed to check GitHub for updates."
                )
                return AppUpdateState.Error(msg, knownRelease = null, silent = true)
            }
            return if (lastOk > 0L) AppUpdateState.UpToDate(lastOk) else AppUpdateState.Idle
        }
        val existingApk = File(ApkUpdateFileProvider.updatesDir(appContext), sanitizeApkName(cached.apkName))
        return if (existingApk.isFile && existingApk.length() > 0L && cached.apkSizeBytes > 0L &&
            existingApk.length() == cached.apkSizeBytes
        ) {
            AppUpdateState.ReadyToInstall(cached, existingApk.absolutePath)
        } else {
            AppUpdateState.UpdateAvailable(cached, store.lastCheckedAtMillis())
        }
    }

    fun state(): AppUpdateState = currentState

    fun availableRelease(): GitHubReleaseInfo? = when (val s = currentState) {
        is AppUpdateState.UpdateAvailable -> s.release
        is AppUpdateState.Downloading -> s.release
        is AppUpdateState.ReadyToInstall -> s.release
        is AppUpdateState.Error -> s.knownRelease
        else -> store.loadCachedRelease(BuildConfig.VERSION_NAME)
    }

    fun homeBadge(wifiEnabled: Boolean?): UpdateBadge {
        val wifiActive = when (wifiEnabled) {
            true -> true
            false -> false
            null -> isNetworkConnected()
        }
        return UpdateBadgeResolver.resolve(
            state = currentState,
            availableRelease = availableRelease(),
            autoCheckEnabled = store.isAutoCheckEnabled(),
            wifiActive = wifiActive
        )
    }

    fun isAutoCheckEnabled(): Boolean = store.isAutoCheckEnabled()

    fun setAutoCheckEnabled(enabled: Boolean) {
        store.setAutoCheckEnabled(enabled)
        if (enabled) {
            maybeCheckSilently()
        } else {
            store.clearCheckFailure()
            val s = currentState
            if (s is AppUpdateState.Error && s.silent && s.knownRelease == null) {
                val last = store.lastCheckedAtMillis()
                publish(if (last > 0L) AppUpdateState.UpToDate(last) else AppUpdateState.Idle)
            } else {
                publish(s)
            }
        }
    }

    fun lastCheckedAtMillis(): Long = store.lastCheckedAtMillis()

    fun addListener(listener: (AppUpdateState) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(currentState)
    }

    fun removeListener(listener: (AppUpdateState) -> Unit) {
        listeners.remove(listener)
    }

    fun cancelDownload() {
        cancelled.set(true)
    }

    fun isNetworkConnected(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Silent background check triggered when Wi-Fi is active while InkHome is open.
     * Throttled to once per 12h after a successful check (or 10m after a network failure).
     */
    fun maybeCheckSilently() {
        if (!store.isAutoCheckEnabled()) return
        if (!isNetworkConnected()) return
        if (currentState is AppUpdateState.Downloading || currentState is AppUpdateState.ReadyToInstall) return
        val now = System.currentTimeMillis()
        val lastOk = store.lastCheckedAtMillis()
        if (lastOk > 0L && now - lastOk < SILENT_CHECK_INTERVAL_MS) return
        val lastFail = store.lastFailedAtMillis()
        if (lastFail > 0L && now - lastFail < SILENT_RETRY_BACKOFF_MS) return
        if (!busy.compareAndSet(false, true)) return

        worker.execute {
            try {
                performCheck(silent = true)
            } finally {
                busy.set(false)
            }
        }
    }

    /** Explicit manual check initiated by the user from the Update screen. */
    fun checkNow() {
        if (!isNetworkConnected()) {
            val known = availableRelease()
            publish(
                AppUpdateState.Error(
                    I18n.tr("Нет подключения к сети. Включите Wi-Fi для проверки обновлений.", "No internet connection. Turn on Wi-Fi to check for updates."),
                    known
                )
            )
            return
        }
        if (!busy.compareAndSet(false, true)) return
        publish(AppUpdateState.Checking)
        worker.execute {
            try {
                performCheck(silent = false)
            } finally {
                busy.set(false)
            }
        }
    }

    /** Downloads the release APK, verifies SHA-256, and exposes it for Android's package installer. */
    fun downloadUpdate(release: GitHubReleaseInfo) {
        if (!isNetworkConnected()) {
            publish(
                AppUpdateState.Error(
                    I18n.tr("Нет подключения к сети. Включите Wi-Fi для загрузки обновления.", "No internet connection. Turn on Wi-Fi to download the update."),
                    release
                )
            )
            return
        }
        if (!AppUpdateParser.isTrustedHttpsUrl(release.apkUrl)) {
            publish(
                AppUpdateState.Error(
                    I18n.tr("Недоверенный адрес загрузки обновления.", "Untrusted update download URL."),
                    release
                )
            )
            return
        }
        if (!busy.compareAndSet(false, true)) return
        cancelled.set(false)
        publish(AppUpdateState.Downloading(release, 0L, release.apkSizeBytes))

        worker.execute {
            try {
                val updatesDir = ApkUpdateFileProvider.updatesDir(appContext)
                if (!updatesDir.exists()) updatesDir.mkdirs()
                val safeName = sanitizeApkName(release.apkName)
                val partFile = File(updatesDir, "$safeName.part")
                val finalFile = File(updatesDir, safeName)

                // Clean older APKs before downloading
                updatesDir.listFiles()?.forEach { old ->
                    if (old.name != finalFile.name) old.delete()
                }

                // 1. Download expected SHA-256 if present
                val expectedSha = release.sha256Url?.takeIf { AppUpdateParser.isTrustedHttpsUrl(it) }?.let { url ->
                    fetchText(url, maxBytes = 8 * 1024)?.let { AppUpdateParser.parseSha256(it) }
                }

                // 2. Stream APK with SHA-256 digest calculation
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var total = release.apkSizeBytes
                var lastProgressAt = 0L

                val conn = openHttpsWithRedirects(release.apkUrl, accept = "application/octet-stream")
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IOException("HTTP $code")
                    }
                    val headerLen = conn.contentLengthLong
                    if (headerLen > 0L) total = headerLen
                    if (total > MAX_APK_BYTES) {
                        throw IOException("APK size exceeds safety limit")
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (cancelled.get()) throw InterruptedException("Cancelled")
                                val read = input.read(buf)
                                if (read <= 0) break
                                downloaded += read
                                if (downloaded > MAX_APK_BYTES) {
                                    throw IOException("APK size exceeds safety limit")
                                }
                                digest.update(buf, 0, read)
                                output.write(buf, 0, read)
                                val now = System.currentTimeMillis()
                                if (now - lastProgressAt >= 300L) {
                                    lastProgressAt = now
                                    publish(AppUpdateState.Downloading(release, downloaded, total))
                                }
                            }
                            output.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                if (cancelled.get()) {
                    partFile.delete()
                    publish(AppUpdateState.UpdateAvailable(release, store.lastCheckedAtMillis()))
                    return@execute
                }

                // 3. Verify SHA-256 integrity
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (expectedSha != null && !actualSha.equals(expectedSha, ignoreCase = true)) {
                    partFile.delete()
                    publish(
                        AppUpdateState.Error(
                            I18n.tr(
                                "Контрольная сумма SHA-256 не совпала. Загрузка отменена из соображений безопасности.",
                                "SHA-256 checksum mismatch. Download was discarded for safety."
                            ),
                            release
                        )
                    )
                    return@execute
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                publish(AppUpdateState.ReadyToInstall(release, finalFile.absolutePath))
            } catch (_: InterruptedException) {
                publish(AppUpdateState.UpdateAvailable(release, store.lastCheckedAtMillis()))
            } catch (e: Exception) {
                val msg = I18n.tr(
                    "Не удалось загрузить обновление (${e.message ?: "ошибка сети"}).",
                    "Failed to download update (${e.message ?: "network error"})."
                )
                publish(AppUpdateState.Error(msg, release))
            } finally {
                busy.set(false)
            }
        }
    }

    private fun performCheck(silent: Boolean) {
        val now = System.currentTimeMillis()
        try {
            val json = fetchText(LATEST_RELEASE_API_URL, maxBytes = 256 * 1024)
                ?: throw IOException("Empty response")
            val release = AppUpdateParser.parseLatestRelease(json)
            if (release != null && AppUpdateParser.isNewerVersion(BuildConfig.VERSION_NAME, release.version)) {
                store.recordCheckSuccess(now, release)
                val existingApk = File(ApkUpdateFileProvider.updatesDir(appContext), sanitizeApkName(release.apkName))
                if (existingApk.isFile && release.apkSizeBytes > 0L && existingApk.length() == release.apkSizeBytes) {
                    publish(AppUpdateState.ReadyToInstall(release, existingApk.absolutePath))
                } else {
                    publish(AppUpdateState.UpdateAvailable(release, now))
                }
            } else {
                store.recordCheckSuccess(now, null)
                cleanupUpdatesDir()
                publish(AppUpdateState.UpToDate(now))
            }
        } catch (e: Exception) {
            val msg = I18n.tr(
                "Не удалось проверить обновления на GitHub (${e.message ?: "ошибка сети"}).",
                "Failed to check GitHub for updates (${e.message ?: "network error"})."
            )
            store.recordCheckFailure(now, msg)
            publish(
                AppUpdateState.Error(
                    msg,
                    store.loadCachedRelease(BuildConfig.VERSION_NAME),
                    silent = silent
                )
            )
        }
    }

    private fun fetchText(url: String, maxBytes: Int): String? {
        val conn = openHttpsWithRedirects(url, accept = "application/vnd.github+json")
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > maxBytes) throw IOException("Response too large")
                    out.write(buf, 0, r)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openHttpsWithRedirects(initialUrl: String, accept: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0 until 5) {
            if (!AppUpdateParser.isTrustedHttpsUrl(currentUrl)) {
                throw IOException("Blocked untrusted redirect")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 7_000
                readTimeout = 15_000
                requestMethod = "GET"
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "InkHome/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location").orEmpty().trim()
                conn.disconnect()
                if (loc.isEmpty()) throw IOException("Empty redirect")
                currentUrl = loc
                continue
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    private fun sanitizeApkName(name: String): String {
        val clean = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        return if (clean.endsWith(".apk")) clean else "InkHome-update.apk"
    }

    private fun cleanupUpdatesDirAsync() {
        worker.execute { cleanupUpdatesDir() }
    }

    private fun cleanupUpdatesDir() {
        runCatching {
            ApkUpdateFileProvider.updatesDir(appContext).listFiles()?.forEach { it.delete() }
        }
    }

    private fun publish(next: AppUpdateState) {
        currentState = next
        main.post {
            for (listener in listeners) {
                listener(next)
            }
        }
    }

    companion object {
        const val LATEST_RELEASE_API_URL =
            "https://api.github.com/repos/vvbutovchenko-gif/InkHome/releases/latest"
        private const val SILENT_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
        private const val SILENT_RETRY_BACKOFF_MS = 10L * 60L * 1000L
        private const val MAX_APK_BYTES = 25L * 1024L * 1024L

        @Volatile
        private var instance: AppUpdateSession? = null

        fun get(context: Context): AppUpdateSession =
            instance ?: synchronized(this) {
                instance ?: AppUpdateSession(context.applicationContext).also { instance = it }
            }
    }
}
