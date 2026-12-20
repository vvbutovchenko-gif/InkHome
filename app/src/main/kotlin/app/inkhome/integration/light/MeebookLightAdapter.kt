package app.inkhome.integration.light

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import java.util.concurrent.atomic.AtomicBoolean

internal fun parseFirmwarePowerFlag(raw: String?): LightPowerState = when (raw?.trim()?.lowercase()) {
    "true", "1" -> LightPowerState.ON
    "false", "0" -> LightPowerState.OFF
    else -> LightPowerState.UNKNOWN
}

data class SystemBrightnessSnapshot(
    val rawBrightness: Int? = null,
    val brightnessMode: Int? = null,
    val readError: String? = null,
    val powerFlag: LightPowerState = LightPowerState.UNKNOWN,
    val warmLight: Int? = null,
    val lightMode: Int? = null,
    val brightnessFloat: Float? = null,
    val isLightOnRaw: String? = null
)

data class ResolvedLightTarget(
    val action: String,
    val packageName: String,
    val className: String,
    val exported: Boolean,
    val isSystemApp: Boolean
) {
    val componentLabel: String get() = "$packageName/$className"
}

enum class LightLaunchOutcome {
    LAUNCHED,
    NOT_FOUND,
    SECURITY_DENIED,
    ERROR
}

/**
 * Narrow Android framework boundary so [MeebookLightAdapter] can be fully tested on JVM
 * without Robolectric or a physical E6.
 */
interface AndroidLightEnvironment {
    val deviceModel: String
    val firmwareId: String

    fun readSystemBrightness(): SystemBrightnessSnapshot
    fun canWriteSystemSettings(): Boolean
    fun isWriteSettingsDeclaredInManifest(): Boolean
    fun writeSystemBrightnessRaw(rawValue: Int): Boolean
    fun resolveLightPanelTargets(
        actions: List<String>,
        trustedPackages: Set<String>
    ): List<ResolvedLightTarget>

    fun launchLightPanel(target: ResolvedLightTarget): LightLaunchOutcome
    fun observeSystemBrightness(onChanged: () -> Unit): LightSubscription?
}

/**
 * Production Android 11+ environment for Meebook E6.
 *
 * - Holds only `applicationContext`; never retains an Activity reference.
 * - Reads `Settings.System.SCREEN_BRIGHTNESS` and `SCREEN_BRIGHTNESS_MODE` without modifying settings.
 * - Never touches `WindowManager.LayoutParams.screenBrightness`.
 * - Never guesses Activity names from window titles (such as "Brightness").
 */
class RealAndroidLightEnvironment(context: Context) : AndroidLightEnvironment {
    private val appContext = context.applicationContext

    override val deviceModel: String
        get() = Build.MODEL.orEmpty()

    override val firmwareId: String
        get() = Build.DISPLAY.orEmpty().ifBlank { Build.FINGERPRINT.orEmpty() }

