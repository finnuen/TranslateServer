package lemon.translateserver.model

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lemon.translateserver.llm.ModelKind
import lemon.translateserver.storage.StorageAccess
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/** A model the user can download: a built-in entry, a custom .gguf link or a local .gguf file. */
data class ModelSpec(
    val id: String,
    val name: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long?,
    val sha256: String?,
    val kind: ModelKind,
    val description: String,
    val badge: String,
    val custom: Boolean = false,
    val heavy: Boolean = false,
    val local: Boolean = false,
    /** Extra download sources tried when the primary URL fails or fails verification. */
    val fallbackUrls: List<String> = emptyList(),
) {
    fun downloadUrls(): List<String> = if (url.isBlank()) emptyList() else listOf(url) + fallbackUrls
}

data class DownloadedModel(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String?,
    val completedAt: Long,
)

data class CustomModel(
    val id: String,
    val name: String,
    val fileName: String,
    val url: String,
)

object ModelCatalog {
    private const val HF = "https://huggingface.co"
    // Pinned revisions: a later file replacement upstream cannot silently
    // break the catalog's size/SHA-256 verification. The mirror is primary;
    // the original repository is the fallback.
    private const val MIRROR_REVISION = "5d60fee00257512b35cda31c379d1a2fa9bc6f09"
    private const val MIRROR = "$HF/finnuen/TranslateServer-models/resolve/$MIRROR_REVISION"

    val BUILT_IN: List<ModelSpec> = listOf(
        ModelSpec(
            id = "hy-mt2-1.8b-manga-v5",
            name = "Hy-MT2 1.8B Manga v5 · Q4_K_M",
            fileName = "manga-v5-Q4_K_M.gguf",
            url = "$MIRROR/manga-v5-Q4_K_M.gguf",
            fallbackUrls = listOf(
                "$HF/fumetodev/Hy-MT2-1.8B-JP-Manga-Finetune-v5-GGUF/resolve/1cddec54d7770159ccbfa83498cf5e876fe3d4db/manga-v5-Q4_K_M.gguf",
            ),
            sizeBytes = 1_133_080_512L,
            sha256 = "e4ed3cf8535c4e99e4b9f3d930ecc6f93bc3b3e0b4b5edca872c4cff5a112abe",
            kind = ModelKind.HY_MT2_MANGA,
            description = "Manga dialogue fine-tune built for short Japanese to English lines.",
            badge = "Japanese → English only",
        ),
        ModelSpec(
            id = "plamo-0.8b",
            name = "PLaMo 3 Translate 0.8B · Q4_K_M",
            fileName = "plamo-3-translate-0.8b-Q4_K_M.gguf",
            url = "$MIRROR/plamo-3-translate-0.8b-Q4_K_M.gguf",
            fallbackUrls = listOf(
                "$HF/pfnet/plamo-3-translate-0.8b-GGUF/resolve/437115d67f543bcf630eac1cdc0735f8cdee4b2e/plamo-3-translate-0.8b-Q4_K_M.gguf",
            ),
            sizeBytes = 573_126_848L,
            sha256 = "70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6",
            kind = ModelKind.PLAMO,
            description = "Smallest PLaMo. The best starting point for most phones.",
            badge = "53 languages",
        ),
        ModelSpec(
            id = "plamo-2b",
            name = "PLaMo 3 Translate 2B · Q4_K_M",
            fileName = "plamo-3-translate-2b-Q4_K_M.gguf",
            url = "$MIRROR/plamo-3-translate-2b-Q4_K_M.gguf",
            fallbackUrls = listOf(
                "$HF/pfnet/plamo-3-translate-2b-GGUF/resolve/784723518cc5a92bdca184a79b4b9934c9543b2d/plamo-3-translate-2b-Q4_K_M.gguf",
            ),
            sizeBytes = 1_807_203_040L,
            sha256 = "1ffd9073afcc70e35ccc942428aa2b73d7aa2b9ea779bf504b775369e0276c13",
            kind = ModelKind.PLAMO,
            description = "Better translation quality than 0.8B; slower and needs more memory.",
            badge = "53 languages",
        ),
        ModelSpec(
            id = "plamo-8b",
            name = "PLaMo 3 Translate 8B · Q4_K_M",
            fileName = "plamo-3-translate-8b-Q4_K_M.gguf",
            url = "$MIRROR/plamo-3-translate-8b-Q4_K_M.gguf",
            fallbackUrls = listOf(
                "$HF/pfnet/plamo-3-translate-8b-GGUF/resolve/ac627e5679d01c716bddea731fa310a1b57f1d43/plamo-3-translate-8b-Q4_K_M.gguf",
            ),
            sizeBytes = 5_280_445_728L,
            sha256 = "94e5d3f91b421f7c8900ddaac27b11a19f7441426c954bbb25a2fd60a1640187",
            kind = ModelKind.PLAMO,
            description = "Best quality. Needs roughly 12 GB of RAM and 6 GB free storage.",
            badge = "53 languages",
            heavy = true,
        ),
    )
}

