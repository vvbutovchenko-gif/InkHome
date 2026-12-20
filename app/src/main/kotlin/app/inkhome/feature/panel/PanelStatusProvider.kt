package app.inkhome.feature.panel

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.provider.Settings
import java.time.ZoneId

fun interface PanelStatusProvider {
    fun read(): PanelStatus
}

class FakePanelStatusProvider(
    var epochMillis: Long = 1_797_093_720_000L, // 2026-12-12 19:42:00 UTC (Saturday)
    var zoneId: ZoneId = ZoneId.of("UTC"),
    var batteryPercent: Int? = 87,
    var isCharging: Boolean = false,
    var wifiStatus: WifiStatus = WifiStatus.ON
) : PanelStatusProvider {
    var readCount: Int = 0
        private set

    override fun read(): PanelStatus {
        readCount += 1
        return PanelStatus(
            timeText = PanelTimeFormatter.formatTime(epochMillis, zoneId),
            dateText = PanelTimeFormatter.formatDate(epochMillis, zoneId),
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            wifiStatus = wifiStatus,
            observedAtMillis = epochMillis
        )
    }
}

/**
 * Reads clock, battery, and Wi-Fi state on demand without extra manifest permissions
 * or background polling.
 */
class AndroidPanelStatusProvider(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneIdProvider: () -> ZoneId = ZoneId::systemDefault
) : PanelStatusProvider {
    private val appContext = context.applicationContext

    override fun read(): PanelStatus {
        // Debug evidence for screen-off tests. Never log battery, network or book data.
        if (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            android.util.Log.d("InkHomePanel", "status read")
        }
        val now = clock()
        val zone = zoneIdProvider()
        val battery = readBattery()
        return PanelStatus(
            timeText = PanelTimeFormatter.formatTime(now, zone),
            dateText = PanelTimeFormatter.formatDate(now, zone),
            batteryPercent = battery.first,
            isCharging = battery.second,
            wifiStatus = readWifiStatus(),
            observedAtMillis = now
        )
    }

    private fun readBattery(): Pair<Int?, Boolean> {
        val intent = try {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: RuntimeException) {
            null
        } ?: return null to false

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            null
        }
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return percent to charging
    }

    private fun readWifiStatus(): WifiStatus {
        return try {
            when (Settings.Global.getInt(appContext.contentResolver, Settings.Global.WIFI_ON, -1)) {
                0 -> WifiStatus.OFF
                1, 2 -> WifiStatus.ON
                else -> WifiStatus.UNKNOWN
            }
        } catch (_: SecurityException) {
            WifiStatus.UNKNOWN
        } catch (_: RuntimeException) {
            WifiStatus.UNKNOWN
        }
    }
}