    override fun readSystemBrightness(): SystemBrightnessSnapshot {
        val cr = appContext.contentResolver
        var readError: String? = null
        val brightness = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
        } catch (e: Settings.SettingNotFoundException) {
            readError = "setting_not_found"
            null
        } catch (e: SecurityException) {
            readError = "security_denied"
            null
        } catch (e: RuntimeException) {
            readError = e.javaClass.simpleName
            null
        }
        val mode = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE)
        } catch (_: Settings.SettingNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        val brightnessFloat = readOptionalString(cr, MeebookLightAdapter.KEY_SCREEN_BRIGHTNESS_FLOAT)?.toFloatOrNull()
        val isLightOnRaw = readOptionalString(cr, MeebookLightAdapter.KEY_IS_LIGHT_ON)
        val lightMode = readOptionalInt(cr, MeebookLightAdapter.KEY_LIGHT_MODE)
        val warmLight = readOptionalInt(cr, MeebookLightAdapter.KEY_HAOQING_WARM_LIGHT)
        return SystemBrightnessSnapshot(
            rawBrightness = brightness,
            brightnessMode = mode,
            readError = readError,
            powerFlag = parseFirmwarePowerFlag(isLightOnRaw),
            warmLight = warmLight,
            lightMode = lightMode,
            brightnessFloat = brightnessFloat,
            isLightOnRaw = isLightOnRaw
        )
    }

    private fun readOptionalString(cr: android.content.ContentResolver, key: String): String? = try {
        Settings.System.getString(cr, key)
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun readOptionalInt(cr: android.content.ContentResolver, key: String): Int? = try {
        Settings.System.getInt(cr, key)
    } catch (_: Settings.SettingNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    override fun canWriteSystemSettings(): Boolean = try {
        Settings.System.canWrite(appContext)
    } catch (_: RuntimeException) {
        false
    }

    @Suppress("DEPRECATION")
    override fun isWriteSettingsDeclaredInManifest(): Boolean = try {
        val pm = appContext.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(
                appContext.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
            )
        } else {
            pm.getPackageInfo(appContext.packageName, PackageManager.GET_PERMISSIONS)
        }
        pkgInfo.requestedPermissions?.contains(Manifest.permission.WRITE_SETTINGS) == true
    } catch (_: RuntimeException) {
        false
    }

    override fun writeSystemBrightnessRaw(rawValue: Int): Boolean {
        if (!canWriteSystemSettings()) return false
        return try {
            Settings.System.putInt(
                appContext.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                rawValue
            )
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun buildLightIntent(action: String): Intent {
        val intent = Intent(action)
        if (action == Settings.ACTION_MANAGE_WRITE_SETTINGS) {
            intent.data = Uri.parse("package:${appContext.packageName}")
        }
        return intent
    }

    @Suppress("DEPRECATION")
    override fun resolveLightPanelTargets(
        actions: List<String>,
        trustedPackages: Set<String>
    ): List<ResolvedLightTarget> {
        if (actions.isEmpty() || trustedPackages.isEmpty()) return emptyList()
        val pm = appContext.packageManager
        val resolved = mutableListOf<ResolvedLightTarget>()
        for (action in actions) {
            val intent = buildLightIntent(action)
            val matches = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    pm.queryIntentActivities(intent, 0)
                }
            } catch (_: RuntimeException) {
                emptyList()
            }
            for (info in matches) {
                val activityInfo = info.activityInfo ?: continue
                val isSystem = (activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                resolved += ResolvedLightTarget(
                    action = action,
                    packageName = activityInfo.packageName,
                    className = activityInfo.name,
                    exported = activityInfo.exported,
                    isSystemApp = isSystem
                )
            }
        }
        return resolved
    }

    override fun launchLightPanel(target: ResolvedLightTarget): LightLaunchOutcome {
        val intent = buildLightIntent(target.action)
            .setComponent(ComponentName(target.packageName, target.className))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(intent)
            LightLaunchOutcome.LAUNCHED
        } catch (_: ActivityNotFoundException) {
            LightLaunchOutcome.NOT_FOUND
        } catch (_: SecurityException) {
            LightLaunchOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            LightLaunchOutcome.ERROR
        }
    }

    override fun observeSystemBrightness(onChanged: () -> Unit): LightSubscription? {
        val uri = Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS) ?: return null
        val cancelled = AtomicBoolean(false)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (!cancelled.get()) onChanged()
            }
        }
        val resolver = appContext.contentResolver
        val subscription = LightSubscription {
            if (cancelled.compareAndSet(false, true)) {
                runCatching { resolver.unregisterContentObserver(observer) }
            }
        }
        return try {
            resolver.registerContentObserver(uri, false, observer)
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE)?.let {
                resolver.registerContentObserver(it, false, observer)
            }
            for (oemKey in MeebookLightAdapter.OBSERVED_OEM_SYSTEM_KEYS) {
                Settings.System.getUriFor(oemKey)?.let {
                    resolver.registerContentObserver(it, false, observer)
                }
            }
            subscription
        } catch (_: RuntimeException) {
            subscription.cancel()
            null
        }
    }
}

/**
 * Production Meebook E6 backlight adapter.
 *
 * By default (`verifiedScale = null`, `verifiedPanelActions = emptyList()`), unverified hardware
 * mechanisms remain strictly disabled:
 * - reads raw `screen_brightness` and `screen_brightness_mode` for diagnostics only (`percent = null`),
 * - reports `canWriteDirect = false` and `canOpenSystemPanel = false`,
 * - provides an explicit hint pointing to the stock MEE OS top-bar lamp icon.
 *
 * When a future verified [LightScale] or verified exported system panel Intent is supplied,
 * every write and launch still validates model/firmware match, live permissions, exported/system
 * trust flags, and explicit component targeting.
 */
