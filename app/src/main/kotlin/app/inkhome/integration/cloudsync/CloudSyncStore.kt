package app.inkhome.integration.cloudsync

import android.content.Context

interface CloudSyncStore {
    fun load(): CloudSyncConfig
    fun load(provider: CloudProvider): CloudSyncConfig = loadForProvider(provider, load())
    fun loadAll(): List<CloudSyncConfig> = CloudProvider.values().map { load(it) }
    fun loadForProvider(provider: CloudProvider, fallbackBase: CloudSyncConfig = load()): CloudSyncConfig =
        fallbackBase.copy(provider = provider)
    fun save(config: CloudSyncConfig)
    fun saveProviderAuth(provider: CloudProvider, credential: String, refreshToken: String, clientId: String = "") {}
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
        return CloudSyncConfig(
            provider = provider,
            enabled = enabled,
            remoteFolder = remoteFolder,
            remoteFolderLabel = remoteFolderLabel,
            credential = credential,
            refreshToken = refreshToken,
            yandexClientId = prefs.getString(KEY_YANDEX_CLIENT_ID, "").orEmpty(),
            googleClientId = prefs.getString(KEY_GOOGLE_CLIENT_ID, "").orEmpty(),
            localTreeUri = localTreeUri,
            localFolderLabel = localFolderLabel
        )
    }

    override fun loadForProvider(provider: CloudProvider, fallbackBase: CloudSyncConfig): CloudSyncConfig {
        val loaded = load(provider)
        return loaded.copy(
            yandexClientId = loaded.yandexClientId.ifBlank { fallbackBase.yandexClientId },
            googleClientId = loaded.googleClientId.ifBlank { fallbackBase.googleClientId }
        )
    }

    override fun save(config: CloudSyncConfig) {
        val pfx = prefix(config.provider)
        val cleanedCred = CloudInputParser.cleanCredential(config.credential)
        val cleanedRefresh = config.refreshToken.trim()
        val cleanedRemote = config.remoteFolder.trim()
        val cleanedRemoteLabel = config.remoteFolderLabel.trim()
        val cleanedLocalUri = config.localTreeUri.trim()
        val cleanedLocalLabel = config.localFolderLabel.trim()
        prefs.edit()
            .putString(KEY_PROVIDER, config.provider.name)
            .putString(KEY_REMOTE_FOLDER, cleanedRemote)
            .putString(KEY_REMOTE_FOLDER_LABEL, cleanedRemoteLabel)
            .putString(KEY_CREDENTIAL, cleanedCred)
            .putString(KEY_REFRESH_TOKEN, cleanedRefresh)
            .putString(KEY_LOCAL_TREE_URI, cleanedLocalUri)
            .putString(KEY_LOCAL_FOLDER_LABEL, cleanedLocalLabel)
            .putBoolean("${pfx}enabled", config.enabled)
            .putString("${pfx}remote_folder", cleanedRemote)
            .putString("${pfx}remote_folder_label", cleanedRemoteLabel)
            .putString("${pfx}credential", cleanedCred)
            .putString("${pfx}refresh_token", cleanedRefresh)
            .putString("${pfx}local_tree_uri", cleanedLocalUri)
            .putString("${pfx}local_folder_label", cleanedLocalLabel)
            .putString(KEY_YANDEX_CLIENT_ID, config.yandexClientId.trim())
            .putString(KEY_GOOGLE_CLIENT_ID, config.googleClientId.trim())
            .apply()
    }

    override fun saveProviderAuth(
        provider: CloudProvider,
        credential: String,
        refreshToken: String,
        clientId: String
    ) {
        val pfx = prefix(provider)
        val cleanedCred = CloudInputParser.cleanCredential(credential)
        val cleanedRefresh = refreshToken.trim()
        val editor = prefs.edit()
            .putString("${pfx}credential", cleanedCred)
            .putString("${pfx}refresh_token", cleanedRefresh)
        if (prefs.getString(KEY_PROVIDER, null) == provider.name) {
            editor
                .putString(KEY_CREDENTIAL, cleanedCred)
                .putString(KEY_REFRESH_TOKEN, cleanedRefresh)
        }
        val cid = clientId.trim()
        if (cid.isNotEmpty()) {
            when (provider) {
                CloudProvider.YANDEX_DISK -> editor.putString(KEY_YANDEX_CLIENT_ID, cid)
                CloudProvider.GOOGLE_DRIVE -> editor.putString(KEY_GOOGLE_CLIENT_ID, cid)
            }
        }
        editor.apply()
    }

    override fun clearProvider(provider: CloudProvider) {
        val pfx = prefix(provider)
        val editor = prefs.edit()
            .remove("${pfx}enabled")
            .remove("${pfx}remote_folder")
            .remove("${pfx}remote_folder_label")
            .remove("${pfx}credential")
            .remove("${pfx}refresh_token")
            .remove("${pfx}local_tree_uri")
            .remove("${pfx}local_folder_label")
        if (prefs.getString(KEY_PROVIDER, null) == provider.name) {
            val other = if (provider == CloudProvider.YANDEX_DISK) {
                CloudProvider.GOOGLE_DRIVE
            } else {
                CloudProvider.YANDEX_DISK
            }
            editor
                .putString(KEY_PROVIDER, other.name)
                .remove(KEY_REMOTE_FOLDER)
                .remove(KEY_REMOTE_FOLDER_LABEL)
                .remove(KEY_CREDENTIAL)
                .remove(KEY_REFRESH_TOKEN)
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
    }

    companion object {
        private const val PREFS_NAME = "inkhome_cloud_sync"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_REMOTE_FOLDER = "remote_folder"
        private const val KEY_REMOTE_FOLDER_LABEL = "remote_folder_label"
        private const val KEY_CREDENTIAL = "credential"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_YANDEX_CLIENT_ID = "yandex_client_id"
        private const val KEY_GOOGLE_CLIENT_ID = "google_client_id"
        private const val KEY_LOCAL_TREE_URI = "local_tree_uri"
        private const val KEY_LOCAL_FOLDER_LABEL = "local_folder_label"
    }
}
