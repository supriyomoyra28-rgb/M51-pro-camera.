package com.m51.crystalcam.camera

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

data class M51HealthSnapshot(
    val freeRamMb: Long,
    val thermalLevel: Int,
    val isThrottled: Boolean,
    val reason: String?
)

/**
 * Samsung Galaxy M51 Thermal & Memory Watchdog.
 * Monitors PowerManager thermal status and available system RAM before heavy
 * multi-frame Super-Res / HDR+ / Night Sight bursts, automatically scaling frame count
 * (e.g. 8-12 -> 4 frames) when thermal status rises or free RAM drops below 450 MB.
 */
object M51HealthGuard {

    private const val MIN_SAFE_RAM_MB = 450L

    fun inspect(context: Context): M51HealthSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val freeRamMb = if (am != null) {
            am.getMemoryInfo(memInfo)
            memInfo.availMem / (1024L * 1024L)
        } else {
            1024L
        }

        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        } else {
            0
        }

        val hot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        val lowRam = freeRamMb < MIN_SAFE_RAM_MB || memInfo.lowMemory

        val reason = when {
            hot && lowRam -> "Thermal + Low RAM (${freeRamMb}MB)"
            hot -> "Thermal Guard Active"
            lowRam -> "Low RAM Guard (${freeRamMb}MB)"
            else -> null
        }

        return M51HealthSnapshot(
            freeRamMb = freeRamMb,
            thermalLevel = thermalStatus,
            isThrottled = hot || lowRam,
            reason = reason
        )
    }

    /**
     * Scales burst frame count safely under thermal or RAM pressure so M51 never OOMs or freezes.
     */
    fun safeBurstFrameCount(context: Context, requestedFrames: Int, minFrames: Int = 3): Int {
        val snap = inspect(context)
        return if (snap.isThrottled) {
            requestedFrames.coerceAtMost(4).coerceAtLeast(minFrames)
        } else {
            requestedFrames.coerceIn(minFrames, 12)
        }
    }
}
