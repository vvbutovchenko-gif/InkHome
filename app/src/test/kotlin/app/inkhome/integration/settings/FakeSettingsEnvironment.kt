package app.inkhome.integration.settings

/**
 * In-memory test double for [AndroidSettingsEnvironment].
 * Strictly confined to `src/test`; never shipped in production sources.
 */
class FakeAndroidSettingsEnvironment(
    initialTargets: Map<String, List<ResolvedSettingsTarget>> = emptyMap(),
    private val powerObservation: PowerObservation = PowerObservation(
        screenOffTimeoutMs = 300_000,
        shutdownTimeoutRaw = 30,
        shutdownTimeoutUnitsConfirmed = false,
        shutdownTimeoutOriginConfirmed = false
    )
) : AndroidSettingsEnvironment {

    private val targetsByAction = linkedMapOf<String, MutableList<ResolvedSettingsTarget>>().apply {
        initialTargets.forEach { (action, list) -> put(action, list.toMutableList()) }
    }
    private val outcomeByComponent = linkedMapOf<String, SettingsLaunchOutcome>()
    private val outcomeByAction = linkedMapOf<String, SettingsLaunchOutcome>()

    val queriedActions = mutableListOf<String>()
    val launchCalls = mutableListOf<ResolvedSettingsTarget>()
    val openedScreens = mutableListOf<ResolvedSettingsTarget>()

    fun register(vararg targets: ResolvedSettingsTarget) {
        for (target in targets) {
            targetsByAction.getOrPut(target.action) { mutableListOf() }.add(target)
        }
    }

    fun setTargets(action: String, targets: List<ResolvedSettingsTarget>) {
        targetsByAction[action] = targets.toMutableList()
    }

    fun setLaunchOutcome(componentLabel: String, outcome: SettingsLaunchOutcome) {
        outcomeByComponent[componentLabel] = outcome
    }

    fun setActionLaunchOutcome(action: String, outcome: SettingsLaunchOutcome) {
        outcomeByAction[action] = outcome
    }

    override fun queryTargets(action: String): List<ResolvedSettingsTarget> {
        queriedActions += action
        return targetsByAction[action]?.toList().orEmpty()
    }

    override fun launchTarget(target: ResolvedSettingsTarget): SettingsLaunchOutcome {
        launchCalls += target
        val outcome = outcomeByComponent[target.componentLabel]
            ?: outcomeByAction[target.action]
            ?: SettingsLaunchOutcome.LAUNCHED
        if (outcome == SettingsLaunchOutcome.LAUNCHED) {
            openedScreens += target
        }
        return outcome
    }

    override fun readPowerObservation(): PowerObservation = powerObservation

    companion object {
        fun verifiedTarget(
            action: String,
            packageName: String = "com.haoqing.settings",
            className: String = "com.haoqing.settings.TargetActivity",
            priority: Int = 0
        ): ResolvedSettingsTarget = ResolvedSettingsTarget(
            action = action,
            packageName = packageName,
            className = className,
            exported = true,
            enabled = true,
            isSystemApp = true,
            requiredPermission = null,
            permissionGranted = true,
            priority = priority
        )

        fun fullMeebookE6(): FakeAndroidSettingsEnvironment = FakeAndroidSettingsEnvironment().apply {
            register(
                verifiedTarget(SettingsActions.ACTION_POWER_SETTINGS, "com.haoqing.settings", "com.haoqing.settings.PowerSettingsActivity"),
                verifiedTarget(SettingsActions.ACTION_GESTURE_SETTING, "com.haoqing.settings", "com.haoqing.settings.GestureSettingActivity"),
                verifiedTarget(SettingsActions.ACTION_GESTURE_SETTING1, "com.haoqing.settings", "com.haoqing.settings.GestureSetting1Activity"),
                verifiedTarget(SettingsActions.ACTION_KEY_SETTING, "com.haoqing.settings", "com.haoqing.settings.KeySettingActivity"),
                verifiedTarget(SettingsActions.ACTION_KEY_CUSTOMIZATION, "com.haoqing.settings", "com.haoqing.settings.KeyCustomizationActivity"),
                verifiedTarget(SettingsActions.ACTION_WALLPAPER_SETTINGS, "com.android.settings", "com.android.settings.WallpaperTypeSettings"),
                verifiedTarget(SettingsActions.ACTION_WALLPAPER_SELECTION, "com.haoqing.settings", "com.haoqing.settings.WallpaperSelectionActivity"),
                verifiedTarget(SettingsActions.ACTION_WIFI_PANEL, "com.android.settings", "com.android.settings.panel.SettingsPanelActivity"),
                verifiedTarget(SettingsActions.ACTION_WIFI_SETTINGS, "com.android.settings", "com.android.settings.Settings\$WifiSettingsActivity"),
                verifiedTarget(SettingsActions.ACTION_HOME_SETTINGS, "com.android.settings", "com.android.settings.Settings\$HomeSettingsActivity"),
                verifiedTarget(SettingsActions.ACTION_SYSTEM_SETTINGS, "com.haoqing.settings", "com.haoqing.settings.HaoqingSettingsActivity", priority = 100)
            )
        }

        fun stockAndroidWithoutMeeOs(): FakeAndroidSettingsEnvironment = FakeAndroidSettingsEnvironment().apply {
            register(
                verifiedTarget(SettingsActions.ACTION_WIFI_SETTINGS, "com.android.settings", "com.android.settings.Settings\$WifiSettingsActivity"),
                verifiedTarget(SettingsActions.ACTION_HOME_SETTINGS, "com.android.settings", "com.android.settings.Settings\$HomeSettingsActivity"),
                verifiedTarget(SettingsActions.ACTION_SYSTEM_SETTINGS, "com.android.settings", "com.android.settings.Settings")
            )
        }
    }
}

/**
 * In-memory [GesturePreferenceStore] fake for unit testing persistence, corruption recovery,
 * write deduplication, and reset semantics.
 */
class InMemoryGesturePreferenceStore(
    initialRaw: Map<String, Any?> = emptyMap()
) : GesturePreferenceStore {
    private val backing = linkedMapOf<String, Any?>().apply { putAll(initialRaw) }
    var saveWriteCount: Int = 0
        private set
    var resetCount: Int = 0
        private set

    fun putCorruptedRaw(key: String, value: Any?) {
        backing[key] = value
    }

    override fun load(): GestureConfig = GestureConfig.decode(backing)

    override fun save(config: GestureConfig): Boolean {
        val encoded = config.encode()
        if (backing == encoded) return false
        backing.clear()
        backing.putAll(encoded)
        saveWriteCount++
        return true
    }

    override fun reset(): GestureConfig {
        resetCount++
        backing.clear()
        backing.putAll(GestureConfig.DEFAULT.encode())
        saveWriteCount++
        return GestureConfig.DEFAULT
    }
}