class MeebookLightAdapter(
    private val env: AndroidLightEnvironment,
    private val configuredScale: LightScale? = null,
    private val verifiedPanelActions: List<String> = emptyList(),
    private val trustedPanelPackages: Set<String> = DEFAULT_TRUSTED_PACKAGES,
    private val directPowerOffWriter: (() -> Boolean)? = null,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val fallbackHint: String = LightStrings.FALLBACK_TOP_BAR_HINT
) : LightSystemGateway {

    override val deviceModel: String get() = env.deviceModel
    override val firmwareId: String get() = env.firmwareId

    override val verifiedScale: LightScale?
        get() = configuredScale?.takeIf { it.matches(env.deviceModel, env.firmwareId) }

    private fun SystemBrightnessSnapshot.isManualAndReadable(scale: LightScale): Boolean =
        brightnessMode == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL && readError == null &&
            rawBrightness != null && scale.rawToPercent(rawBrightness, powerFlag) != null &&
            !(rawBrightness == scale.rawOffValue && powerFlag == LightPowerState.ON)

    override fun probeCapabilities(): LightCapabilitiesReport {
        val snapshot = env.readSystemBrightness()
        val canReadRaw = snapshot.readError.isNullOrBlank() && snapshot.rawBrightness != null
        val scale = verifiedScale
        val scaleOk = scale != null
        val manifestOk = env.isWriteSettingsDeclaredInManifest()
        val writeGranted = env.canWriteSystemSettings()
        val canWriteDirect = scale != null && manifestOk && writeGranted && snapshot.isManualAndReadable(scale)
        val panelTargets = verifiedPanelTargets()

        val reason = when {
            !scaleOk -> LightStrings.SCALE_UNVERIFIED
            !manifestOk || !writeGranted -> LightStrings.WRITE_PERMISSION_MISSING
            !canWriteDirect -> LightStrings.DIRECT_WRITE_UNAVAILABLE
            else -> ""
        }

        return LightCapabilitiesReport(
            canReadRaw = canReadRaw,
            canReadPercent = scaleOk && canReadRaw,
            canDetectPower = scaleOk && (scale.rawOffValue != null ||
                (scale.supportsExplicitOffFlag && snapshot.powerFlag != LightPowerState.UNKNOWN)),
            canWriteDirect = canWriteDirect,
            canSwitchOff = canWriteDirect && (scale?.rawOffValue != null ||
                (scale?.supportsExplicitOffFlag == true && directPowerOffWriter != null &&
                    snapshot.powerFlag != LightPowerState.UNKNOWN)),
            canOpenSystemPanel = panelTargets.isNotEmpty(),
            writeSettingsGranted = writeGranted,
            scaleVerified = scaleOk,
            panelTargets = panelTargets.map { it.componentLabel },
            reason = reason,
            fallbackHint = fallbackHint
        )
    }

    override fun readCurrent(): RawLightReading {
        val snap = env.readSystemBrightness()
        val profile = if (snap.lightMode != null || snap.warmLight != null) {
            LightProfileInfo(
                name = snap.lightMode?.let { "mode=$it" },
                channels = LightChannelInfo(
                    warm = snap.warmLight,
                    cold = snap.rawBrightness,
                    couplingConfirmed = verifiedScale?.scaleId == MEEBOOK_E6_SCALE.scaleId
                )
            )
        } else {
            null
        }
        return RawLightReading(
            rawValue = snap.rawBrightness,
            brightnessMode = snap.brightnessMode,
            powerFlag = snap.powerFlag,
            profile = profile,
            firmwareId = env.firmwareId,
            observedAtMillis = clockMillis(),
            readError = snap.readError
        )
    }

    override fun writeLevel(rawValue: Int, targetPercent: Int): LightWriteOutcome {
        val scale = verifiedScale
            ?: return LightWriteOutcome.Unsupported(LightStrings.SCALE_UNVERIFIED)
        if (!env.isWriteSettingsDeclaredInManifest() || !env.canWriteSystemSettings()) {
            return LightWriteOutcome.PermissionDenied(LightStrings.WRITE_PERMISSION_REVOKED)
        }
        if (targetPercent !in 1..100 || scale.percentToRaw(targetPercent).targetRaw != rawValue ||
            !env.readSystemBrightness().isManualAndReadable(scale)
        ) return LightWriteOutcome.Unsupported(LightStrings.DIRECT_WRITE_UNAVAILABLE)
        val written = env.writeSystemBrightnessRaw(rawValue)
        if (!written) {
            return LightWriteOutcome.Failure(LightStrings.WRITE_EXCEPTION)
        }
        val verification = readCurrent()
        if (verification.hasError || verification.rawValue != rawValue ||
            verification.brightnessMode != Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL ||
            verification.powerFlag == LightPowerState.OFF
        ) return LightWriteOutcome.DispatchedUnconfirmed(LightStrings.UNCONFIRMED_DISPATCH)
        return LightWriteOutcome.Confirmed(verification)
    }

    override fun writePowerOff(): LightWriteOutcome {
        val scale = verifiedScale
            ?: return LightWriteOutcome.Unsupported(LightStrings.SCALE_UNVERIFIED)
        if (!env.isWriteSettingsDeclaredInManifest() || !env.canWriteSystemSettings()) {
            return LightWriteOutcome.PermissionDenied(LightStrings.WRITE_PERMISSION_REVOKED)
        }
        val before = env.readSystemBrightness()
        if (!before.isManualAndReadable(scale)) return LightWriteOutcome.Unsupported(LightStrings.DIRECT_WRITE_UNAVAILABLE)
        val explicitOff = directPowerOffWriter?.takeIf {
            scale.supportsExplicitOffFlag && before.powerFlag != LightPowerState.UNKNOWN
        }
        val rawOff = scale.rawOffValue
        val written = when {
            explicitOff != null -> explicitOff.invoke()
            rawOff != null -> env.writeSystemBrightnessRaw(rawOff)
            else -> return LightWriteOutcome.Unsupported(LightStrings.OFF_METHOD_UNVERIFIED)
        }
        if (!written) {
            return LightWriteOutcome.Failure(LightStrings.WRITE_EXCEPTION)
        }
        val verification = readCurrent()
        val offConfirmed = if (explicitOff != null) verification.powerFlag == LightPowerState.OFF
            else verification.rawValue == rawOff && verification.powerFlag != LightPowerState.ON
        if (!offConfirmed || verification.hasError ||
            verification.brightnessMode != Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        ) return LightWriteOutcome.DispatchedUnconfirmed(LightStrings.UNCONFIRMED_DISPATCH)
        return LightWriteOutcome.Confirmed(verification)
    }

    override fun openSystemLightPanel(): LightPanelOutcome {
        val targets = verifiedPanelTargets()
        if (targets.isEmpty()) {
            return LightPanelOutcome.Unavailable(LightStrings.PANEL_UNAVAILABLE)
        }
        var denied = false
        for (target in targets) {
            when (env.launchLightPanel(target)) {
                LightLaunchOutcome.LAUNCHED -> return LightPanelOutcome.Opened(target.componentLabel)
                LightLaunchOutcome.SECURITY_DENIED -> denied = true
                LightLaunchOutcome.NOT_FOUND,
                LightLaunchOutcome.ERROR -> Unit
            }
        }
        return if (denied) {
            LightPanelOutcome.PermissionDenied(LightStrings.PANEL_LAUNCH_DENIED)
        } else {
            LightPanelOutcome.Failure(LightStrings.PANEL_LAUNCH_ERROR)
        }
    }

    override fun subscribeExternalChanges(onChanged: (RawLightReading) -> Unit): LightSubscription? {
        return env.observeSystemBrightness {
            onChanged(readCurrent())
        }
    }

    private fun verifiedPanelTargets(): List<ResolvedLightTarget> {
        if (verifiedPanelActions.isEmpty()) return emptyList()
        return env.resolveLightPanelTargets(verifiedPanelActions, trustedPanelPackages)
            .filter { target ->
                target.action in verifiedPanelActions &&
                target.exported &&
                    target.isSystemApp &&
                    target.packageName in trustedPanelPackages &&
                    target.className.isNotBlank()
            }
            .distinctBy { it.componentLabel }
    }

    companion object {
        const val KEY_SCREEN_BRIGHTNESS_FLOAT: String = "screen_brightness_float"
        const val KEY_IS_LIGHT_ON: String = "isLightOn"
        const val KEY_LIGHT_MODE: String = "light_mode"
        const val KEY_HAOQING_WARM_LIGHT: String = "haoqing_warm_light"
        val OBSERVED_OEM_SYSTEM_KEYS: List<String> = listOf(
            KEY_IS_LIGHT_ON,
            KEY_LIGHT_MODE,
            KEY_HAOQING_WARM_LIGHT
        )

        val DEFAULT_TRUSTED_PACKAGES: Set<String> = setOf(
            "com.android.settings",
            "com.haoqing.settings",
            "com.haoqing.systemui",
            "com.android.systemui"
        )

        /**
         * Verified linear 1..255 brightness scale for physical Meebook E6 (MEE OS V2.0.0-2026091515).
         * Confirmed via reversible on-device measurements:
         * raw=13 -> float=0.047244, raw=26 -> float=0.098425, raw=51 -> float=0.196850
         * while preserving `isLightOn=true`, `light_mode=3`, and `haoqing_warm_light=0`.
         */
        val MEEBOOK_E6_SCALE: LightScale = MonotonicTableLightScale(
            scaleId = "meebook-e6-v2-linear-1-255",
            supportedModel = "E6",
            supportedFirmware = "V2.0.0-2026091515",
            steps = (1..100).map { pct ->
                val raw = (1 + Math.round((pct - 1) * 254.0 / 99.0).toInt()).coerceIn(1, 255)
                ScalePoint(percent = pct, rawValue = raw)
            },
            supportsExplicitOffFlag = true,
            rawOffValue = null
        )
    }
}

