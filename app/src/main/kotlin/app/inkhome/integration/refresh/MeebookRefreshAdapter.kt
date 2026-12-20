package app.inkhome.integration.refresh

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section
import app.inkhome.feature.panel.RefreshInterval
import app.inkhome.feature.panel.SharedPrefsRefreshIntervalStore
import java.lang.reflect.InvocationTargetException

data class ResolvedRefreshTarget(
    val packageName: String,
    val className: String,
    val exported: Boolean = true
) {
    val componentLabel: String get() = "$packageName/$className"
}

enum class SettingsLaunchOutcome {
    LAUNCHED,
    NOT_FOUND,
    SECURITY_DENIED,
    ERROR
}

/**
 * Read-only snapshot of Meebook / MEE OS E-Ink hardware refresh capabilities
 * observable from an unprivileged APK without hidden-API bypasses.
 */
data class RefreshHardwareProbe(
    val hasEinkFeature: Boolean = false,
    val einkServiceClass: String? = null,
    val einkDirectMethod: String? = null,
    val einkPublicMethods: List<String> = emptyList(),
    val systemUiPackageAvailable: Boolean = false,
    val oemFullscreenFlush: Int? = null,
    val oemLauncherRefreshCount: Int? = null,
    val oemSystemFullRefresh: Int? = null
)

enum class DirectRefreshOutcome {
    INVOKED,
    UNAVAILABLE,
    SECURITY_DENIED,
    ERROR
}

enum class BroadcastRefreshOutcome {
    SENT,
    UNAVAILABLE,
    SECURITY_DENIED,
    ERROR
}

/**
 * Abstraction over Android PackageManager / Activity launch / MEE OS E-Ink channels
 * so adapter probing and failure paths can be unit-tested on JVM without Robolectric or physical E6.
 */
interface AndroidRefreshEnvironment {
    fun resolveRefreshSettingsTargets(action: String, preferredPackages: List<String>): List<ResolvedRefreshTarget>
    fun launchSettingsTarget(action: String, target: ResolvedRefreshTarget): SettingsLaunchOutcome
    fun probeHardware(): RefreshHardwareProbe = RefreshHardwareProbe()
    fun invokeDirectEinkRefresh(methodName: String): DirectRefreshOutcome = DirectRefreshOutcome.UNAVAILABLE
    fun sendSystemUiFullRefreshBroadcast(): BroadcastRefreshOutcome = BroadcastRefreshOutcome.UNAVAILABLE
}

/**
 * Production Android environment for Meebook E6 (Android 11, API 30).
 * Holds only [applicationContext]; never retains an Activity reference.
 */
class RealAndroidRefreshEnvironment(context: Context) : AndroidRefreshEnvironment {
    private val appContext = context.applicationContext

    @Suppress("DEPRECATION")
    override fun resolveRefreshSettingsTargets(
        action: String,
        preferredPackages: List<String>
    ): List<ResolvedRefreshTarget> {
        val pm = appContext.packageManager
        val intent = Intent(action)
        val matches = try {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                pm.queryIntentActivities(intent, 0)
            }
        } catch (_: RuntimeException) {
            emptyList()
        }
        val targets = matches.mapNotNull { info ->
            val activityInfo = info.activityInfo ?: return@mapNotNull null
            ResolvedRefreshTarget(
                packageName = activityInfo.packageName,
                className = activityInfo.name,
                exported = activityInfo.exported &&
                    (activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            )
        }
        return targets.sortedBy { target ->
            val rank = preferredPackages.indexOf(target.packageName)
            if (rank >= 0) rank else preferredPackages.size
        }
    }

