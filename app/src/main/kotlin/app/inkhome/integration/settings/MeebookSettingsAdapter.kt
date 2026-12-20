package app.inkhome.integration.settings

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section

/**
 * Narrow Android framework boundary for [MeebookSettingsAdapter] so resolution,
 * package visibility, ambiguity, permission denial, disappeared targets, and fallback
 * paths are unit-tested on JVM without Robolectric or physical E6.
 */
interface AndroidSettingsEnvironment {
    fun queryTargets(action: String): List<ResolvedSettingsTarget>
    fun launchTarget(target: ResolvedSettingsTarget): SettingsLaunchOutcome
    fun readPowerObservation(): PowerObservation = PowerObservation()
}

/**
 * Production Android 11+ (API 30+) environment for Meebook E6.
 *
 * - Holds only `applicationContext`; never retains an Activity reference.
 * - Never writes any system settings (sleep/shutdown timers and hardware keys remain owned by MEE OS).
 * - Launches only verified explicit [ComponentName] targets.
 */
class RealAndroidSettingsEnvironment(private val context: Context) : AndroidSettingsEnvironment {
    private val appContext = context.applicationContext

    @Suppress("DEPRECATION")
    override fun queryTargets(action: String): List<ResolvedSettingsTarget> {
        if (action.isBlank()) return emptyList()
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
        return matches.mapNotNull { resolveInfo ->
            val info = resolveInfo.activityInfo ?: return@mapNotNull null
            val appInfo = info.applicationInfo
            val flags = appInfo?.flags ?: 0
            val isSystem = (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            val requiredPermission = info.permission?.takeIf { it.isNotBlank() }
                ?: appInfo?.permission?.takeIf { it.isNotBlank() }
            val permissionGranted = requiredPermission == null || try {
                pm.checkPermission(requiredPermission, appContext.packageName) == PackageManager.PERMISSION_GRANTED
            } catch (_: RuntimeException) {
                false
            }
            ResolvedSettingsTarget(
                action = action,
                packageName = info.packageName.orEmpty(),
                className = info.name.orEmpty(),
                exported = info.exported,
                enabled = isComponentEffectivelyEnabled(pm, info),
                isSystemApp = isSystem,
                requiredPermission = requiredPermission,
                permissionGranted = permissionGranted,
                priority = resolveInfo.priority
            )
        }
    }

    override fun launchTarget(target: ResolvedSettingsTarget): SettingsLaunchOutcome {
        val intent = Intent(target.action)
            .setComponent(ComponentName(target.packageName, target.className))
            .apply { if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return try {
            context.startActivity(intent)
            SettingsLaunchOutcome.LAUNCHED
        } catch (_: ActivityNotFoundException) {
            SettingsLaunchOutcome.NOT_FOUND
        } catch (_: SecurityException) {
            SettingsLaunchOutcome.SECURITY_DENIED
        } catch (_: RuntimeException) {
            SettingsLaunchOutcome.ERROR
        }
    }

    /**
     * Strictly read-only diagnostic read of power timeout keys.
     * Never writes values and never interprets `shutdown_timeout` units or countdown origin.
     */
    override fun readPowerObservation(): PowerObservation {
        val cr = appContext.contentResolver
        var error: String? = null
        val screenOff = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT)
        } catch (_: Settings.SettingNotFoundException) {
            null
        } catch (_: SecurityException) {
            error = "security_denied"
            null
        } catch (e: RuntimeException) {
            error = e.javaClass.simpleName
            null
        }
        val shutdownRaw = readOptionalInt(
            { Settings.System.getInt(cr, KEY_SHUTDOWN_TIMEOUT) },
            { Settings.Global.getInt(cr, KEY_SHUTDOWN_TIMEOUT) }
        )
        return PowerObservation(
            screenOffTimeoutMs = screenOff,
            shutdownTimeoutRaw = shutdownRaw,
            shutdownTimeoutUnitsConfirmed = false,
            shutdownTimeoutOriginConfirmed = false,
            readError = error
        )
    }

