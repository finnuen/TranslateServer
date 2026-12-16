package lemon.translateserver.util

import java.util.Locale

/** Human-readable decimal size: 573 MB, 1.81 GB, 5.28 GB. */
fun formatBytes(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1000.0 && unit < units.lastIndex) {
        value /= 1000.0
        unit++
    }
    return if (value >= 100.0) {
        "${value.roundToInt()} ${units[unit]}"
    } else {
        String.format(Locale.US, "%.2f %s", value, units[unit])
    }
}

private fun Double.roundToInt(): Int = kotlin.math.round(this).toInt()

fun percentOf(done: Long, total: Long?): Int? {
    if (total == null || total <= 0L) return null
    return ((done.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
}

/** Token speed with one decimal: "24.6". Zero or nonsense readings become an em dash. */
fun formatRate(tokensPerSecond: Double): String {
    if (!tokensPerSecond.isFinite() || tokensPerSecond <= 0.0) return "—"
    return String.format(Locale.US, "%.1f", tokensPerSecond)
}

/** A duration: "312 ms" below one second, "1.82 s" above it. */
fun formatDurationMs(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    if (safe < 1000L) return "$safe ms"
    return String.format(Locale.US, "%.2f s", safe / 1000.0)
}

fun formatSeconds(seconds: Double): String =
    formatDurationMs((seconds.coerceAtLeast(0.0) * 1000.0).roundToLong())

private fun Double.roundToLong(): Long = kotlin.math.round(this).toLong()
