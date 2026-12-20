package app.inkhome.integration.light

/**
 * Cancellable handle for observing external frontlight changes.
 */
fun interface LightSubscription {
    fun cancel()
}

/**
 * Low-level result returned by [LightSystemGateway] for write operations.
 */
sealed interface LightWriteOutcome {
    data class Confirmed(val reading: RawLightReading) : LightWriteOutcome
    data class Pending(val requestId: Long) : LightWriteOutcome
    data class DispatchedUnconfirmed(val reason: String) : LightWriteOutcome
    data class PermissionDenied(val reason: String) : LightWriteOutcome
    data class Unsupported(val reason: String) : LightWriteOutcome
    data class Timeout(val reason: String) : LightWriteOutcome
    data class Failure(val reason: String) : LightWriteOutcome
}

/**
 * Low-level result returned by [LightSystemGateway] when opening a verified system light panel.
 */
sealed interface LightPanelOutcome {
    data class Opened(val target: String) : LightPanelOutcome
    data class Unavailable(val reason: String) : LightPanelOutcome
    data class PermissionDenied(val reason: String) : LightPanelOutcome
    data class Failure(val reason: String) : LightPanelOutcome
}

/**
 * Pure Kotlin gateway isolating [LightController] from Android framework APIs and firmware details.
 */
interface LightSystemGateway {
    val deviceModel: String
    val firmwareId: String

    /**
     * Active verified scale for this exact [deviceModel] and [firmwareId], or `null` if
     * the hardware scale has not been verified yet.
     */
    val verifiedScale: LightScale?

    fun probeCapabilities(): LightCapabilitiesReport
    fun readCurrent(): RawLightReading
    fun writeLevel(rawValue: Int, targetPercent: Int): LightWriteOutcome
    fun writePowerOff(): LightWriteOutcome
    fun openSystemLightPanel(): LightPanelOutcome
    fun subscribeExternalChanges(onChanged: (RawLightReading) -> Unit): LightSubscription?
}