    private fun readOptionalInt(vararg readers: () -> Int): Int? {
        for (reader in readers) {
            try {
                return reader()
            } catch (_: Settings.SettingNotFoundException) {
                // Try next namespace.
            } catch (_: SecurityException) {
                // Ignore restricted namespace.
            } catch (_: RuntimeException) {
                // Ignore provider errors.
            }
        }
        return null
    }

    private fun isComponentEffectivelyEnabled(pm: PackageManager, info: ActivityInfo): Boolean {
        val pkg = info.packageName ?: return false
        val cls = info.name ?: return false
        val appInfo = info.applicationInfo ?: return false
        val appState = try {
            pm.getApplicationEnabledSetting(pkg)
        } catch (_: RuntimeException) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        val appEnabled = when (appState) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> appInfo.enabled
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }
        if (!appEnabled) return false

        val componentState = try {
            pm.getComponentEnabledSetting(ComponentName(pkg, cls))
        } catch (_: RuntimeException) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        return when (componentState) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> info.enabled
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }
    }

    companion object {
        private const val KEY_SHUTDOWN_TIMEOUT = "shutdown_timeout"
    }
}

/**
 * Verifies and launches Meebook E6 and standard Android system settings sections.
 *
 * Guarantees:
 * - Never launches an unverified recipient (checks enabled, exported, required permission,
 *   system application flag, trusted package allowlist, and non-ResolverActivity component).
 * - Detects ambiguity when multiple eligible targets share the top priority for an action
 *   and refuses to guess blindly.
 * - Launches at most one screen per user tap (returns immediately on first successful launch).
 * - Falls back to verified `android.settings.SETTINGS` with a concise Russian hint when direct
 *   navigation is unavailable, ambiguous, or fails at launch.
 * - Never writes system settings (sleep/auto-shutdown timers and hardware keys remain with MEE OS).
 */
