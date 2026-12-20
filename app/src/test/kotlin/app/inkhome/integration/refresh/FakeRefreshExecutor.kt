package app.inkhome.integration.refresh

data class RefreshCall(
    val trigger: RefreshTrigger? = null,
    val isSettingsOpen: Boolean = false
)

/**
 * Controllable test executor that records every call without touching hardware.
 */
class FakeRefreshExecutor(
    var probeReport: RefreshProbeReport = confirmedProbe(),
    private val refreshHandler: ((RefreshTrigger, Int) -> RefreshExecutionResult)? = null,
    private val settingsHandler: (() -> RefreshExecutionResult)? = null
) : RefreshExecutor {
    private val _calls = mutableListOf<RefreshCall>()
    val calls: List<RefreshCall> get() = _calls.toList()

    val manualCallCount: Int get() = _calls.count { it.trigger == RefreshTrigger.MANUAL }
    val automaticCallCount: Int get() = _calls.count { it.trigger == RefreshTrigger.AUTOMATIC }
    val totalRefreshCallCount: Int get() = _calls.count { it.trigger != null }
    val settingsCallCount: Int get() = _calls.count { it.isSettingsOpen }

    private val scriptedResults = ArrayDeque<() -> RefreshExecutionResult>()
    var defaultRefreshResult: RefreshExecutionResult = RefreshExecutionResult.Confirmed("fake-epd")
    var defaultSettingsResult: RefreshExecutionResult =
        RefreshExecutionResult.SettingsOpened("com.haoqing.settings/APP_REFRESH")

    fun enqueueResult(result: RefreshExecutionResult): FakeRefreshExecutor = apply {
        scriptedResults.addLast { result }
    }

    fun enqueueThrow(error: Throwable): FakeRefreshExecutor = apply {
        scriptedResults.addLast { throw error }
    }

    override fun probe(): RefreshProbeReport = probeReport

    override fun executeFullRefresh(trigger: RefreshTrigger): RefreshExecutionResult {
        _calls += RefreshCall(trigger = trigger)
        if (scriptedResults.isNotEmpty()) {
            return scriptedResults.removeFirst().invoke()
        }
        refreshHandler?.let { return it(trigger, totalRefreshCallCount) }
        return defaultRefreshResult
    }

    override fun openRefreshSettings(): RefreshExecutionResult {
        _calls += RefreshCall(isSettingsOpen = true)
        settingsHandler?.let { return it() }
        return defaultSettingsResult
    }

    companion object {
        fun confirmedProbe(): RefreshProbeReport = RefreshProbeReport(
            manualInApp = RefreshCapability.CONFIRMED,
            automaticInApp = RefreshCapability.CONFIRMED,
            settingsActionAvailable = true,
            settingsTargets = listOf("com.haoqing.settings/.AppRefreshActivity"),
            readerEventSourceAvailable = false,
            externalBarObservable = false,
            reason = "Тестовый исполнитель с подтверждённой очисткой"
        )

        fun unavailableProbe(): RefreshProbeReport = RefreshProbeReport(
            manualInApp = RefreshCapability.UNAVAILABLE,
            automaticInApp = RefreshCapability.UNAVAILABLE,
            settingsActionAvailable = true,
            settingsTargets = listOf("com.haoqing.settings/.AppRefreshActivity"),
            readerEventSourceAvailable = false,
            externalBarObservable = false,
            reason = RefreshStrings.HARDWARE_UNCONFIRMED
        )
    }
}
