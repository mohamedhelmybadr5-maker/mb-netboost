package com.mohamedbadr.mbnetboost

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import java.util.Locale

data class DeviceSnapshot(
    val storageUsed: Long,
    val storageTotal: Long,
    val ramUsed: Long,
    val ramTotal: Long,
    val batteryPct: Int,
    val batteryTempC: Float,
    val charging: Boolean
)

/** Reads the real numbers the system reports. Nothing here is estimated. */
object DeviceInfo {

    fun read(context: Context): DeviceSnapshot {
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        val total = stat.blockCountLong * stat.blockSizeLong
        val available = stat.availableBlocksLong * stat.blockSizeLong

        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)

        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        return DeviceSnapshot(
            storageUsed = total - available,
            storageTotal = total,
            ramUsed = memory.totalMem - memory.availMem,
            ramTotal = memory.totalMem,
            batteryPct = percent,
            batteryTempC = temp,
            charging = charging
        )
    }

    fun gb(bytes: Long): String = String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)

    fun percent(part: Long, whole: Long): Int =
        if (whole <= 0L) 0 else ((part * 100) / whole).toInt().coerceIn(0, 100)
}
