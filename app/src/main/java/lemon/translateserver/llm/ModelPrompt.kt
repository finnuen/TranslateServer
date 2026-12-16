package lemon.translateserver.llm

import lemon.translateserver.util.jsonEscape

enum class ModelKind { HY_MT2_MANGA, PLAMO, CUSTOM }

data class ChatMessage(val role: String, val content: String)

/** Sampling and stopping settings for one generation. Temperature 0 means greedy. */
data class SamplerConfig(
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val minP: Float,
    val repeatPenalty: Float,
    val repeatLastN: Int,
)

data class GeneratePrompt(
    val prompt: ByteArray,
    val maxTokens: Int,
    val sampler: SamplerConfig,
    val stopStrings: List<String>,
    val addSpecial: Boolean,
    val parseSpecial: Boolean,
    /**
     * Optional UTF-8 prefix of [prompt] that is identical for every segment
     * (the long Hy-MT2 instructions, the PFML3 opening). The native engine
     * evaluates it once into the KV cache and only prefills the suffix on
     * later calls, so `prompt` is still the complete prompt for logging and
     * fake engines.
     */
    val sharedPrefix: ByteArray? = null,
)

/**
 * What one `LlmEngine.generate` call cost, measured around the native loop.
 * Decode time excludes prompt prefill and covers only token generation, so
 * `generatedTokens / decodeSeconds` is the token speed shown to the user.
 */
data class GenerationStats(
    val generatedTokens: Int = 0,
    val decodeSeconds: Double = 0.0,
    val promptTokens: Int = 0,
    val prefillSeconds: Double = 0.0,
) {
    val tokensPerSecond: Double get() = if (decodeSeconds > 1e-9) generatedTokens / decodeSeconds else 0.0
    val prefillTokensPerSecond: Double get() = if (prefillSeconds > 1e-9) promptTokens / prefillSeconds else 0.0
}

interface TokenListener {
    /** Returns false to stop generation (the client went away, for example). */
    fun onToken(piece: ByteArray): Boolean
}

/**
 * Receives one batched translation in strict segment order: start(0), its
 * pieces, end(0), start(1), ... even though the engine generates the segments
 * in parallel. Returning false from [onToken] cancels the whole batch.
 */
interface BatchTokenListener {
    fun onSegmentStart(segment: Int) {}
    fun onToken(segment: Int, piece: ByteArray): Boolean
    fun onSegmentEnd(segment: Int) {}
}

/** The part of a model runner the HTTP server needs. `LlamaEngine` is the real one. */
interface LlmEngine {
    val modelId: String
    val kind: ModelKind

    /** True when [generateBatch] generates a page's segments in parallel. */
    val supportsBatch: Boolean get() = false

    /**
     * Returns null on success, or a human-readable error. When a call succeeds
     * the engine reports its token counts and timings through [onStats] before
     * returning; engines without native timings (test fakes) may not call it.
     */
    fun generate(
        prompt: GeneratePrompt,
        listener: TokenListener,
        onStats: (GenerationStats) -> Unit = {},
    ): String?

    /**
     * Translates several prompts that share one [GeneratePrompt.sharedPrefix],
     * generating them in parallel in the same KV context. [listener] receives
     * segments in order. Returns null on success or an error message.
     */
    fun generateBatch(
        prompts: List<GeneratePrompt>,
        listener: BatchTokenListener,
        onStats: (GenerationStats) -> Unit = {},
    ): String? = "This engine does not support batched generation."

    /**
     * Applies the model's embedded chat template to [messages]. Returns null
     * when the template or model cannot be used; only custom models need this.
     */
    fun formatChat(messages: List<ChatMessage>, addAssistant: Boolean): String? = null
}

/** One segment of a Lemon MTL page request, or the single line of a plain request. */
data class SegmentPlan(
    val prompt: GeneratePrompt,
    val label: String = "",
)

/** What a chat completion request asks to translate. */
data class TranslationJob(
    val messages: List<ChatMessage>,
    val segments: List<String>,
    val isBatch: Boolean,
    val sourceLanguage: String?,
    val targetLanguage: String?,
    val systemText: String,
    val rawUserText: String,
)

object ModelPrompt {

