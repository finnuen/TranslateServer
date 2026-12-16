package lemon.translateserver.util

import android.app.ActivityManager
import android.content.Context

/** Physical RAM the phone reports, in bytes. */
fun deviceTotalRamBytes(context: Context): Long {
    val manager = context.getSystemService(ActivityManager::class.java)
    val info = ActivityManager.MemoryInfo()
    manager?.getMemoryInfo(info)
    return info.totalMem
}