    override fun launchSettingsTarget(action: String, target: ResolvedRefreshTarget): SettingsLaunchOutcome {
        val intent = Intent(action)
            .setComponent(ComponentName(target.packageName, target.className))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(intent)
            SettingsLaunchOutcome.LAUNCHED
        } catch (_: ActivityNotFoundException) {
            SettingsLaunchOutcome.NOT_FOUND
        } catch (_: SecurityException) {
            SettingsLaunchOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            SettingsLaunchOutcome.ERROR
        }
    }

    override fun probeHardware(): RefreshHardwareProbe {
        val hasEinkFeature = try {
            appContext.packageManager.hasSystemFeature(MeebookRefreshAdapter.FEATURE_EINK)
        } catch (_: RuntimeException) {
            false
        }
        val systemUiAvailable = isSystemPackage(MeebookRefreshAdapter.SYSTEM_UI_PACKAGE)
        val service = getEinkSystemService()
        val serviceClass = service?.javaClass
        val publicMethods = if (serviceClass != null) {
            try {
                serviceClass.methods
                    .filter { it.declaringClass != Any::class.java }
                    .map { "${it.name}(${it.parameterTypes.size})" }
                    .distinct()
                    .sorted()
            } catch (_: RuntimeException) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val directMethod = if (serviceClass != null) {
            MeebookRefreshAdapter.DIRECT_REFRESH_METHODS.firstOrNull { name ->
                try {
                    serviceClass.getMethod(name)
                    true
                } catch (_: NoSuchMethodException) {
                    false
                } catch (_: SecurityException) {
                    false
                } catch (_: RuntimeException) {
                    false
                }
            }
        } else {
            null
        }
        return RefreshHardwareProbe(
            hasEinkFeature = hasEinkFeature,
            einkServiceClass = serviceClass?.name,
            einkDirectMethod = directMethod,
            einkPublicMethods = publicMethods,
            systemUiPackageAvailable = systemUiAvailable,
            oemFullscreenFlush = readSystemInt(MeebookRefreshAdapter.KEY_FULLSCREEN_FLUSH),
            oemLauncherRefreshCount = readGlobalInt(MeebookRefreshAdapter.KEY_LAUNCHER_FULL_REFRESH_COUNT),
            oemSystemFullRefresh = readGlobalInt(MeebookRefreshAdapter.KEY_LAUNCHER_FULL_REFRESH)
        )
    }

    override fun invokeDirectEinkRefresh(methodName: String): DirectRefreshOutcome {
        if (methodName !in MeebookRefreshAdapter.DIRECT_REFRESH_METHODS) {
            return DirectRefreshOutcome.UNAVAILABLE
        }
        val service = try {
            getEinkSystemService()
        } catch (_: SecurityException) {
            return DirectRefreshOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            return DirectRefreshOutcome.ERROR
        } ?: return DirectRefreshOutcome.UNAVAILABLE

        val method = try {
            service.javaClass.getMethod(methodName)
        } catch (_: NoSuchMethodException) {
            return DirectRefreshOutcome.UNAVAILABLE
        } catch (_: SecurityException) {
            return DirectRefreshOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            return DirectRefreshOutcome.ERROR
        }

        return try {
            method.invoke(service)
            DirectRefreshOutcome.INVOKED
        } catch (e: InvocationTargetException) {
            if (e.cause is SecurityException) {
                DirectRefreshOutcome.SECURITY_DENIED
            } else {
                DirectRefreshOutcome.ERROR
            }
        } catch (_: SecurityException) {
            DirectRefreshOutcome.SECURITY_DENIED
        } catch (_: IllegalAccessException) {
            DirectRefreshOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            DirectRefreshOutcome.ERROR
        }
    }

    override fun sendSystemUiFullRefreshBroadcast(): BroadcastRefreshOutcome {
        if (!isSystemPackage(MeebookRefreshAdapter.SYSTEM_UI_PACKAGE)) {
            return BroadcastRefreshOutcome.UNAVAILABLE
        }
        val intent = Intent(MeebookRefreshAdapter.ACTION_FULL_REFRESH)
            .setPackage(MeebookRefreshAdapter.SYSTEM_UI_PACKAGE)
        return try {
            appContext.sendBroadcast(intent)
            BroadcastRefreshOutcome.SENT
        } catch (_: SecurityException) {
            BroadcastRefreshOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            BroadcastRefreshOutcome.ERROR
        }
    }

    @SuppressLint("WrongConstant")
    private fun getEinkSystemService(): Any? = try {
        appContext.getSystemService(MeebookRefreshAdapter.EINK_SERVICE_NAME)
    } catch (_: RuntimeException) {
        null
    }

    @Suppress("DEPRECATION")
    private fun isSystemPackage(packageName: String): Boolean = try {
        val pm = appContext.packageManager
        val appInfo = if (Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            pm.getApplicationInfo(packageName, 0)
        }
        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun readSystemInt(key: String): Int? = try {
        Settings.System.getInt(appContext.contentResolver, key)
    } catch (_: Settings.SettingNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun readGlobalInt(key: String): Int? = try {
        Settings.Global.getInt(appContext.contentResolver, key)
    } catch (_: Settings.SettingNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

/**
 * Meebook E6 E-Ink refresh adapter.
 *
 * Explicitly separates:
 * - direct hardware refresh via MEE OS `eink` service (`android.os.EinkManager`) when publicly accessible,
 * - MEE OS SystemUI full-refresh broadcast (`com.haoqing.action.FULL_REFRESH` -> `com.android.systemui`),
 * - MEE OS per-app refresh settings (`com.haoqing.setting.APP_REFRESH`, settings UI only),
 * - external MEE OS top bar refresh button (unobservable from InkHome),
 * - AlReaderX 1.37 page turns (no verified event source).
 */
class MeebookRefreshAdapter(
    private val env: AndroidRefreshEnvironment,
    private val enableAndroidDisplayFallback: Boolean = false,
    private val fallbackHint: String = RefreshStrings.FALLBACK_TOP_BAR_HINT
) : RefreshExecutor {

    private fun settingsTargets(): List<ResolvedRefreshTarget> =
        env.resolveRefreshSettingsTargets(ACTION_APP_REFRESH, PREFERRED_SETTINGS_PACKAGES)
            .filter { it.exported && it.packageName in PREFERRED_SETTINGS_PACKAGES && it.className.isNotBlank() }
            .distinctBy { it.componentLabel }

    private fun displayFallbackTargets(): List<ResolvedRefreshTarget> {
        if (!enableAndroidDisplayFallback) return emptyList()
        return env.resolveRefreshSettingsTargets(ACTION_DISPLAY_SETTINGS, SYSTEM_FREQ_PACKAGES)
            .filter { it.exported && it.packageName in SYSTEM_FREQ_PACKAGES && it.className.isNotBlank() }
            .distinctBy { it.componentLabel }
    }

    private fun supportsSystemUiBroadcast(
        hw: RefreshHardwareProbe,
        settingsTargets: List<ResolvedRefreshTarget>
    ): Boolean = hw.hasEinkFeature && hw.systemUiPackageAvailable && settingsTargets.isNotEmpty()

    fun probeHardware(): RefreshHardwareProbe = env.probeHardware()

    override fun probe(): RefreshProbeReport {
        val settingsTargets = settingsTargets()
        val hw = env.probeHardware()
        val (capability, reason) = when {
            hw.einkDirectMethod != null ->
                RefreshCapability.CONFIRMED to RefreshStrings.HARDWARE_EINK_SERVICE_READY
            supportsSystemUiBroadcast(hw, settingsTargets) ->
                RefreshCapability.CONFIRMED to RefreshStrings.HARDWARE_SYSTEMUI_BROADCAST_READY
            else ->
                RefreshCapability.UNAVAILABLE to RefreshStrings.HARDWARE_UNCONFIRMED
        }
        val allSettingsTargets = settingsTargets.ifEmpty { displayFallbackTargets() }
        return RefreshProbeReport(
            manualInApp = capability,
            automaticInApp = capability,
            settingsActionAvailable = allSettingsTargets.isNotEmpty(),
            settingsTargets = allSettingsTargets.map { it.componentLabel },
            readerEventSourceAvailable = false,
            externalBarObservable = false,
            reason = reason,
            fallbackHint = fallbackHint
        )
    }

    override fun executeFullRefresh(trigger: RefreshTrigger): RefreshExecutionResult {
        val settingsTargets = settingsTargets()
        val hw = env.probeHardware()

        val directMethod = hw.einkDirectMethod
        var directDenied = false
        var directError = false
        if (directMethod != null) {
            when (env.invokeDirectEinkRefresh(directMethod)) {
                DirectRefreshOutcome.INVOKED ->
                    return RefreshExecutionResult.Confirmed("eink-service:$directMethod")
                DirectRefreshOutcome.SECURITY_DENIED -> directDenied = true
                DirectRefreshOutcome.ERROR -> directError = true
                DirectRefreshOutcome.UNAVAILABLE -> Unit
            }
        }

        if (supportsSystemUiBroadcast(hw, settingsTargets)) {
            return when (env.sendSystemUiFullRefreshBroadcast()) {
                BroadcastRefreshOutcome.SENT ->
                    RefreshExecutionResult.Confirmed("meeos-systemui-broadcast")
                BroadcastRefreshOutcome.SECURITY_DENIED ->
                    RefreshExecutionResult.Failure(RefreshStrings.HARDWARE_PERMISSION_DENIED, retryable = false)
                BroadcastRefreshOutcome.ERROR ->
                    RefreshExecutionResult.Failure(RefreshStrings.HARDWARE_EXECUTION_ERROR, retryable = true)
                BroadcastRefreshOutcome.UNAVAILABLE ->
                    RefreshExecutionResult.Unsupported(
                        reason = RefreshStrings.HARDWARE_UNCONFIRMED,
                        fallbackHint = fallbackHint
                    )
            }
        }

        return when {
            directDenied -> RefreshExecutionResult.Failure(RefreshStrings.HARDWARE_PERMISSION_DENIED, retryable = false)
            directError -> RefreshExecutionResult.Failure(RefreshStrings.HARDWARE_EXECUTION_ERROR, retryable = true)
            else -> RefreshExecutionResult.Unsupported(
                reason = RefreshStrings.HARDWARE_UNCONFIRMED,
                fallbackHint = fallbackHint
            )
        }
    }

    override fun openRefreshSettings(): RefreshExecutionResult {
        val primary = settingsTargets()
        val action: String
        val targets: List<ResolvedRefreshTarget>
        if (primary.isNotEmpty()) {
            action = ACTION_APP_REFRESH
            targets = primary
        } else {
            action = ACTION_DISPLAY_SETTINGS
            targets = displayFallbackTargets()
        }
        if (targets.isEmpty()) {
            return RefreshExecutionResult.Unsupported(
                reason = RefreshStrings.SETTINGS_NOT_FOUND,
                fallbackHint = fallbackHint
            )
        }
        var denied = false
        for (target in targets) {
            when (env.launchSettingsTarget(action, target)) {
                SettingsLaunchOutcome.LAUNCHED ->
                    return RefreshExecutionResult.SettingsOpened(target.componentLabel)
                SettingsLaunchOutcome.SECURITY_DENIED -> denied = true
                SettingsLaunchOutcome.NOT_FOUND,
                SettingsLaunchOutcome.ERROR -> Unit
            }
        }
        return if (denied) {
            RefreshExecutionResult.Failure(RefreshStrings.SETTINGS_PERMISSION_DENIED, retryable = false)
        } else {
            RefreshExecutionResult.Failure(RefreshStrings.SETTINGS_LAUNCH_ERROR, retryable = false)
        }
    }

    private fun systemFrequencyTargets(): List<ResolvedRefreshTarget> =
        env.resolveRefreshSettingsTargets(ACTION_SYSTEM_REFRESH_FREQ, SYSTEM_FREQ_PACKAGES)
            .filter { it.exported && it.packageName in SYSTEM_FREQ_PACKAGES && it.className.isNotBlank() }
            .distinctBy { it.componentLabel }

    fun hasSystemRefreshFrequencySettings(): Boolean = systemFrequencyTargets().isNotEmpty()

    fun openSystemRefreshFrequencySettings(): RefreshExecutionResult {
        val targets = systemFrequencyTargets()
        if (targets.isEmpty()) {
            return RefreshExecutionResult.Unsupported(
                reason = RefreshStrings.SETTINGS_NOT_FOUND,
                fallbackHint = RefreshStrings.FALLBACK_TOP_BAR_HINT
            )
        }
        var denied = false
        for (target in targets) {
            when (env.launchSettingsTarget(ACTION_SYSTEM_REFRESH_FREQ, target)) {
                SettingsLaunchOutcome.LAUNCHED ->
                    return RefreshExecutionResult.SettingsOpened(target.componentLabel)
                SettingsLaunchOutcome.SECURITY_DENIED -> denied = true
                SettingsLaunchOutcome.NOT_FOUND,
                SettingsLaunchOutcome.ERROR -> Unit
            }
        }
        return if (denied) {
            RefreshExecutionResult.Failure(RefreshStrings.SETTINGS_PERMISSION_DENIED, retryable = false)
        } else {
            RefreshExecutionResult.Failure(RefreshStrings.SETTINGS_LAUNCH_ERROR, retryable = false)
        }
    }

    companion object {
        const val ACTION_APP_REFRESH: String = "com.haoqing.setting.APP_REFRESH"
        const val ACTION_SYSTEM_REFRESH_FREQ: String = "com.haoqing.action.USER_SETTINGS"
        const val ACTION_DISPLAY_SETTINGS: String = Settings.ACTION_DISPLAY_SETTINGS
        const val ACTION_FULL_REFRESH: String = "com.haoqing.action.FULL_REFRESH"
        const val SYSTEM_UI_PACKAGE: String = "com.android.systemui"
        const val FEATURE_EINK: String = "android.software.eink"
        const val EINK_SERVICE_NAME: String = "eink"
        const val KEY_FULLSCREEN_FLUSH: String = "fullscreen_flush"
        const val KEY_LAUNCHER_FULL_REFRESH: String = "haoqing_launcher_full_refresh"
        const val KEY_LAUNCHER_FULL_REFRESH_COUNT: String = "haoqing_launcher_full_refresh_count"

        val DIRECT_REFRESH_METHODS: List<String> = listOf(
            "fullRefreshNoDelay",
            "sendOneFullFrame"
        )

        val PREFERRED_SETTINGS_PACKAGES: List<String> = listOf(
            "com.haoqing.settings",
            "com.haoqing.app.hqreader"
        )

        val SYSTEM_FREQ_PACKAGES: List<String> = listOf(
            "com.android.settings"
        )
    }
}

/**
 * Composable [DevicePort] decorator wiring [DeviceAction.FullRefresh] and
 * [DeviceAction.Settings] ([Section.REFRESH]) to [RefreshCoordinator] and [RefreshExecutor].
 */
class RefreshDevicePort(
    private val delegate: DevicePort,
    private val coordinator: RefreshCoordinator,
    private val executor: RefreshExecutor
) : DevicePort {
    override fun perform(action: DeviceAction): ActionResult = when (action) {
        DeviceAction.FullRefresh -> coordinator.requestManualRefresh().toActionResult()
        is DeviceAction.Settings -> if (action.section == Section.REFRESH) {
            executor.openRefreshSettings().toActionResult()
        } else {
            delegate.perform(action)
        }
        else -> delegate.perform(action)
    }
}

/**
 * Process-scoped holder sharing one [RefreshCoordinator] across MainActivity, HomeActivity,
 * and LibraryActivity without retaining any Activity reference or writing transitions to disk.
 */
class RefreshSession private constructor(appContext: Context) {
    private val debug = appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val store = SharedPrefsRefreshIntervalStore(appContext)
    fun trace(message: String) {
        if (debug) android.util.Log.d("InkHomeRefresh", message)
    }

    fun syncInterval(interval: RefreshInterval) {
        coordinator.syncInterval(interval)
        trace("interval=$interval pending=${coordinator.state.pendingTransitions}")
    }

    fun observeSystemRefresh(): Pair<Boolean, Int?> {
        val hasSystemSettings = adapter.hasSystemRefreshFrequencySettings()
        val sysFreq = adapter.probeHardware().oemSystemFullRefresh
        if (hasSystemSettings && sysFreq != null) {
            val synced = if (sysFreq > 0) RefreshInterval.Every(sysFreq) else RefreshInterval.Off
            if (synced != coordinator.state.interval) {
                syncInterval(synced)
            }
        }
        return hasSystemSettings to sysFreq
    }

    fun resume() {
        coordinator.onVisibilityChanged(true)
        val (hasSys, sysFreq) = observeSystemRefresh()
        if (!hasSys || sysFreq == null) {
            store.loadInterval()?.let { if (it != coordinator.state.interval) syncInterval(it) }
        }
    }

    val ids: SessionTransitionIds = SessionTransitionIds()
    private val deviceProfile = app.inkhome.integration.device.EinkDeviceProfileRegistry.current(appContext)
    val adapter: MeebookRefreshAdapter = MeebookRefreshAdapter(
        env = RealAndroidRefreshEnvironment(appContext),
        enableAndroidDisplayFallback = deviceProfile.supportsSystemDisplayFallback,
        fallbackHint = deviceProfile.refreshFallbackHint
    )
    val coordinator: RefreshCoordinator = RefreshCoordinator(
        executor = adapter,
        initialInterval = store.loadInterval()
            ?: RefreshInterval.Every(RefreshInterval.DEFAULT_INTERVAL)
    )

    init {
        if (debug) {
            val hw = adapter.probeHardware()
            trace(
                "hw einkFeature=${hw.hasEinkFeature} svc=${hw.einkServiceClass} " +
                    "method=${hw.einkDirectMethod} sysui=${hw.systemUiPackageAvailable} " +
                    "flush=${hw.oemFullscreenFlush} count=${hw.oemLauncherRefreshCount} " +
                    "methods=${hw.einkPublicMethods}"
            )
        }
    }

    fun wrapDevicePort(delegate: DevicePort): DevicePort {
        val port = RefreshDevicePort(delegate, coordinator, adapter)
        return DevicePort { action ->
            val result = port.perform(action)
            when {
                action == DeviceAction.FullRefresh ->
                    trace("manual=${result.javaClass.simpleName} last=${coordinator.state.lastResult} pending=${coordinator.state.pendingTransitions}")
                action is DeviceAction.Settings && action.section == Section.REFRESH ->
                    trace("settings=${result.javaClass.simpleName}")
            }
            result
        }
    }

    companion object {
        @Volatile
        private var instance: RefreshSession? = null

        fun get(context: Context): RefreshSession =
            instance ?: synchronized(this) {
                instance ?: RefreshSession(context.applicationContext).also { instance = it }
            }
    }
}
