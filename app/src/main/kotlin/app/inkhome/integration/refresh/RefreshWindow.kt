package app.inkhome.integration.refresh

import android.app.Activity
import android.os.PowerManager
import android.view.View
import android.view.ViewTreeObserver

/** Main thread only. Owned by one Activity, never stored in the shared session. */
internal class RefreshWindow(private val activity: Activity, private val surface: String) {
    private val session = RefreshSession.get(activity)
    private val view get() = activity.window.decorView
    private var resumed = false
    private var screenPending = false
    private var generation = 0L
    private var pageOrigin: Int? = null
    private var listener: ViewTreeObserver.OnPreDrawListener? = null

    fun expectScreen() {
        screenPending = true
    }

    fun resume() {
        resumed = true
        session.resume()
        if (activity.hasWindowFocus()) focus(true)
    }

    fun pause() {
        resumed = false
        session.coordinator.onVisibilityChanged(false)
        cancel()
    }

    private fun cancel() {
        generation++
        screenPending = false
        pageOrigin = null
        listener?.let { view.viewTreeObserver.removeOnPreDrawListener(it) }
        listener = null
    }

    fun focus(focused: Boolean) {
        if (!focused) {
            cancel()
            return
        }
        if (!resumed || !screenPending) return
        screenPending = false
        afterFrame {
            emit(TransitionKind.SCREEN_CHANGE)
            if (surface == "library") activity.setResult(Activity.RESULT_OK)
        }
    }

    /** Records an interactive InkHome UI transition (shade, wallpaper dialog, shelf paging). */
    fun recordInteractiveStep() {
        if (!resumed || !activity.hasWindowFocus()) return
        afterFrame {
            emit(TransitionKind.SCREEN_CHANGE)
        }
    }

    /** Called only by successful page navigation, never by layout, filtering or render itself. */
    fun pageChanged(from: Int, to: Int, currentPage: () -> Int) {
        if (!resumed || !activity.hasWindowFocus()) return
        val origin = pageOrigin ?: from
        cancel()
        if (origin == to) return
        pageOrigin = origin
        afterFrame {
            pageOrigin = null
            if (currentPage() == to) emit(TransitionKind.LIBRARY_PAGE_CHANGE)
        }
    }

    private fun afterFrame(commit: () -> Unit) {
        val ticket = ++generation
        val target = view
        val callback = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                target.viewTreeObserver.removeOnPreDrawListener(this)
                listener = null
                target.postDelayed({
                    if (ticket != generation) return@postDelayed
                    pageOrigin = null
                    if (resumed && !activity.isFinishing && !activity.isDestroyed &&
                        target.isShown && target.windowVisibility == View.VISIBLE && target.hasWindowFocus() &&
                        activity.getSystemService(PowerManager::class.java).isInteractive
                    ) commit()
                }, 50L)
                return true
            }
        }
        listener = callback
        target.viewTreeObserver.addOnPreDrawListener(callback)
        // Schedule the one-shot frame callback, never used as an E-Ink command.
        target.requestLayout()
    }

    private fun emit(kind: TransitionKind) {
        val event = TransitionEvent(session.ids.nextId(), kind, surface)
        val result = session.coordinator.onTransition(event)
        val exec = result.executionResult?.let { " exec=$it" } ?: ""
        session.trace("id=${event.id} type=$kind target=$surface pending=${result.pendingAfter} outcome=${result.outcome}$exec")
    }
}
