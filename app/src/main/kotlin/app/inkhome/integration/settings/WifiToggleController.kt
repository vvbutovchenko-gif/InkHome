package app.inkhome.integration.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings

/**
 * Direct one-tap Wi-Fi toggle controller for Meebook E6 (Android 11).
 *
 * Uses [WifiManager.setWifiEnabled] when permitted by the platform (targetSdk <= 28
 * with CHANGE_WIFI_STATE), and returns `false` if rejected so the caller can fall back
 * cleanly to the system Wi-Fi panel (`Settings.Panel.ACTION_WIFI`).
 *
 * Strictly lifecycle-bound: registers a broadcast receiver only while the Activity is
 * resumed — zero background services and zero polling.
 */
internal class WifiToggleController(
    context: Context,
    private val gateway: WifiGateway = AndroidWifiGateway(context.applicationContext)
) {
    private val appContext = context.applicationContext
    private var receiverRegistered = false
    private var onStateChanged: ((Boolean?) -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
            val raw = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
            val state = when (raw) {
                WifiManager.WIFI_STATE_ENABLED, WifiManager.WIFI_STATE_ENABLING -> true
                WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING -> false
                else -> isEnabled()
            }
            onStateChanged?.invoke(state)
        }
    }

    fun isEnabled(): Boolean? = gateway.isWifiEnabled()

    /**
     * Attempts a direct toggle (`enabled -> !enabled`).
     * Returns `true` if the platform accepted the toggle request, `false` if blocked
     * (caller should fall back to system Wi-Fi panel).
     */
    fun toggle(): Boolean = toggleWifiGateway(gateway) { target ->
        if (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            android.util.Log.d("InkHomeWifi", "toggle accepted target=$target")
        }
        onStateChanged?.invoke(target)
    }

    fun startObserving(listener: (Boolean?) -> Unit) {
        onStateChanged = listener
        listener(isEnabled())
        if (receiverRegistered) return
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        }
    }

    fun stopObserving() {
        onStateChanged = null
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { appContext.unregisterReceiver(receiver) }
    }
}

internal interface WifiGateway {
    fun isWifiEnabled(): Boolean?
    fun setWifiEnabled(enabled: Boolean): Boolean
}

internal fun toggleWifiGateway(gateway: WifiGateway, onAccepted: (Boolean) -> Unit = {}): Boolean {
    val current = gateway.isWifiEnabled() ?: return false
    val target = !current
    val accepted = gateway.setWifiEnabled(target)
    if (accepted) onAccepted(target)
    return accepted
}

internal class AndroidWifiGateway(private val appContext: Context) : WifiGateway {
    private val wifiManager: WifiManager?
        get() = runCatching {
            appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull()

    override fun isWifiEnabled(): Boolean? {
        wifiManager?.let { wm ->
            val state = runCatching { wm.wifiState }.getOrNull()
            when (state) {
                WifiManager.WIFI_STATE_ENABLED, WifiManager.WIFI_STATE_ENABLING -> return true
                WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING -> return false
            }
        }
        return runCatching {
            when (Settings.Global.getInt(appContext.contentResolver, Settings.Global.WIFI_ON, -1)) {
                0 -> false
                1, 2 -> true
                else -> null
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    override fun setWifiEnabled(enabled: Boolean): Boolean = runCatching {
        wifiManager?.setWifiEnabled(enabled) == true
    }.getOrDefault(false)
}
