package lemon.translateserver.llm

import java.io.Closeable
import java.io.IOException

/**
 * JNI surface of app/src/main/cpp/llama_jni.cpp. Keep the method names and
 * signatures in step with the JNIEXPORT names there.
 */
object NativeLlama {
    init {
        System.loadLibrary("translate_jni")
    }

    external fun nativeInit()
    external fun nativeLastError(): String
    external fun nativeLoad(path: String, nCtx: Int, nThreads: Int, nThreadsBatch: Int, nSeqMax: Int): Long
    external fun nativeFree(handle: Long)
    external fun nativeFormatChat(
        handle: Long,
        template: ByteArray?,
        roles: Array<String>,
        contents: Array<ByteArray>,
        addAssistant: Boolean,
    ): ByteArray?

    external fun nativeGenerate(
        handle: Long,
        prompt: ByteArray,
        sharedPrefix: ByteArray?,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        stopA: ByteArray?,
        stopB: ByteArray?,
        addSpecial: Boolean,
        parseSpecial: Boolean,
        listener: TokenListener,
    ): String?

    external fun nativeGenerateBatch(
        handle: Long,
        sharedPrefix: ByteArray?,
        prompts: Array<ByteArray>,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        stopA: ByteArray?,
        stopB: ByteArray?,
        addSpecial: Boolean,
        parseSpecial: Boolean,
        listener: BatchTokenListener,
    ): String?

    /**
     * Readings from this thread's most recent successful nativeGenerate or
     * nativeGenerateBatch: `[generatedTokens, decodeSeconds, promptTokens,
     * prefillSeconds]`. Read immediately after the call, before releasing the
     * engine lock.
     */
    external fun nativeLastStats(): DoubleArray
}

/**
 * One loaded llama.cpp model. [generate] serializes on the native engine's
 * mutex, so two HTTP requests can call it at once and simply queue.
 */
