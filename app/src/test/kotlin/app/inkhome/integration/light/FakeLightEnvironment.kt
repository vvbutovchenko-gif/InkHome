package app.inkhome.integration.light

import java.util.concurrent.atomic.AtomicBoolean

internal object TestLightScales {
    const val MODEL_TEST = "E6-SIM"
    const val FW_V1 = "SIM-V1.0"
    const val FW_V2 = "SIM-V2.0"

    fun linear100(
        model: String = MODEL_TEST,
        firmware: String = FW_V1,
        scaleId: String = "sim-linear-100"
    ): MonotonicTableLightScale = MonotonicTableLightScale(
        scaleId = scaleId,
        supportedModel = model,
        supportedFirmware = firmware,
        steps = (1..100).map { ScalePoint(percent = it, rawValue = it) },
        supportsExplicitOffFlag = true,
        rawOffValue = null
    )

    fun nonLinearDiscrete(
        model: String = MODEL_TEST,
        firmware: String = FW_V1,
        scaleId: String = "sim-nonlinear-6"
    ): MonotonicTableLightScale = MonotonicTableLightScale(
        scaleId = scaleId,
        supportedModel = model,
        supportedFirmware = firmware,
        steps = listOf(
            ScalePoint(percent = 3, rawValue = 1),
            ScalePoint(percent = 10, rawValue = 4),
            ScalePoint(percent = 25, rawValue = 12),
            ScalePoint(percent = 50, rawValue = 36),
            ScalePoint(percent = 75, rawValue = 90),
            ScalePoint(percent = 100, rawValue = 255)
        ),
        supportsExplicitOffFlag = true,
        rawOffValue = null
    )
}

internal class InMemoryLightPreferenceStore(
    initial: LightPreference? = null,
    private val throwOnLoad: Boolean = false
) : LightPreferenceStore {
    var stored: LightPreference? = initial
        private set
    var saveCallCount: Int = 0
        private set
    var diskWriteCount: Int = 0
        private set

    override fun load(): LightPreference? {
        if (throwOnLoad) throw ClassCastException("Corrupted preference entry")
        return stored
    }

    override fun save(preference: LightPreference): Boolean {
        saveCallCount++
        if (stored == preference) return false
        stored = preference
        diskWriteCount++
        return true
    }

    fun resetCounts() {
        saveCallCount = 0
        diskWriteCount = 0
    }
}

