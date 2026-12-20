package app.inkhome.integration.settings

import android.content.Context

/**
 * Persistence boundary for InkHome in-app gesture settings.
 */
interface GesturePreferenceStore {
    fun load(): GestureConfig
    fun save(config: GestureConfig): Boolean
    fun reset(): GestureConfig
}

/**
 * SharedPreferences-backed store in its own private namespace (`inkhome_gestures_prefs`).
 *
 * - Holds only `applicationContext`.
 * - Safely tolerates corrupted values or type mismatches per key by falling back to defaults.
 * - Deduplicates disk writes when the saved configuration is unchanged.
 */
class SharedPrefsGestureStore(context: Context) : GesturePreferenceStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var lastKnown: GestureConfig? = null
    private var initialized: Boolean = false

    override fun load(): GestureConfig {
        val loaded = readValidated()
        lastKnown = loaded
        initialized = true
        return loaded
    }

    override fun save(config: GestureConfig): Boolean {
        if (!initialized) {
            lastKnown = readValidated()
            initialized = true
        }
        if (lastKnown == config && readValidated() == config && hasCanonicalEntries()) {
            return false
        }
        writeConfig(config)
        lastKnown = config
        return true
    }

    override fun reset(): GestureConfig {
        val defaults = GestureConfig.DEFAULT
        writeConfig(defaults)
        lastKnown = defaults
        initialized = true
        return defaults
    }

    private fun writeConfig(config: GestureConfig) {
        prefs.edit()
            .putBoolean(GestureConfig.KEY_ENABLED, config.enabled)
            .putString(GestureConfig.KEY_UP, config.up.name)
            .putString(GestureConfig.KEY_DOWN, config.down.name)
            .putString(GestureConfig.KEY_LEFT, config.left.name)
            .putString(GestureConfig.KEY_RIGHT, config.right.name)
            .apply()
    }

    private fun readValidated(): GestureConfig {
        val raw: Map<String, *> = try {
            prefs.all
        } catch (_: RuntimeException) {
            emptyMap<String, Any>()
        }
        return GestureConfig.decode(raw)
    }

    private fun hasCanonicalEntries(): Boolean = try {
        prefs.contains(GestureConfig.KEY_ENABLED) &&
            prefs.contains(GestureConfig.KEY_UP) &&
            prefs.contains(GestureConfig.KEY_DOWN) &&
            prefs.contains(GestureConfig.KEY_LEFT) &&
            prefs.contains(GestureConfig.KEY_RIGHT)
    } catch (_: RuntimeException) {
        false
    }

    companion object {
        internal const val PREFS_NAME: String = "inkhome_gestures_prefs"
    }
}
