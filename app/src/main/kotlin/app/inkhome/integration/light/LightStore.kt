package app.inkhome.integration.light

import android.content.Context

/**
 * Persistence boundary for minimal backlight preferences.
 * Implementations must validate stored data on [load] and avoid redundant disk writes on [save].
 */
interface LightPreferenceStore {
    fun load(): LightPreference?

    /**
     * Persists [preference] only if it differs from the last stored value.
     * Returns `true` when an actual write was performed, `false` when deduplicated.
     */
    fun save(preference: LightPreference): Boolean
}

/**
 * SharedPreferences-backed store in its own private preference namespace (`inkhome_light_prefs`).
 * Holds only `applicationContext` and validates every field on read against corruption or type mismatch.
 */
class SharedPrefsLightStore(context: Context) : LightPreferenceStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var lastKnown: LightPreference? = null
    private var initialized: Boolean = false

    override fun load(): LightPreference? {
        val loaded = readValidated()
        lastKnown = loaded
        initialized = true
        return loaded
    }

    override fun save(preference: LightPreference): Boolean {
        if (!initialized) {
            lastKnown = readValidated()
            initialized = true
        }
        if (lastKnown == preference) {
            return false
        }
        prefs.edit().apply {
            val nonZero = preference.lastNonZeroPercent
            if (nonZero != null && nonZero in 1..100) {
                putInt(KEY_LAST_NON_ZERO, nonZero)
            } else {
                remove(KEY_LAST_NON_ZERO)
            }
            putString(KEY_DESIRED_POWER, preference.desiredPower.name)
            if (!preference.scaleId.isNullOrBlank()) {
                putString(KEY_SCALE_ID, preference.scaleId)
            } else {
                remove(KEY_SCALE_ID)
            }
            if (!preference.firmwareId.isNullOrBlank()) {
                putString(KEY_FIRMWARE_ID, preference.firmwareId)
            } else {
                remove(KEY_FIRMWARE_ID)
            }
            if (!preference.lastBootRestoreId.isNullOrBlank()) {
                putString(KEY_LAST_BOOT_RESTORE_ID, preference.lastBootRestoreId)
            } else {
                remove(KEY_LAST_BOOT_RESTORE_ID)
            }
        }.apply()
        lastKnown = preference
        return true
    }

    private fun readValidated(): LightPreference? {
        if (!prefs.contains(KEY_DESIRED_POWER) && !prefs.contains(KEY_LAST_NON_ZERO)) {
            return null
        }
        val rawPercent = try {
            if (prefs.contains(KEY_LAST_NON_ZERO)) prefs.getInt(KEY_LAST_NON_ZERO, -1) else null
        } catch (_: ClassCastException) {
            null
        }
        val validPercent = rawPercent?.takeIf { it in 1..100 }

        val rawPower = try {
            prefs.getString(KEY_DESIRED_POWER, null)
        } catch (_: ClassCastException) {
            null
        }
        val validPower = when (rawPower) {
            LightPowerState.ON.name -> LightPowerState.ON
            LightPowerState.OFF.name -> LightPowerState.OFF
            LightPowerState.UNKNOWN.name -> LightPowerState.UNKNOWN
            else -> LightPowerState.UNKNOWN
        }

        val scaleId = try {
            prefs.getString(KEY_SCALE_ID, null)?.takeIf { it.isNotBlank() }
        } catch (_: ClassCastException) {
            null
        }
        val firmwareId = try {
            prefs.getString(KEY_FIRMWARE_ID, null)?.takeIf { it.isNotBlank() }
        } catch (_: ClassCastException) {
            null
        }
        val bootId = try {
            prefs.getString(KEY_LAST_BOOT_RESTORE_ID, null)?.takeIf { it.isNotBlank() }
        } catch (_: ClassCastException) {
            null
        }

        if (validPercent == null && validPower == LightPowerState.UNKNOWN && scaleId == null && firmwareId == null) {
            return null
        }
        return LightPreference(
            lastNonZeroPercent = validPercent,
            desiredPower = validPower,
            scaleId = scaleId,
            firmwareId = firmwareId,
            lastBootRestoreId = bootId
        )
    }

    companion object {
        internal const val PREFS_NAME = "inkhome_light_prefs"
        internal const val KEY_LAST_NON_ZERO = "last_non_zero_percent"
        internal const val KEY_DESIRED_POWER = "desired_power"
        internal const val KEY_SCALE_ID = "scale_id"
        internal const val KEY_FIRMWARE_ID = "firmware_id"
        internal const val KEY_LAST_BOOT_RESTORE_ID = "last_boot_restore_id"
    }
}