/**
 * Owns the model list: the four built-in entries, custom links, which files
 * have finished downloading, and which downloaded model is selected.
 *
 * Model files live in `Phone storage/Translate Server/Models` once the user
 * grants file access (All files access on Android 11+, the legacy write
 * permission on Android 8-10). Until then they stay in the app's external
 * files folder; granting access moves every existing file across. The index
 * and custom links live in SharedPreferences either way.
 */
class ModelRepository(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("translate_server", Context.MODE_PRIVATE)

    /** App-specific folder: fallback before file access is granted. */
    private val appModelsDir: File =
        File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "models").also { it.mkdirs() }

    /** Public folder on phone storage. */
    val sharedModelsDir: File = File(Environment.getExternalStorageDirectory(), "Translate Server/Models")

    @Volatile
    var modelsDir: File = appModelsDir
        private set

    private val _sharedStorage = MutableStateFlow(false)
    val sharedStorage: StateFlow<Boolean> = _sharedStorage

    private val _downloads: MutableStateFlow<Map<String, DownloadedModel>>
    val downloads: StateFlow<Map<String, DownloadedModel>> get() = _downloads

    private val _custom = MutableStateFlow(loadCustom())
    val custom: StateFlow<List<CustomModel>> = _custom

    private val _localModels = MutableStateFlow<List<LocalModel>>(emptyList())
    val localModels: StateFlow<List<LocalModel>> = _localModels

    private val _activeId: MutableStateFlow<String?>
    val activeId: StateFlow<String?> get() = _activeId

    init {
        // Access granted before this launch: move anything still in app
        // storage, then read the index against the shared folder.
        if (StorageAccess.hasAccess(appContext) && ensureSharedDir()) {
            ModelMigration.migrate(appModelsDir, sharedModelsDir)
            modelsDir = sharedModelsDir
            _sharedStorage.value = true
        }
        _downloads = MutableStateFlow(loadDownloads())
        if (_sharedStorage.value) adoptBuiltInFiles()
        scanLocalModelsLocked()
        _activeId = MutableStateFlow(
            prefs.getString(KEY_ACTIVE, null)?.takeIf { isReadyId(it) },
        )
        ensureActiveSelection()
    }

    data class StorageActivation(
        val activated: Boolean,
        val movedFiles: Int = 0,
        val failedFiles: List<String> = emptyList(),
        val error: String? = null,
    )

    private fun ensureSharedDir(): Boolean {
        if (!sharedModelsDir.isDirectory) sharedModelsDir.mkdirs()
        return sharedModelsDir.isDirectory && sharedModelsDir.canWrite()
    }

    /**
     * Switches to phone storage after file access is granted, moving all
     * completed and partial files out of app storage. Call only after active
     * downloads have been suspended (their files must be closed).
     */
    @Synchronized
    fun activateSharedStorage(): StorageActivation {
        if (_sharedStorage.value) return StorageActivation(activated = true)
        if (!StorageAccess.hasAccess(appContext)) {
            return StorageActivation(activated = false, error = "File access was not granted.")
        }
        if (!ensureSharedDir()) {
            return StorageActivation(
                activated = false,
                error = "Could not create ${sharedModelsDir.absolutePath}. Check free space and file access.",
            )
        }
        val migration = ModelMigration.migrate(appModelsDir, sharedModelsDir)
        modelsDir = sharedModelsDir
        _sharedStorage.value = true
        // Re-read the saved index against the new folder. If file access had
        // been revoked earlier, the in-memory index was built against app
        // storage and dropped entries whose files actually live here; the
        // saved JSON still has them, so take a fresh look before adopting.
        _downloads.value = loadDownloads()
        adoptBuiltInFiles()
        scanLocalModelsLocked()
        _activeId.value = prefs.getString(KEY_ACTIVE, null)?.takeIf { isReadyId(it) }
        ensureActiveSelection()
        return StorageActivation(
            activated = true,
            movedFiles = migration.movedFiles,
            failedFiles = migration.failedFiles,
        )
    }

    /** Rescans the model folder for user-supplied .gguf files (call on resume). */
    @Synchronized
    fun refreshLocalModels() {
        scanLocalModelsLocked()
        ensureActiveSelection()
    }

    /** Adds built-in models already present in the current folder to the index. */
    @Synchronized
    private fun adoptBuiltInFiles() {
        var updated = _downloads.value
        for (spec in ModelCatalog.BUILT_IN) {
            if (updated.containsKey(spec.id)) continue
            val file = File(modelsDir, "${spec.id}.gguf")
            if (file.isFile) {
                updated = updated + (
                    spec.id to DownloadedModel(
                        id = spec.id,
                        fileName = spec.fileName,
                        sizeBytes = file.length(),
                        sha256 = spec.sha256,
                        completedAt = file.lastModified(),
                    )
                )
            }
        }
        if (updated != _downloads.value) {
            _downloads.value = updated
            saveDownloads(updated)
        }
    }

    /** Finds user .gguf files not owned by the built-in/custom-link index. */
    private fun scanLocalModelsLocked() {
        val exclude = HashSet<String>()
        ModelCatalog.BUILT_IN.forEach { exclude.add("${it.id}.gguf") }
        _downloads.value.keys.forEach { exclude.add("$it.gguf") }
        _custom.value.forEach { exclude.add("${it.id}.gguf") }
        _localModels.value = LocalGguf.scan(modelsDir, exclude)
    }

    private fun isReadyId(id: String): Boolean =
        _downloads.value.containsKey(id) || _localModels.value.any { it.id == id }

    fun isReady(id: String): Boolean = isReadyId(id)

    /** True for a downloaded model or a user .gguf file in the model folder. */
    fun isReady(spec: ModelSpec): Boolean = spec.local || _downloads.value.containsKey(spec.id)

    /** The GGUF path the engine should open (first shard for a split local model). */
    fun loadFileFor(spec: ModelSpec): File =
        if (spec.local) File(modelsDir, spec.fileName) else fileFor(spec.id)

    /** Total on-disk bytes of a model: all shards for split local models. */
    fun onDiskBytes(spec: ModelSpec): Long? =
        if (spec.local) spec.sizeBytes else _downloads.value[spec.id]?.sizeBytes

    @Synchronized
    private fun ensureActiveSelection() {
        val current = _activeId.value
        if (current != null && isReadyId(current)) return
        val next = (_downloads.value.keys + _localModels.value.map { it.id }).firstOrNull()
        if (next != null) {
            _activeId.value = next
            prefs.edit().putString(KEY_ACTIVE, next).apply()
        } else if (current != null) {
            _activeId.value = null
            prefs.edit().putString(KEY_ACTIVE, null).apply()
        }
    }

    fun fileFor(id: String): File = File(modelsDir, "$id.gguf")
    fun partFileFor(id: String): File = File(modelsDir, "$id.gguf.part")

    /** Built-in entries, custom links in the order added, then user .gguf files. */
    fun catalog(): List<ModelSpec> {
        val downloaded = _downloads.value
        val customSpecs = _custom.value.map { custom ->
            val onDisk = downloaded[custom.id]
            ModelSpec(
                id = custom.id,
                name = LocalGguf.withQuant(custom.name),
                fileName = custom.fileName,
                url = custom.url,
                sizeBytes = onDisk?.sizeBytes,
                sha256 = null,
                kind = ModelKind.CUSTOM,
                description = "Custom GGUF link. Treated as a chat model with the prompt template inside the file.",
                badge = "Custom",
                custom = true,
            )
        }
        val localSpecs = _localModels.value.map { local ->
            ModelSpec(
                id = local.id,
                name = local.displayName,
                fileName = local.firstFileName,
                url = "",
                sizeBytes = local.sizeBytes,
                sha256 = null,
                kind = ModelKind.CUSTOM,
                description = if (local.splitShards > 1) {
                    "Split GGUF (${local.splitShards} files) on this phone. Treated as a chat model with its template inside the file."
                } else {
                    "GGUF file on this phone. Treated as a chat model with the template inside the file."
                },
                badge = "On this phone",
                custom = true,
                local = true,
            )
        }
        return ModelCatalog.BUILT_IN + customSpecs + localSpecs
    }

    fun spec(id: String): ModelSpec? = catalog().firstOrNull { it.id == id }

    @Synchronized
    fun markDownloaded(model: DownloadedModel) {
        val updated = _downloads.value + (model.id to model)
        _downloads.value = updated
        saveDownloads(updated)
        val current = _activeId.value
        if (current == null || !isReadyId(current)) {
            _activeId.value = model.id
            prefs.edit().putString(KEY_ACTIVE, model.id).apply()
        }
    }

    @Synchronized
    fun removeDownloaded(id: String) {
        fileFor(id).delete()
        partFileFor(id).delete()
        val updated = _downloads.value - id
        _downloads.value = updated
        saveDownloads(updated)
        if (_activeId.value == id) {
            _activeId.value = null
            prefs.edit().putString(KEY_ACTIVE, null).apply()
        }
        ensureActiveSelection()
    }

    /** Deletes a user .gguf (all shards) from the model folder and the list. */
    @Synchronized
    fun removeLocal(id: String) {
        val local = _localModels.value.firstOrNull { it.id == id } ?: return
        local.fileNames.forEach { name -> File(modelsDir, name).delete() }
        scanLocalModelsLocked()
        if (_activeId.value == id) {
            _activeId.value = null
            prefs.edit().putString(KEY_ACTIVE, null).apply()
        }
        ensureActiveSelection()
    }

    @Synchronized
    fun setActive(id: String?) {
        if (id != null && !isReadyId(id)) return
        _activeId.value = id
        prefs.edit().putString(KEY_ACTIVE, id).apply()
    }

    /**
     * Validates and stores a custom link. Returns the entry, or throws
     * IllegalArgumentException with a message suitable for the dialog.
     */
    @Synchronized
    fun addCustom(rawUrl: String): CustomModel {
        var candidate = rawUrl.trim()
        if (candidate.isEmpty()) throw IllegalArgumentException("Paste a link to a .gguf file.")
        if (!candidate.contains("://")) candidate = "https://$candidate"
        var uri = try {
            URI(candidate)
        } catch (_: Exception) {
            throw IllegalArgumentException("That does not look like a valid link.")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            throw IllegalArgumentException("The link must start with https:// or http://.")
        }
        if (uri.host.isNullOrBlank()) throw IllegalArgumentException("The link has no host name.")
        var path = uri.rawPath.orEmpty()
        // A Hugging Face file page (/blob/) is HTML; its raw file lives at /resolve/.
        if (uri.host.endsWith("huggingface.co", ignoreCase = true) && path.contains("/blob/")) {
            candidate = candidate.replaceFirst("/blob/", "/resolve/")
            uri = URI(candidate)
            path = uri.rawPath.orEmpty()
        }
        val rawName = path.substringAfterLast('/')
        val decodedName = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
        if (!decodedName.lowercase().endsWith(".gguf") || decodedName.length <= 5) {
            throw IllegalArgumentException(
                "The link must point directly to a .gguf file. On Hugging Face open the file's " +
                    "\"resolve\" link (or paste its /blob/ page link and it will be converted).",
            )
        }
        val id = "custom-" + sha256Hex(candidate.toByteArray(Charsets.UTF_8)).take(12)
        _custom.value.firstOrNull { it.id == id }?.let { return it }
        val name = LocalGguf.nameFromFileName(decodedName).ifBlank { "Custom model" }.take(80)
        val model = CustomModel(id = id, name = name, fileName = decodedName, url = candidate)
        val updated = _custom.value + model
        _custom.value = updated
        saveCustom(updated)
        return model
    }

    @Synchronized
    fun removeCustom(id: String) {
        if (!id.startsWith("custom-")) return
        if (_downloads.value.containsKey(id)) removeDownloaded(id)
        val updated = _custom.value.filterNot { it.id == id }
        _custom.value = updated
        saveCustom(updated)
        if (_activeId.value == id) {
            _activeId.value = null
            prefs.edit().putString(KEY_ACTIVE, null).apply()
        }
        ensureActiveSelection()
    }

    private fun loadDownloads(): Map<String, DownloadedModel> {
        val out = LinkedHashMap<String, DownloadedModel>()
        val raw = prefs.getString(KEY_DOWNLOADS, null) ?: return out
        runCatching {
            val root = JSONObject(raw)
            for (id in root.keys()) {
                val item = root.optJSONObject(id) ?: continue
                val fileName = item.optString("fileName")
                val file = File(modelsDir, "$id.gguf")
                // An index entry without its file (cleared data, failed rename)
                // is not a downloaded model.
                if (!file.isFile) continue
                out[id] = DownloadedModel(
                    id = id,
                    fileName = fileName,
                    sizeBytes = item.optLong("sizeBytes", file.length()),
                    sha256 = item.optString("sha256").takeIf { it.isNotBlank() },
                    completedAt = item.optLong("completedAt", 0L),
                )
            }
        }
        return out
    }

    private fun saveDownloads(downloads: Map<String, DownloadedModel>) {
        val root = JSONObject()
        for ((id, model) in downloads) {
            root.put(
                id,
                JSONObject()
                    .put("fileName", model.fileName)
                    .put("sizeBytes", model.sizeBytes)
                    .put("sha256", model.sha256 ?: "")
                    .put("completedAt", model.completedAt),
            )
        }
        prefs.edit().putString(KEY_DOWNLOADS, root.toString()).apply()
    }

    private fun loadCustom(): List<CustomModel> {
        val raw = prefs.getString(KEY_CUSTOM, null) ?: return emptyList()
        val out = ArrayList<CustomModel>()
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val url = item.optString("url")
                val fileName = item.optString("fileName")
                if (id.startsWith("custom-") && url.isNotBlank() && fileName.isNotBlank()) {
                    out.add(CustomModel(id, item.optString("name"), fileName, url))
                }
            }
        }
        return out
    }

    private fun saveCustom(custom: List<CustomModel>) {
        val array = JSONArray()
        for (model in custom) {
            array.put(
                JSONObject()
                    .put("id", model.id)
                    .put("name", model.name)
                    .put("fileName", model.fileName)
                    .put("url", model.url),
            )
        }
        prefs.edit().putString(KEY_CUSTOM, array.toString()).apply()
    }

    companion object {
        private const val KEY_ACTIVE = "active_model"
        private const val KEY_DOWNLOADS = "downloads"
        private const val KEY_CUSTOM = "custom_models"

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