    private const val SEGMENTS_MARKER = "Segments:\n"
    private val SEGMENT_LINE = Regex("""^\s*(\d+):\s?(.*)$""")
    private val LANGUAGE_LINE = Regex("""from (.+?) into natural (.+?)\.(?:\s|$)""")
    private val PLAMO_MARKER = Regex("""\[plamo-translate\]""", RegexOption.IGNORE_CASE)
    private val PLAMO_TARGET = Regex("""(?:^|\s)target_lang=([A-Za-z0-9-]+)""", RegexOption.IGNORE_CASE)

    /**
     * Reads Lemon MTL's prompt shape (numbered lines after a final "Segments:"
     * line) or treats the last user message as one plain line. Throws
     * [IllegalArgumentException] when a "Segments:" block is present but empty.
     */
    fun parseJob(messages: List<ChatMessage>): TranslationJob {
        require(messages.isNotEmpty()) { "messages must not be empty" }
        val systemText = messages.filter { it.role == "system" }.joinToString("\n") { it.content }
        val lastUser = messages.lastOrNull { it.role == "user" }?.content
            ?: throw IllegalArgumentException("The request has no user message.")
        val markerAt = lastUser.lastIndexOf(SEGMENTS_MARKER)
        if (markerAt >= 0) {
            val block = lastUser.substring(markerAt + SEGMENTS_MARKER.length)
            val segments = block.lineSequence().mapNotNull { line ->
                SEGMENT_LINE.matchEntire(line)?.groupValues?.get(2)
            }.toList()
            require(segments.isNotEmpty()) { "The Segments block has no numbered lines." }
            val match = LANGUAGE_LINE.find(lastUser)
            return TranslationJob(
                messages = messages,
                segments = segments,
                isBatch = true,
                sourceLanguage = match?.groupValues?.get(1)?.trim(),
                targetLanguage = match?.groupValues?.get(2)?.trim(),
                systemText = systemText,
                rawUserText = lastUser,
            )
        }
        return TranslationJob(
            messages = messages,
            segments = listOf(lastUser),
            isBatch = false,
            sourceLanguage = null,
            targetLanguage = null,
            systemText = systemText,
            rawUserText = lastUser,
        )
    }

    /**
     * Builds the per-segment plans for a built-in translation model. All
     * validation happens here, before the server has committed to streaming,
     * so an unsupported language is a clean HTTP 400 instead of a broken SSE.
     */
    fun buildPlans(engine: LlmEngine, job: TranslationJob, requestedMaxTokens: Int?): List<SegmentPlan> {
        return when (engine.kind) {
            ModelKind.HY_MT2_MANGA -> buildHyPlans(job, requestedMaxTokens)
            ModelKind.PLAMO -> buildPlamoPlans(job, requestedMaxTokens)
            ModelKind.CUSTOM -> throw IllegalArgumentException("Custom models are not translated segment by segment.")
        }
    }

    private fun buildHyPlans(job: TranslationJob, requestedMaxTokens: Int?): List<SegmentPlan> {
        val target = job.targetLanguage ?: "English"
        val targetCode = Languages.codeOrNull(target)
            ?: throw IllegalArgumentException("Language \"$target\" is not supported directly. Use a PLaMo model, or pick English as the target.")
        if (targetCode != "en") {
            throw IllegalArgumentException(
                "Hy-MT2 Manga v5 translates Japanese into English only. " +
                    "For $target, choose a PLaMo 3 Translate model instead.",
            )
        }
        val maxTokens = (requestedMaxTokens ?: DEFAULT_PER_SEGMENT_TOKENS).coerceIn(16, 2048)
        // The real chat tokens use FULLWIDTH vertical bars (U+FF5C):
        // <｜hy_User｜> and <｜hy_Assistant｜>. ASCII "<|hy_User|>" is not in
        // the vocabulary: it tokenizes as plain text, so the model never sees
        // the turn boundary and rambles or leaks the prompt. Copy these from
        // tokenizer_config.json, not from a rendered model card.
        //
        // Everything up to the line to translate is identical for every
        // segment and request. It is marked as the shared prefix so the native
        // engine prefills those ~50 tokens once instead of per segment.
        val instructionPrefix = buildString {
            append("<｜hy_User｜>")
            append("Reference the following manga translations:")
            append("\n\n")
            append("Translate the following text from Japanese into English as natural, concise manga dialogue. ")
            append("Preserve specific nouns, exact meaning, speaker intent, tone, punctuation, and sound effects. ")
            append("Output only the translated result without any explanation:")
            append("\n\n")
        }
        val prefixBytes = instructionPrefix.toByteArray(Charsets.UTF_8)
        return job.segments.mapIndexed { index, segment ->
            val prompt = instructionPrefix + segment + "<｜hy_Assistant｜>"
            SegmentPlan(
                prompt = GeneratePrompt(
                    prompt = prompt.toByteArray(Charsets.UTF_8),
                    maxTokens = maxTokens,
                    sampler = HY_SAMPLER,
                    stopStrings = emptyList(),
                    addSpecial = true, // llama.cpp adds <|hy_begin_of_sentence|>.
                    parseSpecial = true,
                    sharedPrefix = prefixBytes,
                ),
                label = "hy segment ${index + 1}",
            )
        }
    }

