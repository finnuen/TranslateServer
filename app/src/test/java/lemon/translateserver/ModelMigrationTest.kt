package lemon.translateserver

import lemon.translateserver.model.ModelMigration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ModelMigrationTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    @Test fun movesCompleteAndPartialModelsAndCleansSource() {
        val root = tempDir("ts-migration-")
        try {
            val app = File(root, "app").apply { mkdirs() }
            val shared = File(root, "Translate Server/Models").apply { mkdirs() }
            File(app, "hy-mt2-1.8b-manga-v5.gguf").writeBytes(ByteArray(1000) { 7 })
            File(app, "plamo-0.8b.gguf.part").writeBytes(ByteArray(321) { 3 })
            File(shared, "untouched.gguf").writeBytes(byteArrayOf(1, 2, 3))

            val result = ModelMigration.migrate(app, shared)

            assertEquals(2, result.movedFiles)
            assertTrue(result.failedFiles.isEmpty())
            assertFalse(File(app, "hy-mt2-1.8b-manga-v5.gguf").exists())
            assertFalse(File(app, "plamo-0.8b.gguf.part").exists())
            assertEquals(1000L, File(shared, "hy-mt2-1.8b-manga-v5.gguf").length())
            assertEquals(321L, File(shared, "plamo-0.8b.gguf.part").length())
            assertEquals(3L, File(shared, "untouched.gguf").length())
            assertFalse(File(shared, "hy-mt2-1.8b-manga-v5.gguf.migrating").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun largerFileWinsWhenDestinationAlreadyExists() {
        val root = tempDir("ts-migration-conflict-")
        try {
            val app = File(root, "app").apply { mkdirs() }
            val shared = File(root, "shared").apply { mkdirs() }
            // Destination is already complete/larger: the smaller source is dropped.
            File(shared, "plamo-0.8b.gguf").writeBytes(ByteArray(500) { 9 })
            File(app, "plamo-0.8b.gguf").writeBytes(ByteArray(100) { 1 })
            // Source partial has more bytes than the destination partial: source replaces it.
            File(shared, "hy-mt2-1.8b-manga-v5.gguf.part").writeBytes(ByteArray(100) { 4 })
            File(app, "hy-mt2-1.8b-manga-v5.gguf.part").writeBytes(ByteArray(400) { 5 })

            val result = ModelMigration.migrate(app, shared)

            assertEquals(2, result.movedFiles)
            assertEquals(500L, File(shared, "plamo-0.8b.gguf").length())
            assertEquals(9.toByte(), File(shared, "plamo-0.8b.gguf").readBytes()[0])
            assertEquals(400L, File(shared, "hy-mt2-1.8b-manga-v5.gguf.part").length())
            assertEquals(5.toByte(), File(shared, "hy-mt2-1.8b-manga-v5.gguf.part").readBytes()[0])
            assertFalse(File(app, "plamo-0.8b.gguf").exists())
            assertFalse(File(app, "hy-mt2-1.8b-manga-v5.gguf.part").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun missingOrSameDirectoriesAreANoOp() {
        val root = tempDir("ts-migration-noop-")
        try {
            val app = File(root, "app").apply { mkdirs() }
            File(app, "x.gguf").writeBytes(byteArrayOf(1))
            val result = ModelMigration.migrate(app, app)
            assertEquals(0, result.movedFiles)
            assertTrue(File(app, "x.gguf").exists())

            val absent = File(root, "does-not-exist")
            val noTarget = ModelMigration.migrate(app, absent)
            assertEquals(0, noTarget.movedFiles)
            assertTrue(File(app, "x.gguf").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
