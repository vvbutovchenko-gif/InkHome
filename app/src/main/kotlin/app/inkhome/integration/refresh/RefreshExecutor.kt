package app.inkhome.integration.refresh

/**
 * Device-level boundary for E-Ink full refresh execution and availability probing.
 */
interface RefreshExecutor {
    fun probe(): RefreshProbeReport
    fun executeFullRefresh(trigger: RefreshTrigger): RefreshExecutionResult
    fun openRefreshSettings(): RefreshExecutionResult
}