internal class FakeLightSystemGateway(
    override var deviceModel: String = TestLightScales.MODEL_TEST,
    override var firmwareId: String = TestLightScales.FW_V1,
    override var verifiedScale: LightScale? = TestLightScales.linear100()
) : LightSystemGateway {

    var canReadRaw: Boolean = true
    var canWriteDirect: Boolean = true
    var canOpenSystemPanel: Boolean = false
    var writeSettingsGranted: Boolean = true
    var panelTargets: List<String> = emptyList()
    var capabilityReason: String = ""

    var currentReading: RawLightReading = RawLightReading(
        rawValue = null,
        powerFlag = LightPowerState.UNKNOWN,
        firmwareId = firmwareId
    )

    var readException: RuntimeException? = null
    var writeException: RuntimeException? = null
    var scriptedWriteOutcomes: ArrayDeque<LightWriteOutcome> = ArrayDeque()
    var scriptedPanelOutcome: LightPanelOutcome? = null

    var readCount: Int = 0
        private set
    var writeLevelCount: Int = 0
        private set
    var writePowerOffCount: Int = 0
        private set
    val totalWriteCount: Int get() = writeLevelCount + writePowerOffCount
    var openPanelCount: Int = 0
        private set
    var totalSubscriptionsCreated: Int = 0
        private set

    val writtenRawLevels: MutableList<Pair<Int, Int>> = mutableListOf()

    private val subscribers = linkedSetOf<(RawLightReading) -> Unit>()

    val activeSubscriptions: Int get() = subscribers.size

    fun setConfirmedLevel(
        percent: Int,
        profile: LightProfileInfo? = currentReading.profile
    ) {
        val scale = verifiedScale ?: error("verifiedScale required for setConfirmedLevel")
        val conv = scale.percentToRaw(percent)
        currentReading = RawLightReading(
            rawValue = conv.targetRaw,
            powerFlag = LightPowerState.ON,
            profile = profile,
            firmwareId = firmwareId
        )
    }

    fun setConfirmedOff(profile: LightProfileInfo? = currentReading.profile) {
        currentReading = RawLightReading(
            rawValue = currentReading.rawValue,
            powerFlag = LightPowerState.OFF,
            profile = profile,
            firmwareId = firmwareId
        )
    }

    fun emitExternal(reading: RawLightReading) {
        currentReading = reading
        subscribers.toList().forEach { it(reading) }
    }

    override fun probeCapabilities(): LightCapabilitiesReport {
        val scaleOk = verifiedScale?.matches(deviceModel, firmwareId) == true
        return LightCapabilitiesReport(
            canReadRaw = canReadRaw,
            canReadPercent = canReadRaw && scaleOk,
            canDetectPower = scaleOk,
            canWriteDirect = canWriteDirect && scaleOk && writeSettingsGranted,
            canOpenSystemPanel = canOpenSystemPanel,
            writeSettingsGranted = writeSettingsGranted,
            scaleVerified = scaleOk,
            panelTargets = panelTargets,
            reason = when {
                !scaleOk -> LightStrings.SCALE_UNVERIFIED
                !writeSettingsGranted -> LightStrings.WRITE_PERMISSION_MISSING
                capabilityReason.isNotBlank() -> capabilityReason
                !canWriteDirect -> LightStrings.DIRECT_WRITE_UNAVAILABLE
                else -> ""
            }
        )
    }

    override fun readCurrent(): RawLightReading {
        readCount++
        readException?.let { throw it }
        return currentReading
    }

    override fun writeLevel(rawValue: Int, targetPercent: Int): LightWriteOutcome {
        writeLevelCount++
        writtenRawLevels += (rawValue to targetPercent)
        writeException?.let { throw it }
        if (scriptedWriteOutcomes.isNotEmpty()) {
            return scriptedWriteOutcomes.removeFirst()
        }
        if (!writeSettingsGranted) {
            return LightWriteOutcome.PermissionDenied(LightStrings.WRITE_PERMISSION_REVOKED)
        }
        if (!canWriteDirect || verifiedScale?.matches(deviceModel, firmwareId) != true) {
            return LightWriteOutcome.Unsupported(LightStrings.DIRECT_WRITE_UNAVAILABLE)
        }
        currentReading = currentReading.copy(
            rawValue = rawValue,
            powerFlag = LightPowerState.ON,
            firmwareId = firmwareId,
            readError = null
        )
        return LightWriteOutcome.Confirmed(currentReading)
    }

    override fun writePowerOff(): LightWriteOutcome {
        writePowerOffCount++
        writeException?.let { throw it }
        if (scriptedWriteOutcomes.isNotEmpty()) {
            return scriptedWriteOutcomes.removeFirst()
        }
        if (!writeSettingsGranted) {
            return LightWriteOutcome.PermissionDenied(LightStrings.WRITE_PERMISSION_REVOKED)
        }
        if (!canWriteDirect || verifiedScale?.matches(deviceModel, firmwareId) != true) {
            return LightWriteOutcome.Unsupported(LightStrings.DIRECT_WRITE_UNAVAILABLE)
        }
        currentReading = currentReading.copy(
            powerFlag = LightPowerState.OFF,
            firmwareId = firmwareId,
            readError = null
        )
        return LightWriteOutcome.Confirmed(currentReading)
    }

    override fun openSystemLightPanel(): LightPanelOutcome {
        openPanelCount++
        scriptedPanelOutcome?.let { return it }
        return if (canOpenSystemPanel && panelTargets.isNotEmpty()) {
            LightPanelOutcome.Opened(panelTargets.first())
        } else {
            LightPanelOutcome.Unavailable(LightStrings.PANEL_UNAVAILABLE)
        }
    }

    override fun subscribeExternalChanges(onChanged: (RawLightReading) -> Unit): LightSubscription {
        totalSubscriptionsCreated++
        subscribers += onChanged
        val cancelled = AtomicBoolean(false)
        return LightSubscription {
            if (cancelled.compareAndSet(false, true)) {
                subscribers -= onChanged
            }
        }
    }
}

internal class FakeAndroidLightEnvironment(
    override var deviceModel: String = "E6",
    override var firmwareId: String = "V2.0.0-2026091515"
) : AndroidLightEnvironment {

    var snapshot: SystemBrightnessSnapshot = SystemBrightnessSnapshot(
        rawBrightness = 13,
        brightnessMode = 0,
        readError = null
    )
    var writeSettingsGranted: Boolean = false
    var writeSettingsInManifest: Boolean = false
    var writeSucceeds: Boolean = true
    var resolvedTargets: List<ResolvedLightTarget> = emptyList()
    var launchOutcomes: MutableMap<String, LightLaunchOutcome> = mutableMapOf()

    var rawWrites: MutableList<Int> = mutableListOf()
    var launchedTargets: MutableList<ResolvedLightTarget> = mutableListOf()
    var activeObservers: Int = 0
        private set

    override fun readSystemBrightness(): SystemBrightnessSnapshot = snapshot

    override fun canWriteSystemSettings(): Boolean = writeSettingsGranted

    override fun isWriteSettingsDeclaredInManifest(): Boolean = writeSettingsInManifest

    override fun writeSystemBrightnessRaw(rawValue: Int): Boolean {
        rawWrites += rawValue
        if (!writeSettingsGranted || !writeSucceeds) return false
        snapshot = snapshot.copy(rawBrightness = rawValue, readError = null)
        return true
    }

    override fun resolveLightPanelTargets(
        actions: List<String>,
        trustedPackages: Set<String>
    ): List<ResolvedLightTarget> = resolvedTargets.filter { it.action in actions }

    override fun launchLightPanel(target: ResolvedLightTarget): LightLaunchOutcome {
        launchedTargets += target
        return launchOutcomes[target.componentLabel] ?: LightLaunchOutcome.LAUNCHED
    }

    override fun observeSystemBrightness(onChanged: () -> Unit): LightSubscription {
        activeObservers++
        val cancelled = AtomicBoolean(false)
        return LightSubscription {
            if (cancelled.compareAndSet(false, true)) {
                activeObservers--
            }
        }
    }
}
