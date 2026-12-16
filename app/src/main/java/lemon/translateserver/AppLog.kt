package lemon.translateserver

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One log file for the whole app: filesDir/logs/server.log. It is rotated to
 * server.log.old at 1 MB so a long-running server cannot fill the phone.
 * Everything written here is also on logcat under the same tag.
 */
class AppLog(directory: File) {
    private val lock = Any()
    private val dir = directory.also { it.mkdirs() }
    private val file = File(dir, "server.log")
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun i(tag: String, message: String) = write(Log.INFO, tag, message)
    fun w(tag: String, message: String) = write(Log.WARN, tag, message)
    fun e(tag: String, message: String) = write(Log.ERROR, tag, message)

    private fun write(level: Int, tag: String, message: String) {
        Log.println(level, tag, message)
        val line = "${stamp.format(Date())} ${levelLetter(level)}/$tag: $message\n"
        synchronized(lock) {
            runCatching {
                if (file.length() > MAX_BYTES) {
                    val old = File(dir, "server.log.old")
                    if (old.exists()) old.delete()
                    file.renameTo(old)
                }
                file.appendText(line)
            }
        }
    }

    private fun levelLetter(level: Int): String = when (level) {
        Log.ERROR -> "E"
        Log.WARN -> "W"
        Log.DEBUG -> "D"
        else -> "I"
    }

    companion object {
        private const val MAX_BYTES = 1_000_000L
    }
}
