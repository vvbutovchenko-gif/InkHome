package app.inkhome.feature.resume

/** One gate per InkHome activity. Background windows cannot claim someone else's sleep. */
internal class WakeGate(private val now: () -> Long) {
    companion object {
        // MEE OS can put its dream window in front before the display actually turns off.
        const val TRANSITION_MS = 15_000L
        // Real E6 HOME/task-switch stops observed at 2.2–2.6 s; dream-to-OFF stops at 5.6–5.9 s.
        const val HOME_STOP_MS = 4_500L
        // Tight post-stop ceiling if onStop() briefly races ahead of Display.STATE_OFF.
        const val POST_STOP_RACE_MS = 1_000L
    }

    private var hinted = false
    private var pausedAt: Long? = null
    private var graceDeadline: Long? = null
    val pauseAgeMs: Long? get() = pausedAt?.let { now() - it }
    val awaitingOff: Boolean
        get() {
            val start = pausedAt ?: return false
            val end = graceDeadline ?: return false
            return !leaving && !pending && now() in start..end
        }

    fun remainingGraceMs(): Long = graceDeadline?.let { (it - now()).coerceAtLeast(0L) } ?: 0L

    var pending = false
        private set
    @Volatile private var generation = 0L
    private var foreground = false
    private var leaving = false

    fun restore(wasPending: Boolean) { pending = wasPending }

    fun resume() {
        pausedAt = null
        graceDeadline = null
        hinted = false
        foreground = true
        leaving = false
    }

    /** Capture on the UI thread, check again after a slow file descriptor lookup. */
    fun captureLaunch(): () -> Boolean {
        val token = generation
        return { generation == token }
    }

    fun explicitHome() {
        generation++
        pending = false
        pausedAt = null
        graceDeadline = null
    }

    /** Explicit launcher Preview entry must never consume a stale background wake. */
    fun explicitPreview() {
        generation++
        pending = false
        pausedAt = null
        graceDeadline = null
    }

    // MEE OS also calls onUserLeaveHint for its sleep overlay. Invalidate slow
    // book launches immediately, but wait for an independent display-off signal.
    fun userLeaveHint() {
        generation++
        hinted = true
    }

    // A fully hidden window with the display still on usually means HOME or a task switch.
    // On E6, HOME transitions stopped at 2.2–2.6 s while dream transitions reached stop at 5.6–5.9 s.
    fun stoppedWhileInteractive() {
        if (!hinted || pending) return
        val age = pauseAgeMs ?: return
        if (age in 0 until HOME_STOP_MS) {
            leave()
        } else if (awaitingOff) {
            graceDeadline = minOf(graceDeadline ?: Long.MAX_VALUE, now() + POST_STOP_RACE_MS)
        }
    }

    fun leave() {
        explicitHome()
        leaving = true
    }

    fun screenOff() {
        if (!leaving && !pending && (foreground || awaitingOff)) {
            generation++
            pending = true
            graceDeadline = null
        }
    }

    fun pause(interactive: Boolean) {
        // Some devices pause the Activity before broadcasting SCREEN_OFF.
        if (!interactive) screenOff()
        generation++
        pausedAt = if (foreground && !leaving && !pending) now() else null
        graceDeadline = pausedAt?.let { it + TRANSITION_MS }
        foreground = false
    }

    fun consume(interactive: Boolean, unlocked: Boolean): Boolean {
        if (!pending || !foreground || leaving || !interactive || !unlocked) return false
        pending = false
        return true
    }
}