    private fun buildPlamoPlans(job: TranslationJob, requestedMaxTokens: Int?): List<SegmentPlan> {
        val explicitTarget = job.targetLanguage
        val targetCode = if (explicitTarget != null) {
            Languages.codeOrNull(explicitTarget)
                ?: throw IllegalArgumentException(
                    "Language \"$explicitTarget\" is not supported by PLaMo 3 Translate. It translates 53 " +
                        "languages (for example English, Japanese, Simplified Chinese, Korean, French, German, " +
                        "Spanish and Russian). Lemon MTL's Portuguese, Turkish, Ukrainian, Czech, Mongolian, " +
                        "Tibetan, Cantonese and Uyghur targets are not among them; use another provider for those.",
                )
        } else {
            // A plain request with a [plamo-translate] system message names its
            // target; otherwise use PLaMo's Japanese/English switching.
            PLAMO_TARGET.find(job.systemText)?.groupValues?.get(1)?.lowercase()?.let { candidate ->
                Languages.canonicalCode(candidate)
            } ?: if (job.isBatch) "en" else inferPlamoTarget(job.segments.first())
        }
        val maxTokens = (requestedMaxTokens ?: DEFAULT_PER_SEGMENT_TOKENS).coerceIn(16, 2048)
        // PFML3 opening: identical for every segment and every target language
        // (the target code sits after the source text). Shared prefix → the
        // engine prefills these ~12 tokens once per server run.
        val openingPrefix = "<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>"
        val prefixBytes = openingPrefix.toByteArray(Charsets.UTF_8)
        return job.segments.mapIndexed { index, segment ->
            val prompt = buildString {
                append(openingPrefix)
                append(segment)
                append("<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>")
                append(targetCode)
                append("<|plamo:msg|>")
            }
            SegmentPlan(
                prompt = GeneratePrompt(
                    prompt = prompt.toByteArray(Charsets.UTF_8),
                    maxTokens = maxTokens,
                    sampler = PLAMO_SAMPLER,
                    stopStrings = listOf("<|plamo:tag|>", "<|plamo:bos|>"),
                    addSpecial = true, // llama.cpp adds <|plamo:bos|>.
                    parseSpecial = true,
                    sharedPrefix = prefixBytes,
                ),
                label = "plamo segment ${index + 1} ($targetCode)",
            )
        }
    }

    /** Japanese kana or CJK text goes to English; anything else goes to Japanese. */
    private fun inferPlamoTarget(text: String): String {
        for (ch in text) {
            if ((ch.code in 0x3040..0x30FF) || (ch.code in 0x4E00..0x9FFF) || (ch.code in 0x3400..0x4DBF)) {
                return "en"
            }
        }
        return "ja"
    }

    /** Fallback prompt when a custom GGUF does not carry a template llama.cpp understands. */
    fun chatMlFallback(messages: List<ChatMessage>): String = buildString {
        for (message in messages) {
            append("<|im_start|>").append(message.role).append('\n')
            append(message.content)
            append("<|im_end|>\n")
        }
        append("<|im_start|>assistant\n")
    }

