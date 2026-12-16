package lemon.translateserver.model

import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** A GGUF file (or a split GGUF set) the user placed in the model folder. */
data class LocalModel(
    val id: String,
    val displayName: String,
    val firstFileName: String,
    val fileNames: List<String>,
    val sizeBytes: Long,
    val quant: String?,
    val splitShards: Int,
)

/**
 * Pure Java file scanning for user-supplied `.gguf` files in the model folder.
 * Built-in and link-downloaded files are indexed by [ModelRepository] and are
 * skipped here; anything else is listed as a local chat model, including split
 * GGUFs (only the first shard becomes a model; the rest load beside it).
 */
object LocalGguf {
    private val SPLIT = Regex("""^(.*)-(\d{5})-of-(\d{5})$""", RegexOption.IGNORE_CASE)
    private val QUANT = Regex(
        """(?i)(?<![A-Za-z0-9])(UD-)?(IQ\d(?:_[A-Z0-9]+)+|Q\d(?:_[A-Z0-9]+)+|Q\d+_\d+|Q\d+_K|BF16|F16|F32)(?![A-Za-z0-9])""",
    )

    /** The quantization token in a filename, e.g. Q4_K_M or UD-IQ2_XXS. */
    fun quantFrom(text: String): String? =
        QUANT.find(text)?.value?.uppercase(Locale.ROOT)

    /** Display name from a GGUF filename: strips the suffix and split marker, adds the quant when absent. */
    fun nameFromFileName(fileName: String): String {
        val stem = fileName.removeSuffixIgnoreCase(".gguf")
        val base = SPLIT.matchEntire(stem)?.groupValues?.get(1) ?: stem
        return withQuant(base)
    }

    /** Appends the filename's quant to a name only when the name does not already state it. */
    fun withQuant(base: String): String {
        val quant = quantFrom(base) ?: return base
        return if (base.contains(quant, ignoreCase = true)) base else "$base · $quant"
    }

    fun scan(dir: File, excludeFileNames: Set<String>): List<LocalModel> {
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            ?: return emptyList()

        val byName = files.associateBy { it.name }
        val out = ArrayList<LocalModel>()
        val handled = HashSet<String>()

        for (file in files) {
            if (file.name in excludeFileNames) continue
            val stem = file.name.removeSuffixIgnoreCase(".gguf")
            val split = SPLIT.matchEntire(stem)
            if (split != null) {
                val base = split.groupValues[1]
                val part = split.groupValues[2].toIntOrNull() ?: continue
                val total = split.groupValues[3].toIntOrNull() ?: continue
                if (part != 1) continue // only the first shard is a model entry
                val names = (1..total).map { index ->
                    "%s-%05d-of-%05d.gguf".format(Locale.ROOT, base, index, total)
                }.filter { byName.containsKey(it) }
                if (names.isEmpty()) continue
                if (names.any { it in excludeFileNames }) continue
                if (!handled.add(base)) continue
                val size = names.sumOf { byName.getValue(it).length() }
                out.add(
                    LocalModel(
                        id = localId(base),
                        displayName = withQuant(base),
                        firstFileName = file.name,
                        fileNames = names,
                        sizeBytes = size,
                        quant = quantFrom(base),
                        splitShards = total,
                    ),
                )
            } else {
                if (stem in handled) continue
                handled.add(stem)
                out.add(
                    LocalModel(
                        id = localId(stem),
                        displayName = withQuant(stem),
                        firstFileName = file.name,
                        fileNames = listOf(file.name),
                        sizeBytes = file.length(),
                        quant = quantFrom(stem),
                        splitShards = 1,
                    ),
                )
            }
        }
        return out.sortedBy { it.displayName.lowercase(Locale.ROOT) }
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this

    private fun localId(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return "local-" + digest.joinToString("") { "%02x".format(it) }.take(12)
    }
}