class MeebookSettingsAdapter(
    private val env: AndroidSettingsEnvironment,
    private val extraTrustedPackages: Set<String> = emptySet(),
    private val enableAndroidDisplayPowerFallback: Boolean = false
) {
    private val systemTrustedPackages: Set<String> =
        SettingsTrustedPackages.SYSTEM_SETTINGS_PACKAGES + extraTrustedPackages
    private val oemTrustedPackages: Set<String> =
        SettingsTrustedPackages.MEE_OS_PACKAGES + extraTrustedPackages
    private val wallpaperTrustedPackages: Set<String> =
        SettingsTrustedPackages.WALLPAPER_PACKAGES + extraTrustedPackages
    private val homeTrustedPackages: Set<String> =
        SettingsTrustedPackages.HOME_SETTINGS_PACKAGES + extraTrustedPackages

    private sealed interface TargetResolution {
        data object NoMatch : TargetResolution
        data class Rejected(val reasons: List<TargetRejectionReason>, val count: Int) : TargetResolution
        data class Ambiguous(val candidates: List<ResolvedSettingsTarget>) : TargetResolution
        data class Unique(val target: ResolvedSettingsTarget) : TargetResolution
    }

    fun candidatesFor(section: Section): List<SettingsCandidateSpec> = when (section) {
        Section.POWER -> buildList {
            add(SettingsCandidateSpec(SettingsActions.ACTION_POWER_SETTINGS, oemTrustedPackages))
            if (enableAndroidDisplayPowerFallback) {
                add(SettingsCandidateSpec(SettingsActions.ACTION_DISPLAY_SETTINGS, systemTrustedPackages))
            }
        }
        Section.GESTURES -> listOf(
            SettingsCandidateSpec(SettingsActions.ACTION_GESTURE_SETTING, oemTrustedPackages),
            SettingsCandidateSpec(SettingsActions.ACTION_GESTURE_SETTING1, oemTrustedPackages)
        )
        Section.KEYS -> listOf(
            SettingsCandidateSpec(SettingsActions.ACTION_KEY_SETTING, oemTrustedPackages),
            SettingsCandidateSpec(SettingsActions.ACTION_KEY_CUSTOMIZATION, oemTrustedPackages)
        )
        Section.WALLPAPER -> listOf(
            SettingsCandidateSpec(SettingsActions.ACTION_WALLPAPER_SETTINGS, wallpaperTrustedPackages),
            SettingsCandidateSpec(SettingsActions.ACTION_WALLPAPER_SELECTION, wallpaperTrustedPackages)
        )
        Section.WIFI -> listOf(
            SettingsCandidateSpec(SettingsActions.ACTION_WIFI_PANEL, systemTrustedPackages),
            SettingsCandidateSpec(SettingsActions.ACTION_WIFI_SETTINGS, systemTrustedPackages)
        )
        Section.HOME -> listOf(
            SettingsCandidateSpec(SettingsActions.ACTION_HOME_SETTINGS, homeTrustedPackages)
        )
        Section.SYSTEM -> listOf(
            SettingsCandidateSpec(SettingsActions.ACTION_SYSTEM_SETTINGS, systemTrustedPackages)
        )
        Section.REFRESH -> emptyList()
    }

    fun validateTarget(
        target: ResolvedSettingsTarget,
        allowedPackages: Set<String>
    ): List<TargetRejectionReason> {
        val reasons = mutableListOf<TargetRejectionReason>()
        if (target.packageName.isBlank() || target.className.isBlank()) {
            reasons += TargetRejectionReason.BLANK_COMPONENT
        }
        if (target.packageName == "android" || target.className.endsWith(".ResolverActivity")) {
            reasons += TargetRejectionReason.RESOLVER_STUB
        }
        if (!target.enabled) {
            reasons += TargetRejectionReason.DISABLED
        }
        if (!target.exported) {
            reasons += TargetRejectionReason.NOT_EXPORTED
        }
        if (!target.isSystemApp) {
            reasons += TargetRejectionReason.NOT_SYSTEM_APP
        }
        if (target.packageName !in allowedPackages) {
            reasons += TargetRejectionReason.UNTRUSTED_PACKAGE
        }
        if (!target.requiredPermission.isNullOrBlank() && !target.permissionGranted) {
            reasons += TargetRejectionReason.PERMISSION_REQUIRED
        }
        return reasons
    }

    fun probeSection(section: Section): SectionProbeReport {
        if (section == Section.REFRESH) {
            return SectionProbeReport(
                section = section,
                availability = SectionAvailability.UNAVAILABLE,
                note = SettingsStrings.REFRESH_DELEGATED_ONLY
            )
        }
        val ambiguousActions = mutableListOf<String>()
        for (spec in candidatesFor(section)) {
            when (val resolution = resolveCandidate(spec)) {
                is TargetResolution.Unique -> {
                    return SectionProbeReport(
                        section = section,
                        availability = SectionAvailability.DIRECT_AVAILABLE,
                        directAction = spec.action,
                        directComponent = resolution.target.componentLabel
                    )
                }
                is TargetResolution.Ambiguous -> ambiguousActions += spec.action
                TargetResolution.NoMatch,
                is TargetResolution.Rejected -> Unit
            }
        }
        if (section != Section.SYSTEM) {
            val fallbackSpec = SettingsCandidateSpec(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                systemTrustedPackages
            )
            when (val fallback = resolveCandidate(fallbackSpec)) {
                is TargetResolution.Unique -> {
                    return SectionProbeReport(
                        section = section,
                        availability = SectionAvailability.FALLBACK_ONLY,
                        fallbackComponent = fallback.target.componentLabel,
                        ambiguousActions = ambiguousActions,
                        note = SettingsStrings.fallbackHintFor(section)
                    )
                }
                is TargetResolution.Ambiguous -> ambiguousActions += fallbackSpec.action
                TargetResolution.NoMatch,
                is TargetResolution.Rejected -> Unit
            }
        }
        return SectionProbeReport(
            section = section,
            availability = SectionAvailability.UNAVAILABLE,
            ambiguousActions = ambiguousActions,
            note = if (ambiguousActions.isNotEmpty()) {
                SettingsStrings.AMBIGUOUS_NO_FALLBACK
            } else {
                SettingsStrings.UNAVAILABLE_NO_FALLBACK
            }
        )
    }

    fun probeAllSections(): Map<Section, SectionProbeReport> =
        HANDLED_SECTIONS.associateWith { probeSection(it) }

    fun observePowerPolicy(): PowerObservation = env.readPowerObservation()

    fun openSection(section: Section): SettingsOpenResult {
        if (section == Section.REFRESH) {
            return SettingsOpenResult(
                section = section,
                outcome = SettingsOpenOutcome.UNAVAILABLE,
                actionResult = ActionResult.Unsupported(SettingsStrings.REFRESH_DELEGATED_ONLY),
                hint = SettingsStrings.REFRESH_DELEGATED_ONLY
            )
        }

        val attempts = mutableListOf<SettingsCandidateAttempt>()
        var sawPermissionIssue = false
        var sawLaunchFailure = false
        var sawAmbiguous = false

        for (spec in candidatesFor(section)) {
            when (val resolution = resolveCandidate(spec)) {
                TargetResolution.NoMatch -> {
                    attempts += SettingsCandidateAttempt(
                        action = spec.action,
                        isFallback = false,
                        status = CandidateAttemptStatus.NO_MATCH
                    )
                }
                is TargetResolution.Rejected -> {
                    if (TargetRejectionReason.PERMISSION_REQUIRED in resolution.reasons) {
                        sawPermissionIssue = true
                    }
                    attempts += SettingsCandidateAttempt(
                        action = spec.action,
                        isFallback = false,
                        status = CandidateAttemptStatus.REJECTED,
                        rejectionReasons = resolution.reasons,
                        matchedCount = resolution.count
                    )
                }
                is TargetResolution.Ambiguous -> {
                    sawAmbiguous = true
                    attempts += SettingsCandidateAttempt(
                        action = spec.action,
                        isFallback = false,
                        status = CandidateAttemptStatus.AMBIGUOUS,
                        matchedCount = resolution.candidates.size
                    )
                }
                is TargetResolution.Unique -> {
                    val target = resolution.target
                    when (env.launchTarget(target)) {
                        SettingsLaunchOutcome.LAUNCHED -> {
                            attempts += SettingsCandidateAttempt(
                                action = spec.action,
                                isFallback = false,
                                status = CandidateAttemptStatus.LAUNCHED,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                            return SettingsOpenResult(
                                section = section,
                                outcome = SettingsOpenOutcome.DIRECT_OPENED,
                                actionResult = ActionResult.SettingsOpened,
                                launchedAction = spec.action,
                                launchedComponent = target.componentLabel,
                                usedFallback = false,
                                hint = null,
                                attempts = attempts
                            )
                        }
                        SettingsLaunchOutcome.SECURITY_DENIED -> {
                            sawPermissionIssue = true
                            sawLaunchFailure = true
                            attempts += SettingsCandidateAttempt(
                                action = spec.action,
                                isFallback = false,
                                status = CandidateAttemptStatus.LAUNCH_SECURITY_DENIED,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                        }
                        SettingsLaunchOutcome.NOT_FOUND -> {
                            sawLaunchFailure = true
                            attempts += SettingsCandidateAttempt(
                                action = spec.action,
                                isFallback = false,
                                status = CandidateAttemptStatus.LAUNCH_NOT_FOUND,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                        }
                        SettingsLaunchOutcome.ERROR -> {
                            sawLaunchFailure = true
                            attempts += SettingsCandidateAttempt(
                                action = spec.action,
                                isFallback = false,
                                status = CandidateAttemptStatus.LAUNCH_ERROR,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                        }
                    }
                }
            }
        }

        // Direct path failed or unavailable: try single verified fallback to android.settings.SETTINGS.
        if (section != Section.SYSTEM) {
            val fallbackSpec = SettingsCandidateSpec(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                systemTrustedPackages
            )
            when (val resolution = resolveCandidate(fallbackSpec)) {
                TargetResolution.NoMatch -> {
                    attempts += SettingsCandidateAttempt(
                        action = fallbackSpec.action,
                        isFallback = true,
                        status = CandidateAttemptStatus.NO_MATCH
                    )
                }
                is TargetResolution.Rejected -> {
                    if (TargetRejectionReason.PERMISSION_REQUIRED in resolution.reasons) {
                        sawPermissionIssue = true
                    }
                    attempts += SettingsCandidateAttempt(
                        action = fallbackSpec.action,
                        isFallback = true,
                        status = CandidateAttemptStatus.REJECTED,
                        rejectionReasons = resolution.reasons,
                        matchedCount = resolution.count
                    )
                }
                is TargetResolution.Ambiguous -> {
                    sawAmbiguous = true
                    attempts += SettingsCandidateAttempt(
                        action = fallbackSpec.action,
                        isFallback = true,
                        status = CandidateAttemptStatus.AMBIGUOUS,
                        matchedCount = resolution.candidates.size
                    )
                }
                is TargetResolution.Unique -> {
                    val target = resolution.target
                    when (env.launchTarget(target)) {
                        SettingsLaunchOutcome.LAUNCHED -> {
                            val hint = SettingsStrings.fallbackHintFor(section)
                            attempts += SettingsCandidateAttempt(
                                action = fallbackSpec.action,
                                isFallback = true,
                                status = CandidateAttemptStatus.LAUNCHED,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                            return SettingsOpenResult(
                                section = section,
                                outcome = SettingsOpenOutcome.FALLBACK_SETTINGS_OPENED,
                                actionResult = ActionResult.SettingsOpened,
                                launchedAction = fallbackSpec.action,
                                launchedComponent = target.componentLabel,
                                usedFallback = true,
                                hint = hint,
                                attempts = attempts
                            )
                        }
                        SettingsLaunchOutcome.SECURITY_DENIED -> {
                            sawPermissionIssue = true
                            sawLaunchFailure = true
                            attempts += SettingsCandidateAttempt(
                                action = fallbackSpec.action,
                                isFallback = true,
                                status = CandidateAttemptStatus.LAUNCH_SECURITY_DENIED,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                        }
                        SettingsLaunchOutcome.NOT_FOUND -> {
                            sawLaunchFailure = true
                            attempts += SettingsCandidateAttempt(
                                action = fallbackSpec.action,
                                isFallback = true,
                                status = CandidateAttemptStatus.LAUNCH_NOT_FOUND,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                        }
                        SettingsLaunchOutcome.ERROR -> {
                            sawLaunchFailure = true
                            attempts += SettingsCandidateAttempt(
                                action = fallbackSpec.action,
                                isFallback = true,
                                status = CandidateAttemptStatus.LAUNCH_ERROR,
                                component = target.componentLabel,
                                matchedCount = 1
                            )
                        }
                    }
                }
            }
        }

        return when {
            sawPermissionIssue -> {
                val hint = SettingsStrings.PERMISSION_DENIED_NO_FALLBACK
                SettingsOpenResult(
                    section = section,
                    outcome = SettingsOpenOutcome.PERMISSION_DENIED,
                    actionResult = ActionResult.Failure(hint),
                    hint = hint,
                    attempts = attempts
                )
            }
            sawLaunchFailure -> {
                val hint = SettingsStrings.LAUNCH_FAILED_NO_FALLBACK
                SettingsOpenResult(
                    section = section,
                    outcome = SettingsOpenOutcome.LAUNCH_FAILED,
                    actionResult = ActionResult.Failure(hint),
                    hint = hint,
                    attempts = attempts
                )
            }
            sawAmbiguous -> {
                val hint = SettingsStrings.AMBIGUOUS_NO_FALLBACK
                SettingsOpenResult(
                    section = section,
                    outcome = SettingsOpenOutcome.UNAVAILABLE,
                    actionResult = ActionResult.Unsupported(hint),
                    hint = hint,
                    attempts = attempts
                )
            }
            else -> {
                val hint = SettingsStrings.UNAVAILABLE_NO_FALLBACK
                SettingsOpenResult(
                    section = section,
                    outcome = SettingsOpenOutcome.UNAVAILABLE,
                    actionResult = ActionResult.Unsupported(hint),
                    hint = hint,
                    attempts = attempts
                )
            }
        }
    }

    private fun resolveCandidate(spec: SettingsCandidateSpec): TargetResolution {
        val rawTargets = env.queryTargets(spec.action).filter { it.action == spec.action }
        if (rawTargets.isEmpty()) return TargetResolution.NoMatch

        val eligibleByComponent = linkedMapOf<String, ResolvedSettingsTarget>()
        val rejectionReasons = linkedSetOf<TargetRejectionReason>()
        for (target in rawTargets) {
            val reasons = validateTarget(target, spec.allowedPackages)
            if (reasons.isEmpty()) {
                val existing = eligibleByComponent[target.componentLabel]
                if (existing == null || target.priority > existing.priority) {
                    eligibleByComponent[target.componentLabel] = target
                }
            } else {
                rejectionReasons += reasons
            }
        }

        val eligible = eligibleByComponent.values.toList()
        if (eligible.isEmpty()) {
            return TargetResolution.Rejected(rejectionReasons.toList(), rawTargets.size)
        }
        if (eligible.size == 1) {
            return TargetResolution.Unique(eligible.first())
        }

        val maxPriority = eligible.maxOf { it.priority }
        val topPriorityTargets = eligible.filter { it.priority == maxPriority }
        return if (topPriorityTargets.size == 1) {
            TargetResolution.Unique(topPriorityTargets.first())
        } else {
            TargetResolution.Ambiguous(topPriorityTargets)
        }
    }

    companion object {
        val HANDLED_SECTIONS: List<Section> = listOf(
            Section.POWER,
            Section.GESTURES,
            Section.KEYS,
            Section.WALLPAPER,
            Section.WIFI,
            Section.HOME,
            Section.SYSTEM
        )
    }
}

/**
 * Composable [DevicePort] decorator handling [DeviceAction.Settings] for all sections except
 * [Section.REFRESH] (which belongs to IH-09). Every other [DeviceAction] (`Home`, `Back`,
 * `FullRefresh`, `LightPanel`, `Recents`, `SetLight`, `Settings(Section.REFRESH)`) is forwarded
 * untouched exactly once to [delegate].
 */
class SettingsDevicePort(
    private val delegate: DevicePort,
    private val adapter: MeebookSettingsAdapter,
    private val onResult: ((SettingsOpenResult) -> Unit)? = null
) : DevicePort {

    var lastResult: SettingsOpenResult? = null
        private set

    override fun perform(action: DeviceAction): ActionResult = when (action) {
        is DeviceAction.Settings -> if (action.section == Section.REFRESH) {
            delegate.perform(action)
        } else {
            val result = adapter.openSection(action.section)
            lastResult = result
            onResult?.invoke(result)
            result.actionResult
        }
        else -> delegate.perform(action)
    }
}

/**
 * Application-scoped entry point for IH-11 settings routing and gesture preferences.
 * Holds only `applicationContext` and never retains an Activity reference.
 */
class SettingsSession(appContext: Context) {
    private val safeContext = appContext.applicationContext
    private val debug = (safeContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val deviceProfile = app.inkhome.integration.device.EinkDeviceProfileRegistry.current(safeContext)
    val adapter: MeebookSettingsAdapter = MeebookSettingsAdapter(
        env = RealAndroidSettingsEnvironment(appContext),
        extraTrustedPackages = deviceProfile.trustedSettingsPackages,
        enableAndroidDisplayPowerFallback = deviceProfile.supportsSystemDisplayFallback
    )
    val gestureStore: SharedPrefsGestureStore = SharedPrefsGestureStore(safeContext)

    fun trace(message: String) {
        if (debug) android.util.Log.d(LOG_TAG, message)
    }

    fun wrapDevicePort(
        delegate: DevicePort,
        onResult: ((SettingsOpenResult) -> Unit)? = null
    ): SettingsDevicePort = SettingsDevicePort(delegate, adapter) { result ->
        trace(
            "section=${result.section} outcome=${result.outcome} " +
                "fallback=${result.usedFallback} component=${result.launchedComponent ?: "-"}"
        )
        onResult?.invoke(result)
    }

    companion object {
        const val LOG_TAG: String = "InkHomeSettings"
    }
}