/**
 * Composable [DevicePort] decorator handling ONLY [DeviceAction.SetLight] and
 * [DeviceAction.LightPanel]. Every other action (including IH-09 `FullRefresh` and
 * `Settings(Section.REFRESH)`) is forwarded untouched once to [delegate].
 */
class LightDevicePort(
    private val delegate: DevicePort,
    private val getController: () -> LightController,
    private val onTrace: ((String) -> Unit)? = null
) : DevicePort {
    constructor(delegate: DevicePort, controller: LightController, onTrace: ((String) -> Unit)? = null) :
        this(delegate, { controller }, onTrace)

    override fun perform(action: DeviceAction): ActionResult = when (action) {
        is DeviceAction.SetLight -> {
            val result = getController().setPercent(action.percent)
            onTrace?.invoke("port SetLight(${action.percent}) -> ${result.javaClass.simpleName}")
            result.toActionResult()
        }
        DeviceAction.LightPanel -> {
            val result = getController().openLightPanel()
            onTrace?.invoke("port LightPanel -> ${result.javaClass.simpleName}")
            result.toActionResult()
        }
        else -> delegate.perform(action)
    }
}

/** Owned by one host window. Only preferences are shared across recreations. */
class LightSession(appContext: Context) {
    private val debug = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val deviceProfile = app.inkhome.integration.device.EinkDeviceProfileRegistry.current(appContext)
    val store: SharedPrefsLightStore = SharedPrefsLightStore(appContext)
    val adapter: MeebookLightAdapter = MeebookLightAdapter(
        env = RealAndroidLightEnvironment(appContext),
        configuredScale = deviceProfile.lightScale,
        verifiedPanelActions = listOf(Settings.ACTION_MANAGE_WRITE_SETTINGS),
        trustedPanelPackages = MeebookLightAdapter.DEFAULT_TRUSTED_PACKAGES + deviceProfile.trustedSettingsPackages,
        fallbackHint = deviceProfile.lightFallbackHint
    )
    val controller by lazy { LightController(adapter, store, onTrace = ::trace) }

    private fun trace(message: String) {
        if (debug) android.util.Log.d(LOG_TAG, message)
    }

    fun wrapDevicePort(delegate: DevicePort): DevicePort =
        LightDevicePort(delegate, { controller }, ::trace)

    companion object {
        const val LOG_TAG: String = "InkHomeLight"
    }
}
