package lemon.translateserver

import lemon.translateserver.model.LocalGguf
import lemon.translateserver.model.ModelCatalog
import lemon.translateserver.model.ModelSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalModelTest {

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test fun quantIsFoundInFilenamesAndNames() {
        assertEquals("Q4_K_M", LocalGguf.quantFrom("plamo-3-translate-0.8b-Q4_K_M.gguf"))
        assertEquals("UD-IQ2_XXS", LocalGguf.quantFrom("Qwen4-35B-A3B-UD-IQ2_XXS"))
        assertEquals("Q3_K_M", LocalGguf.quantFrom("model.Q3_K_M.gguf"))
        assertEquals("Q4_0", LocalGguf.quantFrom("model-q4_0.gguf"))
        assertEquals("Q6_K", LocalGguf.quantFrom("model-q6_k.gguf"))
        assertEquals("BF16", LocalGguf.quantFrom("model-bf16.gguf"))
        assertEquals(null, LocalGguf.quantFrom("Qwen4-35B-A3B"))
        assertEquals("Qwen4-35B-A3B-UD-IQ2_XXS", LocalGguf.nameFromFileName("Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf"))
        assertEquals("my-model-Q4_K_M", LocalGguf.nameFromFileName("my-model-Q4_K_M.gguf"))
        assertEquals("plamo-3-translate-0.8b-Q4_K_M", LocalGguf.nameFromFileName("plamo-3-translate-0.8b-Q4_K_M.gguf"))
        assertEquals("my-model", LocalGguf.nameFromFileName("my-model.gguf"))
        // withQuant only knows the name it is handed; a name without a token is unchanged.
        assertEquals("my model", LocalGguf.withQuant("my model"))
    }

    @Test fun scanListsLocalFilesAndGroupsSplitShards() {
        val dir = tempDir("ts-local-gguf-")
        try {
            File(dir, "my-model-Q4_K_M.gguf").writeBytes(ByteArray(100) { 1 })
            File(dir, "Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf").writeBytes(ByteArray(300) { 2 })
            File(dir, "Qwen4-35B-A3B-UD-IQ2_XXS-00002-of-00002.gguf").writeBytes(ByteArray(200) { 3 })
            File(dir, "plamo-0.8b.gguf").writeBytes(ByteArray(50) { 4 }) // indexed built-in
            File(dir, "ignored.gguf.part").writeBytes(ByteArray(10) { 5 })
            File(dir, ".hidden.gguf").writeBytes(ByteArray(10) { 6 })
            File(dir, "notes.txt").writeText("not a model")

            val models = LocalGguf.scan(dir, setOf("plamo-0.8b.gguf"))

            assertEquals(2, models.size)
            val qwen = models.first { it.displayName.contains("Qwen4") }
            assertEquals("Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf", qwen.firstFileName)
            assertEquals(2, qwen.splitShards)
            assertEquals(2, qwen.fileNames.size)
            assertEquals(500L, qwen.sizeBytes)
            assertEquals("UD-IQ2_XXS", qwen.quant)
            assertTrue(qwen.id.startsWith("local-"))

            val mine = models.first { it.displayName.contains("my-model") }
            assertEquals("my-model-Q4_K_M", mine.displayName)
            assertEquals(100L, mine.sizeBytes)
            assertEquals(1, mine.splitShards)
            assertEquals("Q4_K_M", mine.quant)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun scanSkipsOrphansAndIsEmptyForMissingFolder() {
        val dir = tempDir("ts-local-gguf-orphan-")
        try {
            // Only the second shard exists: not loadable, so it is not listed.
            File(dir, "model-00002-of-00002.gguf").writeBytes(ByteArray(20))
            assertTrue(LocalGguf.scan(dir, emptySet()).isEmpty())
            assertTrue(LocalGguf.scan(File(dir, "missing"), emptySet()).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun catalogBuiltInsPutQuantInTheNameAndOfferMirrorThenUpstream() {
        val expected = mapOf(
            "hy-mt2-1.8b-manga-v5" to "Q4_K_M",
            "plamo-0.8b" to "Q4_K_M",
            "plamo-2b" to "Q4_K_M",
            "plamo-8b" to "Q4_K_M",
        )
        assertEquals(expected.keys, ModelCatalog.BUILT_IN.map { it.id }.toSet())
        for (spec in ModelCatalog.BUILT_IN) {
            assertTrue("${spec.name} should state its quant", spec.name.contains(expected.getValue(spec.id)))
            val urls = spec.downloadUrls()
            assertEquals("${spec.id}: mirror + upstream fallback", 2, urls.size)
            assertTrue("mirror should be first: $urls", urls[0].contains("finnuen/TranslateServer-models/resolve/"))
            assertTrue("upstream should be second: $urls", urls[1].contains("/resolve/"))
            assertFalse("URLs must be pinned, not main: $urls", urls.any { it.contains("/resolve/main/") })
            assertNotNull(spec.sha256)
            assertNotNull(spec.sizeBytes)
        }
    }

    @Test fun modelSizeWarnsAndRefusesImpossibleModels() {
        val GB = 1000L * 1000L * 1000L
        val phone12 = 12 * GB
        val phone8 = 8 * GB
        // 5.28 GB 8B fits comfortably on a 12 GB phone, warns on an 8 GB phone.
        assertFalse(ModelSize.probablyTooBig(5_280_445_728L, phone12))
        assertFalse(ModelSize.cannotPossiblyFit(5_280_445_728L, phone12))
        assertTrue(ModelSize.probablyTooBig(5_280_445_728L, phone8))
        assertFalse(ModelSize.cannotPossiblyFit(5_280_445_728L, phone8))
        // 23.4 GB split MoE cannot possibly fit on a 12 GB phone.
        assertTrue(ModelSize.probablyTooBig(23_400_000_000L, phone12))
        assertTrue(ModelSize.cannotPossiblyFit(23_400_000_000L, phone12))
        // 573 MB 0.8B is fine even on a small phone.
        assertFalse(ModelSize.probablyTooBig(573_126_848L, 4 * GB))
        // Unknown sizes never trigger a warning.
        assertFalse(ModelSize.probablyTooBig(0L, phone12))
        assertFalse(ModelSize.cannotPossiblyFit(0L, phone12))
    }
}
