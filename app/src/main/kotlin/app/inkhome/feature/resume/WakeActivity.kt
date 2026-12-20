package app.inkhome.feature.resume

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Bundle
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import app.inkhome.contracts.ReaderSnapshot
import app.inkhome.contracts.ReadingState
import app.inkhome.integration.alreader.AlReaderProbe

/** Only manages our own foreground screens. Never brings InkHome over another app. */
abstract class WakeActivity : Activity() {
    protected open val panelHandlesScreenEvents = false
    protected abstract fun showShelfAfterWake()

    private val gate = WakeGate(SystemClock::elapsedRealtime)
    private val main = Handler(Looper.getMainLooper())
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var observing = false
    @Volatile private var openedActivity = false
    private val expire = Runnable { stopObserving() }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !observing) return
            if (displayOff()) markOff("display") else returnIfReady()
        }
    }

    private fun displayOff() = displays.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_OFF

    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val localReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handleDisplayEvent(intent.action)
        }
    }

    private fun trace(message: String) {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            Log.d("InkHomeResume", "host=${javaClass.simpleName} $message")
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(app.inkhome.i18n.AppLanguageStore.apply(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gate.restore(savedInstanceState?.getBoolean(PENDING) == true)
    }

    /** Boot count can diagnose a restart. It cannot authenticate an automatic HOME invocation. */
    protected fun noteDesktopEntry(isHome: Boolean, recreated: Boolean) {
        val cause = if (isHome) ResumeCause.HOME else ResumeCause.PREVIEW
        val change = runCatching {
            val prefs = getSharedPreferences("inkhome_resume", MODE_PRIVATE)
            val previous = if (prefs.contains(BOOT)) prefs.getInt(BOOT, -1) else null
            val count = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (count >= 0 && count != previous) prefs.edit().putInt(BOOT, count).apply()
            bootChange(previous, count)
        }.getOrDefault(BootChange.UNKNOWN)
        val snapshot = AlReaderProbe().unavailable()
        val plan = resumePlan(cause, snapshot)
        trace("entry=$cause recreated=$recreated boot=$change reader=${snapshot.state} plan=${plan.javaClass.simpleName}")
    }

    internal fun captureLaunch(): () -> Boolean {
        val valid = gate.captureLaunch()
        return { valid() && power.isInteractive }
    }

    protected fun hasPendingWake(): Boolean = gate.pending

    protected fun explicitHome() {
        gate.explicitHome()
        trace("entry=HOME explicit=true plan=Shelf")
    }

    protected fun explicitPreview() {
        gate.explicitPreview()
        trace("entry=PREVIEW explicit=true plan=Shelf")
    }

    private fun observe() {
        main.removeCallbacks(expire)
        if (observing) return
        observing = true
        displays.registerDisplayListener(displayListener, main)
        if (panelHandlesScreenEvents) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(localReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(localReceiver, filter)
        }
    }

    private fun stopObserving() {
        main.removeCallbacks(expire)
        if (!observing) return
        observing = false
        displays.unregisterDisplayListener(displayListener)
        if (!panelHandlesScreenEvents) unregisterReceiver(localReceiver)
    }

    private fun markOff(source: String) {
        if (!openedActivity && !isFinishing && !isChangingConfigurations) gate.screenOff()
        trace("off=$source pending=${gate.pending}")
    }

    protected fun handleDisplayEvent(action: String?) {
        if (!observing) return
        when (action) {
            Intent.ACTION_SCREEN_OFF -> if (!power.isInteractive || displayOff()) markOff("broadcast")
            Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> returnIfReady()
        }
    }

    // Reader dispatch may run on an IO thread. Only the UI thread mutates the gate.
    @Deprecated("Framework dispatch for reader, library and picker")
    @Suppress("DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        super.startActivityForResult(intent, requestCode, options)
        openedActivity = true
    }

    override fun onUserLeaveHint() {
        trace("leave=true launched=$openedActivity")
        gate.userLeaveHint()
        super.onUserLeaveHint()
    }

    override fun onPause() {
        if (openedActivity || isFinishing || isChangingConfigurations) gate.leave()
        val interactive = power.isInteractive
        gate.pause(interactive && !displayOff())
        trace("pause interactive=$interactive launched=$openedActivity grace=${gate.awaitingOff} pending=${gate.pending}")
        // Keep only display events across a possible system dream. No polling or wake lock.
        if (gate.awaitingOff) main.postDelayed(expire, WakeGate.TRANSITION_MS) else stopObserving()
        super.onPause()
    }

    override fun onStop() {
        val interactive = power.isInteractive
        val off = displayOff()
        val age = gate.pauseAgeMs
        if (observing) {
            if (!interactive || off) markOff("stop") else gate.stoppedWhileInteractive()
            if (!gate.awaitingOff) stopObserving()
            else {
                main.removeCallbacks(expire)
                main.postDelayed(expire, gate.remainingGraceMs())
            }
        }
        trace("stop observing=$observing pending=${gate.pending} interactive=$interactive displayOff=$off ageMs=$age")
        super.onStop()
    }

    override fun onDestroy() {
        stopObserving()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        openedActivity = false
        gate.resume()
        observe()
        trace("resume interactive=${power.isInteractive} pending=${gate.pending}")
        returnIfReady()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) returnIfReady()
    }

    private fun returnIfReady() {
        if (!gate.pending || isFinishing || isDestroyed) return
        val unlocked = getSystemService(UserManager::class.java).isUserUnlocked &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!gate.consume(power.isInteractive && !displayOff(), unlocked)) return
        // The only verified boundary we have here is our own foreground window.
        val outside = ReaderSnapshot(ReadingState.OUTSIDE, null, "InkHome", System.currentTimeMillis())
        if (resumePlan(ResumeCause.WAKE, outside) is ResumePlan.Shelf) {
            trace("entry=WAKE reader=OUTSIDE plan=Shelf")
            showShelfAfterWake()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(PENDING, gate.pending)
        super.onSaveInstanceState(outState)
    }

    private companion object {
        const val PENDING = "app.inkhome.wakePending"
        const val BOOT = "observedBootCount"
    }
}