    fun samplerForCustom(requestedTemperature: Float?): SamplerConfig {
        val temperature = requestedTemperature ?: 0.2f
        return if (temperature <= 0f) {
            SamplerConfig(0f, 0, 0f, 0f, 1f, 0)
        } else {
            SamplerConfig(temperature.coerceAtMost(2f), 40, 0.9f, 0.05f, 1.05f, 64)
        }
    }

    const val DEFAULT_PER_SEGMENT_TOKENS = 512
    const val DEFAULT_CUSTOM_TOKENS = 2048

    /** Sampling recommended by the Hy-MT2 v5 model card. */
    val HY_SAMPLER = SamplerConfig(
        temperature = 0.15f,
        topK = 20,
        topP = 0.6f,
        minP = 0f,
        repeatPenalty = 1.05f,
        repeatLastN = 64,
    )

    /** PLaMo 3 Translate's model card asks for temperature 0. */
    val PLAMO_SAMPLER = SamplerConfig(
        temperature = 0f,
        topK = 0,
        topP = 0f,
        minP = 0f,
        repeatPenalty = 1f,
        repeatLastN = 0,
    )
}

/**
 * Language names (as Lemon MTL and chat_template_kwargs write them) to the
 * codes PLaMo 3 Translate expects.
 */
object Languages {
    private val NAME_TO_CODE = mapOf(
        "japanese" to "ja", "ja" to "ja",
        "english" to "en", "en" to "en",
        "chinese (simplified)" to "zh-hans", "simplified chinese" to "zh-hans",
        "chinese simplified" to "zh-hans", "chinese" to "zh-hans", "mandarin" to "zh-hans",
        "zh" to "zh-hans", "zh-hans" to "zh-hans", "zh-cn" to "zh-hans",
        "chinese (traditional)" to "zh-hant", "traditional chinese" to "zh-hant",
        "chinese traditional" to "zh-hant", "zh-hant" to "zh-hant", "zh-tw" to "zh-hant",
        "korean" to "ko", "ko" to "ko",
        "arabic" to "ar", "ar" to "ar",
        "azerbaijani" to "az", "az" to "az",
        "belarusian" to "be", "be" to "be",
        "bulgarian" to "bg", "bg" to "bg",
        "bengali" to "bn", "bn" to "bn",
        "catalan" to "ca", "ca" to "ca",
        "cebuano" to "ceb", "ceb" to "ceb",
        "german" to "de", "de" to "de",
        "spanish" to "es", "es" to "es",
        "estonian" to "et", "et" to "et",
        "basque" to "eu", "eu" to "eu",
        "persian" to "fa", "farsi" to "fa", "fa" to "fa",
        "french" to "fr", "fr" to "fr",
        "gujarati" to "gu", "gu" to "gu",
        "hebrew" to "he", "he" to "he",
        "hindi" to "hi", "hi" to "hi",
        "croatian" to "hr", "hr" to "hr",
        "hungarian" to "hu", "hu" to "hu",
        "armenian" to "hy", "hy" to "hy",
        "indonesian" to "id", "id" to "id",
        "italian" to "it", "it" to "it",
        "javanese" to "jv", "jv" to "jv",
        "georgian" to "ka", "ka" to "ka",
        "kazakh" to "kk", "kk" to "kk",
        "khmer" to "km", "km" to "km",
        "lithuanian" to "lt", "lt" to "lt",
        "latvian" to "lv", "lv" to "lv",
        "malayalam" to "ml", "ml" to "ml",
        "marathi" to "mr", "mr" to "mr",
        "malay" to "ms", "ms" to "ms",
        "burmese" to "my", "myanmar" to "my", "my" to "my",
        "nepali" to "ne", "ne" to "ne",
        "dutch" to "nl", "nl" to "nl",
        "punjabi" to "pa", "pa" to "pa",
        "polish" to "pl", "pl" to "pl",
        "russian" to "ru", "ru" to "ru",
        "sinhala" to "si", "si" to "si",
        "slovak" to "sk", "sk" to "sk",
        "slovenian" to "sl", "sl" to "sl",
        "serbian" to "sr", "sr" to "sr",
        "swahili" to "sw", "sw" to "sw",
        "tamil" to "ta", "ta" to "ta",
        "telugu" to "te", "te" to "te",
        "thai" to "th", "th" to "th",
        "tagalog" to "tl", "filipino" to "tl", "tl" to "tl",
        "urdu" to "ur", "ur" to "ur",
        "uzbek" to "uz", "uz" to "uz",
        "vietnamese" to "vi", "vi" to "vi",
    )

