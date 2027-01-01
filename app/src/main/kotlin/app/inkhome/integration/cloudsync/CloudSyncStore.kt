package app.inkhome.integration.cloudsync

import android.content.Context

interface CloudSyncStore {
    fun load(): CloudSyncConfig
    fun load(provider: CloudProvider): CloudSyncConfig = loadForProvider(provider, load())
    fun loadAll(): List<CloudSyncConfig> = CloudProvider.values().map { load(it) }
    fun loadForProvider(provider: CloudProvider, fallbackBase: CloudSyncConfig = load()): CloudSyncConfig =
        fallbackBase.copy(provider = provider)
    fun save(config: CloudSyncConfig)
    fun saveProviderAuth(
        provider: CloudProvider,
        credential: String,
        refreshToken: String,
        clientId: String = "",
        tokenExpiresAtMillis: Long = 0L
    ) {}
    fun saveClientCredentials(provider: CloudProvider, clientId: String, clientSecret: String = "") {}
    fun migrateBuiltInCredentialsIfNeeded(
        yandexId: String,
        yandexSecret: String,
        googleId: String,
        googleSecret: String
    ) {}
    fun clearProvider(provider: CloudProvider) {}
    fun clear()
}

class SharedPrefsCloudSyncStore(context: Context) : CloudSyncStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): CloudSyncConfig {
        val providerName = prefs.getString(KEY_PROVIDER, null)
        val provider = CloudProvider.values().firstOrNull { it.name == providerName }
            ?: CloudProvider.YANDEX_DISK
        return load(provider)
    }

    override fun load(provider: CloudProvider): CloudSyncConfig {
        val activeName = prefs.getString(KEY_PROVIDER, null)
        val isStoredActive = activeName == null || activeName == provider.name
        val pfx = prefix(provider)
        val remoteFolder = prefs.getString("${pfx}remote_folder", null)
            ?: if (isStoredActive) prefs.getString(KEY_REMOTE_FOLDER, "").orEmpty() else ""
        val remoteFolderLabel = prefs.getString("${pfx}remote_folder_label", null)
            ?: if (isStoredActive) prefs.getString(KEY_REMOTE_FOLDER_LABEL, "").orEmpty() else ""
        val credential = prefs.getString("${pfx}credential", null)
            ?: if (isStoredActive) prefs.getString(KEY_CREDENTIAL, "").orEmpty() else ""
        val refreshToken = prefs.getString("${pfx}refresh_token", null)
            ?: if (isStoredActive) prefs.getString(KEY_REFRESH_TOKEN, "").orEmpty() else ""
        val localTreeUri = prefs.getString("${pfx}local_tree_uri", null)
            ?: if (isStoredActive) prefs.getString(KEY_LOCAL_TREE_URI, "").orEmpty() else ""
        val localFolderLabel = prefs.getString("${pfx}local_folder_label", null)
            ?: if (isStoredActive) prefs.getString(KEY_LOCAL_FOLDER_LABEL, "").orEmpty() else ""
        val enabled = if (prefs.contains("${pfx}enabled")) {
            prefs.getBoolean("${pfx}enabled", true)
        } else {
            true
        }
        val tokenExpiresAt = if (prefs.contains("${pfx}token_expires_at")) {
            prefs.getLong("${pfx}token_expires_at", 0L)
        } else if (isStoredActive) {
            prefs.getLong(KEY_TOKEN_EXPIRES_AT, 0L)
        } else {
            0L
        }
        return CloudSyncConfig(
            provider = provider,
            enabled = enabled,
            remoteFolder = remoteFolder,
            remoteFolderLabel = remoteFolderLabel,
            credential = credential,
            refreshToken = refreshToken,
            yandexClientId = prefs.getString(KEY_YANDEX_CLIENT_ID, "").orEmpty(),
            googleClientId = prefs.getString(KEY_GOOGLE_CLIENT_ID, "").orEmpty(),
            yandexClientSecret = prefs.getString(KEY_YANDEX_CLIENT_SECRET, "").orEmpty(),
            googleClientSecret = prefs.getString(KEY_GOOGLE_CLIENT_SECRET, "").orEmpty(),
            localTreeUri = localTreeUri,
            localFolderLabel = localFolderLabel,
            tokenExpiresAtMillis = tokenExpiresAt,
            webDavUrl = prefs.getString(KEY_WEBDAV_URL, "").orEmpty(),
            webDavUsername = prefs.getString(KEY_WEBDAV_USERNAME, "").orEmpty()
        )
    }

    override fun loadForProvider(provider: CloudProvider, fallbackBase: CloudSyncConfig): CloudSyncConfig {
        val loaded = load(provider)
        return loaded.copy(
            yandexClientId = loaded.yandexClientId.ifBlank { fallbackBase.yandexClientId },
            googleClientId = loaded.googleClientId.ifBlank { fallbackBase.googleClientId },
            yandexClientSecret = loaded.yandexClientSecret.ifBlank { fallbackBase.yandexClientSecret },
            googleClientSecret = loaded.googleClientSecret.ifBlank { fallbackBase.googleClientSecret }
        )
    }

    override fun save(config: CloudSyncConfig) {
        val pfx = prefix(config.provider)
        val existingCred = prefs.getString("${pfx}credential", "").orEmpty()
        val existingRefresh = prefs.getString("${pfx}refresh_token", "").orEmpty()
        val existingExpiresAt = prefs.getLong("${pfx}token_expires_at", 0L)
        val cleanedCred = if (config.provider == CloudProvider.WEBDAV) {
            config.credential
        } else {
            CloudInputParser.cleanCredential(config.credential)
        }
        val cleanedRefresh = config.refreshToken.trim().ifEmpty {
            if (cleanedCred.isNotEmpty() && cleanedCred == existingCred) existingRefresh else ""
        }
        val effectiveExpiresAt = if (config.tokenExpiresAtMillis > 0L) {
            config.tokenExpiresAtMillis
        } else if (cleanedCred.isNotEmpty() && cleanedCred == existingCred) {
            existingExpiresAt
        } else {
            0L
        }
        val cleanedRemote = config.remoteFolder.trim()
        val cleanedRemoteLabel = config.remoteFolderLabel.trim()
        val cleanedLocalUri = config.localTreeUri.trim()
        val cleanedLocalLabel = config.localFolderLabel.trim()
        val existingYandexId = prefs.getString(KEY_YANDEX_CLIENT_ID, "").orEmpty()
        val existingGoogleId = prefs.getString(KEY_GOOGLE_CLIENT_ID, "").orEmpty()
        val existingYandexSecret = prefs.getString(KEY_YANDEX_CLIENT_SECRET, "").orEmpty()
        val existingGoogleSecret = prefs.getString(KEY_GOOGLE_CLIENT_SECRET, "").orEmpty()
        val ed = prefs.edit()
            .putString(KEY_PROVIDER, config.provider.name)
            .putString(KEY_REMOTE_FOLDER, cleanedRemote)
            .putString(KEY_REMOTE_FOLDER_LABEL, cleanedRemoteLabel)
            .putString(KEY_CREDENTIAL, cleanedCred)
            .putString(KEY_REFRESH_TOKEN, cleanedRefresh)
            .putLong(KEY_TOKEN_EXPIRES_AT, effectiveExpiresAt)
            .putString(KEY_LOCAL_TREE_URI, cleanedLocalUri)
            .putString(KEY_LOCAL_FOLDER_LABEL, cleanedLocalLabel)
            .putBoolean("${pfx}enabled", config.enabled)
            .putString("${pfx}remote_folder", cleanedRemote)
            .putString("${pfx}remote_folder_label", cleanedRemoteLabel)
            .putString("${pfx}credential", cleanedCred)
            .putString("${pfx}refresh_token", cleanedRefresh)
            .putLong("${pfx}token_expires_at", effectiveExpiresAt)
            .putString("${pfx}local_tree_uri", cleanedLocalUri)
            .putString("${pfx}local_folder_label", cleanedLocalLabel)
            .putString(KEY_YANDEX_CLIENT_ID, config.yandexClientId.trim().ifEmpty { existingYandexId })
            .putString(KEY_GOOGLE_CLIENT_ID, config.googleClientId.trim().ifEmpty { existingGoogleId })
            .putString(KEY_YANDEX_CLIENT_SECRET, config.yandexClientSecret.trim().ifEmpty { existingYandexSecret })
            .putString(KEY_GOOGLE_CLIENT_SECRET, config.googleClientSecret.trim().ifEmpty { existingGoogleSecret })
        if (config.provider == CloudProvider.WEBDAV) {
            ed.putString(KEY_WEBDAV_URL, config.webDavUrl.trim())
                .putString(KEY_WEBDAV_USERNAME, config.webDavUsername.trim())
        }
        ed.apply()
    }

    override fun saveProviderAuth(
        provider: CloudProvider,
        credential: String,
        refreshToken: String,
        clientId: String,
        tokenExpiresAtMillis: Long
    ) {
        val pfx = prefix(provider)
        val existingRefresh = prefs.getString("${pfx}refresh_token", "").orEmpty()
        val cleanedCred = CloudInputParser.cleanCredential(credential)
        val cleanedRefresh = refreshToken.trim().ifEmpty {
            if (cleanedCred.isNotEmpty() && provider == CloudProvider.GOOGLE_DRIVE) existingRefresh else ""
        }
        val editor = prefs.edit()
            .putString("${pfx}credential", cleanedCred)
            .putString("${pfx}refresh_token", cleanedRefresh)
            .putLong("${pfx}token_expires_at", tokenExpiresAtMillis)
        if (prefs.getString(KEY_PROVIDER, null) == provider.name) {
            editor
                .putString(KEY_CREDENTIAL, cleanedCred)
                .putString(KEY_REFRESH_TOKEN, cleanedRefresh)
                .putLong(KEY_TOKEN_EXPIRES_AT, tokenExpiresAtMillis)
        }
        val cid = clientId.trim()
        if (cid.isNotEmpty()) {
            when (provider) {
                CloudProvider.YANDEX_DISK -> editor.putString(KEY_YANDEX_CLIENT_ID, cid)
                CloudProvider.GOOGLE_DRIVE -> editor.putString(KEY_GOOGLE_CLIENT_ID, cid)
                CloudProvider.WEBDAV -> Unit
            }
        }
        editor.apply()
    }

    override fun saveClientCredentials(provider: CloudProvider, clientId: String, clientSecret: String) {
        val cid = clientId.trim()
        val secret = clientSecret.trim()
        val editor = prefs.edit()
        when (provider) {
            CloudProvider.YANDEX_DISK -> {
                if (cid.isNotEmpty()) editor.putString(KEY_YANDEX_CLIENT_ID, cid)
                if (secret.isNotEmpty()) editor.putString(KEY_YANDEX_CLIENT_SECRET, secret)
            }
            CloudProvider.GOOGLE_DRIVE -> {
                if (cid.isNotEmpty()) editor.putString(KEY_GOOGLE_CLIENT_ID, cid)
                if (secret.isNotEmpty()) editor.putString(KEY_GOOGLE_CLIENT_SECRET, secret)
            }
            CloudProvider.WEBDAV -> Unit
        }
        editor.apply()
    }

    override fun migrateBuiltInCredentialsIfNeeded(
        yandexId: String,
        yandexSecret: String,
        googleId: String,
        googleSecret: String
    ) {
        val editor = prefs.edit()
        var changed = false
        if (yandexId.isNotBlank() && prefs.getString(KEY_YANDEX_CLIENT_ID, "").isNullOrBlank()) {
            editor.putString(KEY_YANDEX_CLIENT_ID, yandexId.trim()); changed = true
        }
        if (yandexSecret.isNotBlank() && prefs.getString(KEY_YANDEX_CLIENT_SECRET, "").isNullOrBlank()) {
            editor.putString(KEY_YANDEX_CLIENT_SECRET, yandexSecret.trim()); changed = true
        }
        if (googleId.isNotBlank() && prefs.getString(KEY_GOOGLE_CLIENT_ID, "").isNullOrBlank()) {
            editor.putString(KEY_GOOGLE_CLIENT_ID, googleId.trim()); changed = true
        }
        if (googleSecret.isNotBlank() && prefs.getString(KEY_GOOGLE_CLIENT_SECRET, "").isNullOrBlank()) {
            editor.putString(KEY_GOOGLE_CLIENT_SECRET, googleSecret.trim()); changed = true
        }
        if (changed) editor.apply()
    }

    override fun clearProvider(provider: CloudProvider) {
        val pfx = prefix(provider)
        val editor = prefs.edit()
            .remove("${pfx}enabled")
            .remove("${pfx}remote_folder")
            .remove("${pfx}remote_folder_label")
            .remove("${pfx}credential")
            .remove("${pfx}refresh_token")
            .remove("${pfx}token_expires_at")
            .remove("${pfx}local_tree_uri")
            .remove("${pfx}local_folder_label")
        if (provider == CloudProvider.WEBDAV) {
            editor.remove(KEY_WEBDAV_URL).remove(KEY_WEBDAV_USERNAME)
        }
        if (prefs.getString(KEY_PROVIDER, null) == provider.name) {
            val other = when (provider) {
                CloudProvider.YANDEX_DISK -> CloudProvider.GOOGLE_DRIVE
                CloudProvider.GOOGLE_DRIVE -> CloudProvider.YANDEX_DISK
                CloudProvider.WEBDAV -> CloudProvider.YANDEX_DISK
            }
            editor
                .putString(KEY_PROVIDER, other.name)
                .remove(KEY_REMOTE_FOLDER)
                .remove(KEY_REMOTE_FOLDER_LABEL)
                .remove(KEY_CREDENTIAL)
                .remove(KEY_REFRESH_TOKEN)
                .remove(KEY_TOKEN_EXPIRES_AT)
                .remove(KEY_LOCAL_TREE_URI)
                .remove(KEY_LOCAL_FOLDER_LABEL)
        }
        editor.apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    private fun prefix(provider: CloudProvider): String = when (provider) {
        CloudProvider.YANDEX_DISK -> "yandex_"
        CloudProvider.GOOGLE_DRIVE -> "google_"
        CloudProvider.WEBDAV -> "webdav_"
    }

    companion object {
        private const val PREFS_NAME = "inkhome_cloud_sync"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_REMOTE_FOLDER = "remote_folder"
        private const val KEY_REMOTE_FOLDER_LABEL = "remote_folder_label"
        private const val KEY_CREDENTIAL = "credential"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_TOKEN_EXPIRES_AT = "token_expires_at"
        private const val KEY_YANDEX_CLIENT_ID = "yandex_client_id"
        private const val KEY_GOOGLE_CLIENT_ID = "google_client_id"
        private const val KEY_YANDEX_CLIENT_SECRET = "yandex_client_secret"
        private const val KEY_GOOGLE_CLIENT_SECRET = "google_client_secret"
        private const val KEY_LOCAL_TREE_URI = "local_tree_uri"
        private const val KEY_LOCAL_FOLDER_LABEL = "local_folder_label"
        private const val KEY_WEBDAV_URL = "webdav_url"
        private const val KEY_WEBDAV_USERNAME = "webdav_username"
    }
}
