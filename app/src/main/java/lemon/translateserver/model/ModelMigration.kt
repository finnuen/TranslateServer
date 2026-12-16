package lemon.translateserver.model

import java.io.File

data class MigrationResult(val movedFiles: Int, val failedFiles: List<String>)

/**
 * Moves every file from one model folder to another (completed `.gguf` files
 * and `.gguf.part` partial downloads). Both folders sit on the same emulated
 * volume in practice, so the rename is instant; a copy-then-delete fallback
 * covers the case where a rename is refused.
 *
 * If the destination already has a file with the same name, the larger file
 * wins (a complete file or a partial with more bytes); the smaller source is
 * removed. A file is first staged under `.migrating` so a failed copy can
 * never replace a good destination with a truncated one.
 *
 * Pure Java IO so the JVM tests can exercise it without Android.
 */
object ModelMigration {

    fun migrate(from: File, to: File): MigrationResult {
        if (!from.isDirectory || !to.isDirectory || from.absolutePath == to.absolutePath) {
            return MigrationResult(0, emptyList())
        }
        var moved = 0
        val failed = ArrayList<String>()
        val files = from.listFiles()?.sortedBy { it.name }.orEmpty()
        for (src in files) {
            if (!src.isFile) continue
            val dst = File(to, src.name)
            if (moveOne(src, dst)) moved++ else failed.add(src.name)
        }
        return MigrationResult(moved, failed)
    }

    private fun moveOne(src: File, dst: File): Boolean {
        // Keep the destination when it already holds at least as much data.
        if (dst.isFile && dst.length() >= src.length()) {
            return src.delete() || !src.exists()
        }
        val tmp = File(dst.parentFile, dst.name + ".migrating")
        if (tmp.exists() && !tmp.delete()) return false
        val staged = src.renameTo(tmp) || runCatching {
            src.copyTo(tmp, overwrite = true)
            src.delete()
        }.getOrDefault(false)
        if (!staged) {
            runCatching { if (tmp.exists()) tmp.delete() }
            return false
        }
        if (dst.exists() && !dst.delete()) {
            // The old destination could not be replaced; put the original back.
            runCatching {
                if (tmp.renameTo(dst)) return true
            }
            return false
        }
        if (tmp.renameTo(dst)) return true
        return runCatching {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }.getOrDefault(false)
    }
}