    fun codeOrNull(name: String): String? = NAME_TO_CODE[name.trim().lowercase()]

    /** Accepts a code or a name and returns the form PLaMo uses. */
    fun canonicalCode(value: String): String? {
        val key = value.trim().lowercase()
        return NAME_TO_CODE[key] ?: when (key) {
            "auto" -> "auto"
            else -> null
        }
    }
}

/**
 * Builds the JSON array Lemon MTL expects, one segment at a time, while the
 * model is still generating. The streamed deltas concatenate to exactly:
 *
 *     ["first translation","second translation"]
 *
 * so a client that only reads the final text sees valid JSON, and a client
 * that watches deltas sees the characters arrive live. Leading and trailing
 * whitespace of each translation is dropped without ever emitting it.
 */
class SegmentJsonStreamer(private val emit: (String) -> Boolean) {
    private var started = false
    private var segmentOpen = false
    private var segmentStarted = false
    private var pendingWhitespace = StringBuilder()
    private var anySegment = false

    fun start(): Boolean {
        if (started) return true
        started = true
        return emit("[")
    }

    fun beginSegment(): Boolean {
        if (!start()) return false
        if (anySegment && !emit(",")) return false
        anySegment = true
        segmentOpen = true
        segmentStarted = false
        pendingWhitespace = StringBuilder()
        return emit("\"")
    }

    fun feed(text: String): Boolean {
        if (!segmentOpen || text.isEmpty()) return true
        var value = text
        if (!segmentStarted) {
            val first = value.indexOfFirst { !it.isWhitespace() }
            if (first < 0) return true
            segmentStarted = true
            value = value.substring(first)
        }
        // Hold trailing whitespace until a later piece proves it is inner
        // whitespace, so a translation that ends in "\n" never emits it.
        val combined = pendingWhitespace.toString() + value
        pendingWhitespace = StringBuilder()
        var lastNonWhitespace = combined.length - 1
        while (lastNonWhitespace >= 0 && combined[lastNonWhitespace].isWhitespace()) lastNonWhitespace--
        if (lastNonWhitespace < 0) {
            pendingWhitespace.append(combined)
            return true
        }
        if (lastNonWhitespace < combined.length - 1) {
            pendingWhitespace.append(combined, lastNonWhitespace + 1, combined.length)
        }
        return emit(jsonEscape(combined.substring(0, lastNonWhitespace + 1)))
    }

    fun endSegment(): Boolean {
        if (!segmentOpen) return true
        segmentOpen = false
        segmentStarted = false
        pendingWhitespace = StringBuilder()
        return emit("\"")
    }

    fun finish(): Boolean {
        if (!started) start()
        if (segmentOpen) endSegment()
        return emit("]")
    }
}

/** Streams one translated segment as plain text, dropping outer whitespace. */
class PlainTextStreamer(private val emit: (String) -> Boolean) {
    private var started = false
    private var pendingWhitespace = StringBuilder()

    fun feed(text: String): Boolean {
        if (text.isEmpty()) return true
        var value = text
        if (!started) {
            val first = value.indexOfFirst { !it.isWhitespace() }
            if (first < 0) return true
            started = true
            value = value.substring(first)
        }
        val combined = pendingWhitespace.toString() + value
        pendingWhitespace = StringBuilder()
        var lastNonWhitespace = combined.length - 1
        while (lastNonWhitespace >= 0 && combined[lastNonWhitespace].isWhitespace()) lastNonWhitespace--
        if (lastNonWhitespace < 0) {
            pendingWhitespace.append(combined)
            return true
        }
        if (lastNonWhitespace < combined.length - 1) {
            pendingWhitespace.append(combined, lastNonWhitespace + 1, combined.length)
        }
        return emit(combined.substring(0, lastNonWhitespace + 1))
    }
}