class LlamaEngine private constructor(
    private var handle: Long,
    override val modelId: String,
    override val kind: ModelKind,
) : LlmEngine, Closeable {

    private val lock = Any()

    /** Hy-MT2 and PLaMo pages translate their segments in parallel. */
    override val supportsBatch: Boolean
        get() = kind == ModelKind.HY_MT2_MANGA || kind == ModelKind.PLAMO

    override fun generate(
        prompt: GeneratePrompt,
        listener: TokenListener,
        onStats: (GenerationStats) -> Unit,
    ): String? = synchronized(lock) {
        val current = handle
        if (current == 0L) return "The model is not loaded."
        val stops = prompt.stopStrings.take(2).map { it.toByteArray(Charsets.UTF_8) }
        val sampler = prompt.sampler
        val error = NativeLlama.nativeGenerate(
            handle = current,
            prompt = prompt.prompt,
            sharedPrefix = prompt.sharedPrefix,
            maxTokens = prompt.maxTokens,
            temperature = sampler.temperature,
            topK = sampler.topK,
            topP = sampler.topP,
            minP = sampler.minP,
            repeatPenalty = sampler.repeatPenalty,
            repeatLastN = sampler.repeatLastN,
            stopA = stops.getOrNull(0),
            stopB = stops.getOrNull(1),
            addSpecial = prompt.addSpecial,
            parseSpecial = prompt.parseSpecial,
            listener = listener,
        )
        if (error == null) {
            // Same thread, still inside the engine lock: the JNI side kept
            // these readings in a thread-local slot.
            val stats = NativeLlama.nativeLastStats()
            if (stats.size >= 4) {
                onStats(
                    GenerationStats(
                        generatedTokens = stats[0].toInt(),
                        decodeSeconds = stats[1],
                        promptTokens = stats[2].toInt(),
                        prefillSeconds = stats[3],
                    ),
                )
            }
        }
        error
    }

    override fun generateBatch(
        prompts: List<GeneratePrompt>,
        listener: BatchTokenListener,
        onStats: (GenerationStats) -> Unit,
    ): String? = synchronized(lock) {
        val current = handle
        if (current == 0L) return "The model is not loaded."
        val first = prompts.firstOrNull() ?: return "No segments to translate."
        val prefix = first.sharedPrefix ?: return "Batched generation needs a shared prompt prefix."
        if (prompts.any { it.sharedPrefix == null || !it.sharedPrefix.contentEquals(prefix) }) {
            return "All batched segments must share the same prompt prefix."
        }
        val sampler = first.sampler
        val stops = first.stopStrings.take(2).map { it.toByteArray(Charsets.UTF_8) }
        val error = NativeLlama.nativeGenerateBatch(
            handle = current,
            sharedPrefix = prefix,
            prompts = Array(prompts.size) { prompts[it].prompt },
            maxTokens = first.maxTokens,
            temperature = sampler.temperature,
            topK = sampler.topK,
            topP = sampler.topP,
            minP = sampler.minP,
            repeatPenalty = sampler.repeatPenalty,
            repeatLastN = sampler.repeatLastN,
            stopA = stops.getOrNull(0),
            stopB = stops.getOrNull(1),
            addSpecial = first.addSpecial,
            parseSpecial = first.parseSpecial,
            listener = listener,
        )
        if (error == null) {
            val stats = NativeLlama.nativeLastStats()
            if (stats.size >= 4) {
                onStats(
                    GenerationStats(
                        generatedTokens = stats[0].toInt(),
                        decodeSeconds = stats[1],
                        promptTokens = stats[2].toInt(),
                        prefillSeconds = stats[3],
                    ),
                )
            }
        }
        error
    }

    override fun formatChat(messages: List<ChatMessage>, addAssistant: Boolean): String? = synchronized(lock) {
        val current = handle
        if (current == 0L) return null
        val roles = messages.map { it.role }.toTypedArray()
        val contents = messages.map { it.content.toByteArray(Charsets.UTF_8) }.toTypedArray()
        val bytes = NativeLlama.nativeFormatChat(current, null, roles, contents, addAssistant) ?: return null
        String(bytes, Charsets.UTF_8)
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                NativeLlama.nativeFree(handle)
                handle = 0L
            }
        }
    }

    companion object {
        const val CONTEXT_TOKENS = 4096

        /**
         * Decode threads: half the cores, capped at six. The native side puts
         * these on the fastest CPU cluster (4 big cores on a 4+4 phone).
         */
        fun defaultThreads(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            return (cores / 2).coerceIn(2, 6)
        }

        /**
         * Prompt-prefill thread count. The native side runs decode and prefill
         * on the same pinned pool; adding little cores for prefill measured
         * slower because every graph waits on the slowest core.
         */
        fun defaultBatchThreads(): Int = defaultThreads()

        /**
         * Batched sequence layout: sequences 0..7 are working slots for the
         * segments of one batch, sequence 8 holds the cached prompt prefix.
         * With 9 sequences the 4096-token context gives each sequence 512
         * tokens (prefix + line + generated translation). Used by both
         * Hy-MT2 Manga and PLaMo 3 Translate pages.
         */
        const val BATCH_SEQUENCES = 9

        @Throws(IOException::class)
        fun load(modelId: String, kind: ModelKind, path: String): LlamaEngine {
            NativeLlama.nativeInit()
            val threads = defaultThreads()
            val batchThreads = defaultBatchThreads()
            val sequences = when (kind) {
                ModelKind.HY_MT2_MANGA, ModelKind.PLAMO -> BATCH_SEQUENCES
                ModelKind.CUSTOM -> 1
            }
            val handle = NativeLlama.nativeLoad(path, CONTEXT_TOKENS, threads, batchThreads, sequences)
            if (handle == 0L) {
                val reason = NativeLlama.nativeLastError().ifBlank {
                    "The model could not be loaded. The file may be damaged, or the phone may be low on memory."
                }
                throw IOException(reason)
            }
            return LlamaEngine(handle, modelId, kind)
        }
    }
}
