package lemon.translateserver

import lemon.translateserver.llm.ChatMessage
import lemon.translateserver.llm.GeneratePrompt
import lemon.translateserver.llm.LlmEngine
import lemon.translateserver.llm.ModelKind
import lemon.translateserver.llm.ModelPrompt
import lemon.translateserver.llm.PlainTextStreamer
import lemon.translateserver.llm.SegmentJsonStreamer
import lemon.translateserver.llm.TokenListener
import lemon.translateserver.server.OpenAiServer
import lemon.translateserver.util.Utf8StreamDecoder
import lemon.translateserver.util.jsonEscape
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class CoreTest {

    private fun lemonPrompt(texts: List<String>, source: String = "Japanese", target: String = "English"): String = buildString {
        append("You are a professional manga translator.\n\n")
        append("Translation requirements:\n")
        append("- Translate every input segment from $source into natural $target.\n")
        append("- Preserve meaning, character voice, emotional tone, relationship nuance, emphasis, and sound effects.\n\n")
        append("Output requirements:\n")
        append("- Return only a JSON array of strings, one translated string per segment, in the same order.\n\n")
        append("Segments:\n")
        texts.forEachIndexed { index, text -> append(index).append(": ").append(text).append('\n') }
    }

    private fun lemonMessages(texts: List<String>, source: String = "Japanese", target: String = "English") = listOf(
        ChatMessage("system", "You translate manga dialogue. Reply with a JSON array of strings only."),
        ChatMessage("user", lemonPrompt(texts, source, target)),
    )

    // ---- prompt parsing ----------------------------------------------------

    @Test fun parsesLemonSegmentBlock() {
        val job = ModelPrompt.parseJob(lemonMessages(listOf("こんにちは", "さようなら")))
        assertTrue(job.isBatch)
        assertEquals(listOf("こんにちは", "さようなら"), job.segments)
        assertEquals("Japanese", job.sourceLanguage)
        assertEquals("English", job.targetLanguage)
    }

    @Test fun aPlainMessageIsOneSegment() {
        val job = ModelPrompt.parseJob(listOf(ChatMessage("user", "こんにちは")))
        assertFalse(job.isBatch)
        assertEquals(listOf("こんにちは"), job.segments)
        assertNull(job.targetLanguage)
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptySegmentsBlockIsRejected() {
        ModelPrompt.parseJob(listOf(ChatMessage("user", "hello\n\nSegments:\n")))
    }

    @Test fun plamoPromptIsPfml3WithTargetCode() {
        val engine = FakeEngine("plamo-0.8b", ModelKind.PLAMO, emptyList())
        val job = ModelPrompt.parseJob(lemonMessages(listOf("こんにちは"), "Japanese", "English"))
        val plans = ModelPrompt.buildPlans(engine, job, null)
        assertEquals(1, plans.size)
        val text = String(plans[0].prompt.prompt, Charsets.UTF_8)
        assertEquals(
            "<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>こんにちは" +
                "<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>en<|plamo:msg|>",
            text,
        )
        assertTrue(plans[0].prompt.addSpecial)
        assertTrue(plans[0].prompt.parseSpecial)
        assertEquals(listOf("<|plamo:tag|>", "<|plamo:bos|>"), plans[0].prompt.stopStrings)
        assertEquals(0f, plans[0].prompt.sampler.temperature)
        // The PFML3 opening (before the source text) is reusable KV cache.
        val prefix = String(plans[0].prompt.sharedPrefix!!, Charsets.UTF_8)
        assertEquals("<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>", prefix)
        assertTrue(text.startsWith(prefix))
        assertTrue(text.endsWith("<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>en<|plamo:msg|>"))
    }

    @Test fun plamoMapsLanguageNamesAndVariants() {
        val engine = FakeEngine("plamo-2b", ModelKind.PLAMO, emptyList())
        val job = ModelPrompt.parseJob(lemonMessages(listOf("你好"), "Chinese (Simplified)", "Chinese (Traditional)"))
        val text = String(ModelPrompt.buildPlans(engine, job, null)[0].prompt.prompt, Charsets.UTF_8)
        assertTrue(text.contains("<|plamo:key|>lang<|plamo:val|>zh-hant<|plamo:msg|>"))
        assertEquals("tl", lemon.translateserver.llm.Languages.codeOrNull("Filipino"))
        assertEquals("ja", lemon.translateserver.llm.Languages.codeOrNull("Japanese"))
        assertNull(lemon.translateserver.llm.Languages.codeOrNull("Klingon"))
    }

    @Test fun hyMangaPromptMatchesModelCardAndIsEnglishOnly() {
        val engine = FakeEngine("hy", ModelKind.HY_MT2_MANGA, emptyList())
        val job = ModelPrompt.parseJob(lemonMessages(listOf("おはよう"), target = "English"))
        val plan = ModelPrompt.buildPlans(engine, job, null)[0]
        val text = String(plan.prompt.prompt, Charsets.UTF_8)
        // Fullwidth vertical bars are the actual tokenizer tokens; ASCII pipes
        // would be plain text and break the turn boundary.
        assertTrue(text.startsWith("<｜hy_User｜>Reference the following manga translations:\n\n"))
        assertTrue(text.contains("Output only the translated result without any explanation:\n\nおはよう<｜hy_Assistant｜>"))
        assertTrue(plan.prompt.addSpecial)
        assertEquals(0.15f, plan.prompt.sampler.temperature)
        assertEquals(20, plan.prompt.sampler.topK)
        assertEquals(0.6f, plan.prompt.sampler.topP, 0.0001f)
        assertEquals(1.05f, plan.prompt.sampler.repeatPenalty, 0.0001f)
        assertEquals(0f, plan.prompt.sampler.minP, 0.0001f)
        // The ~50-token manga instruction block is the shared prefix; only
        // the line and the assistant token vary per segment.
        val prefix = String(plan.prompt.sharedPrefix!!, Charsets.UTF_8)
        assertTrue(prefix.startsWith("<｜hy_User｜>Reference the following manga translations:\n\n"))
        assertTrue(prefix.endsWith("Output only the translated result without any explanation:\n\n"))
        assertTrue("prefix must be a byte prefix of the full prompt", text.startsWith(prefix))
        assertTrue(text.endsWith("おはよう<｜hy_Assistant｜>"))
        assertFalse(prefix.contains("おはよう"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun hyMangaRejectsOtherTargetLanguagesBeforeStreaming() {
        val engine = FakeEngine("hy", ModelKind.HY_MT2_MANGA, emptyList())
        val job = ModelPrompt.parseJob(lemonMessages(listOf("おはよう"), target = "French"))
        ModelPrompt.buildPlans(engine, job, null)
    }

    @Test fun plainPllamoRequestInfersTarget() {
        val engine = FakeEngine("plamo-0.8b", ModelKind.PLAMO, emptyList())
        val japanese = ModelPrompt.parseJob(listOf(ChatMessage("user", "こんにちは")))
        assertTrue(String(ModelPrompt.buildPlans(engine, japanese, null)[0].prompt.prompt, Charsets.UTF_8).contains("<|plamo:val|>en"))
        val english = ModelPrompt.parseJob(listOf(ChatMessage("user", "Hello there")))
        assertTrue(String(ModelPrompt.buildPlans(engine, english, null)[0].prompt.prompt, Charsets.UTF_8).contains("<|plamo:val|>ja"))
        val directed = ModelPrompt.parseJob(
            listOf(ChatMessage("system", "[plamo-translate]\ntarget_lang=fr"), ChatMessage("user", "Hello there")),
        )
        assertTrue(String(ModelPrompt.buildPlans(engine, directed, null)[0].prompt.prompt, Charsets.UTF_8).contains("<|plamo:val|>fr"))
    }

    // ---- UTF-8 streaming ---------------------------------------------------

    @Test fun utf8DecoderNeverSplitsAMultiByteCharacter() {
        val samples = listOf("こんにちは世界", "Hello, 世界! 👋🏽", "é", "日本語のテスト：漢字とひらがな")
        for (sample in samples) {
            val bytes = sample.toByteArray(Charsets.UTF_8)
            val decoder = Utf8StreamDecoder()
            val out = StringBuilder()
            // Feed one byte at a time: the worst case a tokenizer can produce.
            for (byte in bytes) out.append(decoder.feed(byteArrayOf(byte)))
            out.append(decoder.finish())
            assertEquals(sample, out.toString())
            assertFalse(out.contains('\uFFFD'))
        }
    }

    @Test fun utf8DecoderHandlesGroupsAndInvalidBytes() {
        val decoder = Utf8StreamDecoder()
        val bytes = "あいう".toByteArray(Charsets.UTF_8)
        assertEquals("あ", decoder.feed(bytes.copyOfRange(0, 3)))
        assertEquals("い", decoder.feed(bytes.copyOfRange(3, 6)))
        assertEquals("う", decoder.feed(bytes.copyOfRange(6, 9)))
        assertEquals("", decoder.finish())
        assertEquals("\uFFFD", Utf8StreamDecoder().feed(byteArrayOf(0xFF.toByte())))
    }

    // ---- JSON array streamer ----------------------------------------------

    @Test fun segmentStreamerBuildsExactJsonAndTrimsWhitespace() {
        val out = StringBuilder()
        val streamer = SegmentJsonStreamer { out.append(it); true }
        assertTrue(streamer.start())
        assertTrue(streamer.beginSegment())
        assertTrue(streamer.feed(" \n "))
        assertTrue(streamer.feed(" こんにちは"))
        assertTrue(streamer.feed("、\"世界\"\n"))
        assertTrue(streamer.feed("  \n "))
        assertTrue(streamer.endSegment())
        assertTrue(streamer.beginSegment())
        assertTrue(streamer.feed("Line 1\nLine 2\\end"))
        assertTrue(streamer.endSegment())
        assertTrue(streamer.finish())
        assertEquals("[\"こんにちは、\\\"世界\\\"\",\"Line 1\\nLine 2\\\\end\"]", out.toString())
        val parsed = JSONArray(out.toString())
        assertEquals("こんにちは、\"世界\"", parsed.getString(0))
        assertEquals("Line 1\nLine 2\\end", parsed.getString(1))
    }

    @Test fun jsonEscapeEscapesControlCharacters() {
        assertEquals("a\\\"b\\\\c\\n\\t\\u0001", jsonEscape("a\"b\\c\n\t\u0001"))
    }

    @Test fun plainTextStreamerTrimsOuterWhitespaceButKeepsInner() {
        val out = StringBuilder()
        val streamer = PlainTextStreamer { out.append(it); true }
        streamer.feed("  Hello ")
        streamer.feed("world  \n")
        assertEquals("Hello world", out.toString())
    }

    // ---- HTTP server -------------------------------------------------------

    private class FakeEngine(
        override val modelId: String,
        override val kind: ModelKind,
        private val responses: List<List<ByteArray>>,
        private val failure: String? = null,
        private val chatResponse: String? = null,
        /** When set, reported as native timings after every successful generate call. */
        private val stats: lemon.translateserver.llm.GenerationStats? = null,
    ) : LlmEngine {
        val prompts = CopyOnWriteArrayList<GeneratePrompt>()
        private val calls = java.util.concurrent.atomic.AtomicInteger(0)

        override fun generate(
            prompt: GeneratePrompt,
            listener: TokenListener,
            onStats: (lemon.translateserver.llm.GenerationStats) -> Unit,
        ): String? {
            prompts.add(prompt)
            val index = calls.getAndIncrement()
            val pieces = responses.getOrNull(index) ?: emptyList()
            for (piece in pieces) {
                if (!listener.onToken(piece)) break
            }
            if (failure == null) stats?.let(onStats)
            return failure
        }

        override fun formatChat(messages: List<ChatMessage>, addAssistant: Boolean): String? {
            return chatResponse?.let { prefix ->
                prefix + "|" + messages.joinToString(";") { "${it.role}=${it.content}" } + "|assistant=$addAssistant"
            }
        }
    }

    private fun pieces(text: String): List<ByteArray> {
        // Split every character's UTF-8 bytes in half to exercise partial pieces.
        val bytes = text.toByteArray(Charsets.UTF_8)
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i < bytes.size) {
            val end = minOf(bytes.size, i + 2)
            out.add(bytes.copyOfRange(i, end))
            i = end
        }
        return out
    }

    private fun withServer(engine: LlmEngine, block: (port: Int) -> Unit) {
        var current: LlmEngine? = engine
        val server = OpenAiServer(port = 0, engineProvider = { current }, log = {})
        server.start()
        try {
            block(server.boundPort)
        } finally {
            server.stop()
        }
    }

    private val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()

    private fun post(port: Int, path: String, body: JSONObject): okhttp3.Response = client.newCall(
        Request.Builder()
            .url("http://127.0.0.1:$port$path")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build(),
    ).execute()

    private fun chatBody(messages: List<ChatMessage>, stream: Boolean, model: String = "plamo-0.8b"): JSONObject {
        val array = JSONArray()
        for (message in messages) array.put(JSONObject().put("role", message.role).put("content", message.content))
        return JSONObject().put("model", model).put("stream", stream).put("messages", array)
    }

    @Test fun streamingLemonRequestProducesLiveValidJsonArrayWithUtf8Intact() {
        val engine = FakeEngine(
            "plamo-0.8b", ModelKind.PLAMO,
            responses = listOf(pieces("  こんにちは、世界！ "), pieces("\"さようなら\"\n")),
        )
        withServer(engine) { port ->
            post(port, "/v1/chat/completions", chatBody(lemonMessages(listOf("おはよう", "またね")), stream = true)).use { response ->
                assertEquals(200, response.code)
                assertTrue(response.header("Content-Type")!!.startsWith("text/event-stream"))
                val deltas = ArrayList<String>()
                var sawDone = false
                val source = response.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ")
                    if (data == "[DONE]") { sawDone = true; break }
                    val root = JSONObject(data)
                    val choice = root.getJSONArray("choices").getJSONObject(0)
                    if (choice.isNull("finish_reason") && choice.getJSONObject("delta").has("content")) {
                        deltas.add(choice.getJSONObject("delta").getString("content"))
                    }
                }
                assertTrue(sawDone)
                val assembled = deltas.joinToString("")
                // The fake's second translation really contains quote marks;
                // they must be JSON-escaped, not dropped.
                assertEquals("[\"こんにちは、世界！\",\"\\\"さようなら\\\"\"]", assembled)
                assertEquals(listOf("こんにちは、世界！", "\"さようなら\""), JSONArray(assembled).let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                })
                assertTrue("expected several live deltas, got ${deltas.size}", deltas.size >= 4)
                assertFalse(assembled.contains('\uFFFD'))
            }
            assertEquals(2, engine.prompts.size)
            assertTrue(String(engine.prompts[0].prompt, Charsets.UTF_8).contains("おはよう"))
            assertTrue(String(engine.prompts[1].prompt, Charsets.UTF_8).contains("またね"))
        }
    }

    @Test fun nonStreamingLemonRequestReturnsTheSameJsonArray() {
        val engine = FakeEngine(
            "plamo-0.8b", ModelKind.PLAMO,
            responses = listOf(pieces(" Hello "), pieces("World")),
        )
        withServer(engine) { port ->
            post(port, "/v1/chat/completions", chatBody(lemonMessages(listOf("a", "b"), target = "English"), stream = false)).use { response ->
                assertEquals(200, response.code)
                val root = JSONObject(response.body!!.string())
                assertEquals("[\"Hello\",\"World\"]", root.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
            }
        }
    }

    @Test fun unsupportedLanguageIsA400BeforeAnyStreamStarts() {
        val engine = FakeEngine("plamo-0.8b", ModelKind.PLAMO, emptyList())
        withServer(engine) { port ->
            post(port, "/v1/chat/completions", chatBody(lemonMessages(listOf("a"), target = "Klingon"), stream = true)).use { response ->
                assertEquals(400, response.code)
                assertTrue(response.header("Content-Type")!!.contains("application/json"))
                assertTrue(response.body!!.string().contains("Klingon"))
            }
            post(port, "/v1/chat/completions", chatBody(lemonMessages(listOf("a"), target = "French"), stream = true)).use { response ->
                // The fake is PLaMo, so French is valid there. This checks the
                // separate Hy rule through buildPlans in the other test.
                assertEquals(200, response.code)
                response.body!!.string()
            }
        }
    }

    @Test fun hyTargetFrenchIsRejectedWith400() {
        val engine = FakeEngine("hy", ModelKind.HY_MT2_MANGA, listOf(pieces("x")))
        withServer(engine) { port ->
            post(
                port, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("a"), target = "French"), stream = true, model = "hy"),
            ).use { response ->
                assertEquals(400, response.code)
                assertTrue(response.body!!.string().contains("English only"))
            }
            assertTrue(engine.prompts.isEmpty())
        }
    }

    @Test fun plainRequestIsTranslatedAsPlainTextNotAJsonArray() {
        val engine = FakeEngine("plamo-0.8b", ModelKind.PLAMO, responses = listOf(pieces("  Hello there \n")))
        withServer(engine) { port ->
            post(port, "/chat/completions", chatBody(listOf(ChatMessage("user", "こんにちは")), stream = false)).use { response ->
                assertEquals(200, response.code)
                val content = JSONObject(response.body!!.string()).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content")
                assertEquals("Hello there", content)
            }
            val prompt = String(engine.prompts[0].prompt, Charsets.UTF_8)
            assertTrue(prompt.contains("<|plamo:val|>en"))
        }
    }

    @Test fun customModelPassesChatThroughAndStreamsRawText() {
        val engine = FakeEngine(
            "custom-abc", ModelKind.CUSTOM,
            responses = listOf(pieces("Rainbow 世界")),
            chatResponse = "TEMPLATE",
        )
        withServer(engine) { port ->
            val messages = listOf(ChatMessage("system", "sys"), ChatMessage("user", "hello"))
            post(port, "/v1/chat/completions", chatBody(messages, stream = true, model = "custom-abc")).use { response ->
                assertEquals(200, response.code)
                val content = StringBuilder()
                val source = response.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ")
                    if (data == "[DONE]") break
                    val choice = JSONObject(data).getJSONArray("choices").getJSONObject(0)
                    if (!choice.isNull("finish_reason") || !choice.getJSONObject("delta").has("content")) continue
                    content.append(choice.getJSONObject("delta").getString("content"))
                }
                assertEquals("Rainbow 世界", content.toString())
            }
            val prompt = engine.prompts[0]
            assertEquals("TEMPLATE|system=sys;user=hello|assistant=true", String(prompt.prompt, Charsets.UTF_8))
            assertFalse(prompt.addSpecial)
            assertTrue(prompt.parseSpecial)
            assertTrue(prompt.stopStrings.isEmpty())
        }
    }

    @Test fun streamingErrorBecomesAnErrorEventAndDone() {
        val engine = FakeEngine("plamo-0.8b", ModelKind.PLAMO, responses = listOf(pieces("partial")), failure = "boom")
        withServer(engine) { port ->
            post(port, "/v1/chat/completions", chatBody(lemonMessages(listOf("a")), stream = true)).use { response ->
                val text = response.body!!.string()
                assertTrue(text, text.contains("\"error\""))
                assertTrue(text, text.contains("boom"))
                assertTrue(text, text.endsWith("data: [DONE]\n\n"))
            }
        }
    }

    @Test fun modelMismatchFallsBackToTheLoadedModel() {
        val engine = FakeEngine(
            "plamo-0.8b", ModelKind.PLAMO,
            responses = listOf(pieces("First"), pieces("Second")),
        )
        val metrics = lemon.translateserver.server.ServerMetrics()
        val logs = CopyOnWriteArrayList<String>()
        val server = OpenAiServer(port = 0, engineProvider = { engine }, log = { logs.add(it) }, metrics = metrics)
        server.start()
        try {
            // A stale Lemon MTL model box (or any other mismatched name)
            // must still translate, using the loaded model.
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("おはよう")), stream = true, model = "hy-mt2-1.8b-manga-v5"),
            ).use { response ->
                assertEquals(200, response.code)
                assertTrue(response.header("Content-Type")!!.startsWith("text/event-stream"))
                val content = StringBuilder()
                val source = response.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ")
                    if (data == "[DONE]") break
                    val choice = JSONObject(data).getJSONArray("choices").getJSONObject(0)
                    if (!choice.isNull("finish_reason") || !choice.getJSONObject("delta").has("content")) continue
                    content.append(choice.getJSONObject("delta").getString("content"))
                }
                assertEquals("[\"First\"]", content.toString())
            }
            // A blank model (what an unset Lemon MTL field turns into) falls back too.
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("おはよう")), stream = false, model = ""),
            ).use { response ->
                assertEquals(200, response.code)
                val root = JSONObject(response.body!!.string())
                assertEquals("plamo-0.8b", root.getString("model"))
                assertEquals("[\"Second\"]", root.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"))
            }
            assertEquals(2, engine.prompts.size)
            assertTrue(logs.any { it.contains("model fallback: requested=hy-mt2-1.8b-manga-v5 loaded=plamo-0.8b") })
            assertTrue(logs.any { it.contains("model fallback: requested=(none) loaded=plamo-0.8b") })
            assertNull(metrics.live.value)
            assertEquals(2, metrics.session.value.requests)
            assertEquals(0, metrics.session.value.errors)
        } finally {
            server.stop()
        }
    }

    private class FakeBatchEngine(
        private val responses: List<List<ByteArray>>,
        private val failure: String? = null,
        private val stats: lemon.translateserver.llm.GenerationStats? =
            lemon.translateserver.llm.GenerationStats(12, 0.6, 30, 0.3),
        override val modelId: String = "hy-mt2-1.8b-manga-v5",
        override val kind: ModelKind = ModelKind.HY_MT2_MANGA,
    ) : LlmEngine {
        override val supportsBatch: Boolean = true
        val batchCalls = CopyOnWriteArrayList<List<GeneratePrompt>>()

        override fun generate(
            prompt: GeneratePrompt,
            listener: TokenListener,
            onStats: (lemon.translateserver.llm.GenerationStats) -> Unit,
        ): String? = "the serial path must not be used for a batched engine"

        override fun generateBatch(
            prompts: List<GeneratePrompt>,
            listener: lemon.translateserver.llm.BatchTokenListener,
            onStats: (lemon.translateserver.llm.GenerationStats) -> Unit,
        ): String? {
            batchCalls.add(prompts)
            for ((index, pieces) in responses.withIndex()) {
                if (index >= prompts.size) break
                listener.onSegmentStart(index)
                for (piece in pieces) {
                    if (!listener.onToken(index, piece)) return null
                }
                listener.onSegmentEnd(index)
            }
            if (failure != null) return failure
            stats?.let(onStats)
            return null
        }
    }

    @Test fun batchedPlamoPageUsesBatchPathAndStreamsJsonArray() {
        val engine = FakeBatchEngine(
            listOf(pieces("  おはようございます "), pieces("こんばんは")),
            modelId = "plamo-0.8b",
            kind = ModelKind.PLAMO,
        )
        val metrics = lemon.translateserver.server.ServerMetrics()
        val server = OpenAiServer(port = 0, engineProvider = { engine }, log = {}, metrics = metrics)
        server.start()
        try {
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(
                    lemonMessages(listOf("おはよう", "こんばんは"), "Japanese", "English"),
                    stream = true,
                    model = "plamo-0.8b",
                ),
            ).use { response ->
                assertEquals(200, response.code)
                assertTrue(response.header("Content-Type")!!.startsWith("text/event-stream"))
                val content = StringBuilder()
                val source = response.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ")
                    if (data == "[DONE]") break
                    val choice = JSONObject(data).getJSONArray("choices").getJSONObject(0)
                    if (!choice.isNull("finish_reason") || !choice.getJSONObject("delta").has("content")) continue
                    content.append(choice.getJSONObject("delta").getString("content"))
                }
                assertEquals("[\"おはようございます\",\"こんばんは\"]", content.toString())
            }
            assertEquals(1, engine.batchCalls.size)
            assertEquals(2, engine.batchCalls[0].size)
            for (prompt in engine.batchCalls[0]) {
                val text = String(prompt.prompt, Charsets.UTF_8)
                assertTrue(text.startsWith("<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>"))
                assertTrue(text.contains("<|plamo:key|>lang<|plamo:val|>en"))
                assertEquals("<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>",
                    String(prompt.sharedPrefix!!, Charsets.UTF_8))
                assertEquals(listOf("<|plamo:tag|>", "<|plamo:bos|>"), prompt.stopStrings)
                assertEquals(0f, prompt.sampler.temperature)
            }
            assertNull(metrics.live.value)
            val last = metrics.last.value!!
            assertEquals(2, last.segments)
            assertEquals(1, metrics.session.value.requests)
        } finally {
            server.stop()
        }
    }

    @Test fun batchedHyPageStreamsOneValidJsonArrayAndUsesOneBatchCall() {
        val engine = FakeBatchEngine(listOf(pieces("  こんにちは、世界！ "), pieces("\"さようなら\"\n")))
        val metrics = lemon.translateserver.server.ServerMetrics()
        val server = OpenAiServer(port = 0, engineProvider = { engine }, log = {}, metrics = metrics)
        server.start()
        try {
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("おはよう", "またね")), stream = true, model = engine.modelId),
            ).use { response ->
                assertEquals(200, response.code)
                assertTrue(response.header("Content-Type")!!.startsWith("text/event-stream"))
                val deltas = ArrayList<String>()
                var sawDone = false
                val source = response.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ")
                    if (data == "[DONE]") { sawDone = true; break }
                    val root = JSONObject(data)
                    val choice = root.getJSONArray("choices").getJSONObject(0)
                    if (choice.isNull("finish_reason") && choice.getJSONObject("delta").has("content")) {
                        deltas.add(choice.getJSONObject("delta").getString("content"))
                    }
                }
                assertTrue(sawDone)
                assertEquals("[\"こんにちは、世界！\",\"\\\"さようなら\\\"\"]", deltas.joinToString(""))
                assertTrue("expected live chunks, got ${deltas.size}", deltas.size >= 4)
            }
            assertEquals("one batch call for the whole page", 1, engine.batchCalls.size)
            assertEquals(2, engine.batchCalls[0].size)
            val prefix = engine.batchCalls[0][0].sharedPrefix
            assertNotNull(prefix)
            assertTrue(engine.batchCalls[0][1].sharedPrefix!!.contentEquals(prefix!!))
            // Final figures come from the engine's native timings: 12 tokens /
            // 0.6 s, 30 prompt tokens / 0.3 s; the live indicator is cleared.
            assertNull(metrics.live.value)
            val last = metrics.last.value!!
            assertEquals(12L, last.generatedTokens)
            assertEquals(2, last.segments)
            assertEquals(20.0, last.tokensPerSecond, 1e-9)
            assertEquals(100.0, last.prefillTokensPerSecond, 1e-9)
            assertEquals(1, metrics.session.value.requests)
        } finally {
            server.stop()
        }
    }

    @Test fun batchedHyPlainRequestStreamsPlainTextWithoutJsonWrapper() {
        val engine = FakeBatchEngine(listOf(pieces("  Hello there \n")))
        val metrics = lemon.translateserver.server.ServerMetrics()
        val server = OpenAiServer(port = 0, engineProvider = { engine }, log = {}, metrics = metrics)
        server.start()
        try {
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(listOf(ChatMessage("user", "こんにちは")), stream = true, model = engine.modelId),
            ).use { response ->
                assertEquals(200, response.code)
                val content = StringBuilder()
                val source = response.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.removePrefix("data: ")
                    if (data == "[DONE]") break
                    val choice = JSONObject(data).getJSONArray("choices").getJSONObject(0)
                    if (!choice.isNull("finish_reason") || !choice.getJSONObject("delta").has("content")) continue
                    content.append(choice.getJSONObject("delta").getString("content"))
                }
                assertEquals("Hello there", content.toString())
            }
            assertEquals(1, engine.batchCalls.size)
            assertEquals(1, engine.batchCalls[0].size)
        } finally {
            server.stop()
        }
    }

    @Test fun modelMatchIgnoresCaseAndOuterSpaces() {
        val engine = FakeEngine("plamo-0.8b", ModelKind.PLAMO, responses = listOf(pieces("Hello")))
        withServer(engine) { port ->
            post(
                port, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("こんにちは")), stream = false, model = "  PLaMO-0.8B  "),
            ).use { response ->
                assertEquals(200, response.code)
                assertTrue(response.body!!.string().contains("Hello"))
            }
        }
    }

    @Test fun metricsReportNativeTokensTimingsAndSessionTotals() {
        val native = lemon.translateserver.llm.GenerationStats(
            generatedTokens = 2,
            decodeSeconds = 0.5,
            promptTokens = 10,
            prefillSeconds = 0.1,
        )
        val engine = FakeEngine(
            "plamo-0.8b", ModelKind.PLAMO,
            responses = listOf(pieces("Hello"), pieces("World")),
            stats = native,
        )
        val metrics = lemon.translateserver.server.ServerMetrics()
        val server = OpenAiServer(port = 0, engineProvider = { engine }, log = {}, metrics = metrics)
        server.start()
        try {
            assertEquals(0, metrics.session.value.requests)
            assertNull(metrics.last.value)
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("a", "b"), target = "English"), stream = false),
            ).use { response ->
                assertEquals(200, response.code)
                response.body!!.string()
            }
            assertNull("live indicator clears when the request ends", metrics.live.value)
            val last = metrics.last.value!!
            assertEquals(2, last.segments)
            assertEquals(4L, last.generatedTokens)
            assertEquals(1.0, last.decodeSeconds, 1e-9)
            assertEquals(4.0, last.tokensPerSecond, 1e-9)
            assertEquals(20L, last.promptTokens)
            assertEquals(0.2, last.prefillSeconds, 1e-9)
            assertEquals(100.0, last.prefillTokensPerSecond, 1e-9)
            assertTrue("totalMs should be a real duration", last.totalMs >= 0L)

            val session = metrics.session.value
            assertEquals(1, session.requests)
            assertEquals(0, session.errors)
            assertEquals(0, session.cancelled)
            assertEquals(2, session.segments)
            assertEquals(4L, session.generatedTokens)
            assertEquals(4.0, session.tokensPerSecond, 1e-9)
            assertEquals(100.0, session.prefillTokensPerSecond, 1e-9)

            // A second successful request accumulates in the session and
            // replaces the last-request card.
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("c", "d")), stream = true),
            ).use { response ->
                assertEquals(200, response.code)
                response.body!!.string()
            }
            assertEquals(2, metrics.session.value.requests)
            assertEquals(8L, metrics.session.value.generatedTokens)
            // 8 tokens over 2.0 decode seconds: the time-weighted average stays 4.0.
            assertEquals(4.0, metrics.session.value.tokensPerSecond, 1e-9)
            assertEquals(4L, metrics.last.value!!.generatedTokens)
        } finally {
            server.stop()
        }
    }

    @Test fun failedStreamingRequestBumpsSessionErrorsButKeepsLast() {
        val native = lemon.translateserver.llm.GenerationStats(3, 0.3, 5, 0.05)
        val engine = FakeEngine(
            "plamo-0.8b", ModelKind.PLAMO,
            responses = listOf(pieces("Good")),
            stats = native,
        )
        val metrics = lemon.translateserver.server.ServerMetrics()
        var active: LlmEngine = engine
        val server = OpenAiServer(port = 0, engineProvider = { active }, log = {}, metrics = metrics)
        server.start()
        try {
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("a")), stream = false),
            ).use { it.body!!.string() }
            assertNotNull(metrics.last.value)
            val failing = FakeEngine("plamo-0.8b", ModelKind.PLAMO, emptyList(), failure = "boom")
            // Point the same server at an engine that fails.
            active = failing
            post(
                server.boundPort, "/v1/chat/completions",
                chatBody(lemonMessages(listOf("a")), stream = true),
            ).use { response -> response.body!!.string() }
            assertNull(metrics.live.value)
            assertEquals(1, metrics.session.value.requests)
            assertEquals(1, metrics.session.value.errors)
            assertNotNull("last successful request stays on screen after a failure", metrics.last.value)
            assertEquals(3L, metrics.last.value!!.generatedTokens)
        } finally {
            server.stop()
        }
    }

    @Test fun modelsAndHealthEndpointsDescribeTheLoadedModel() {
        val engine = FakeEngine("plamo-2b", ModelKind.PLAMO, emptyList())
        withServer(engine) { port ->
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/v1/models").build()).execute().use { response ->
                assertEquals(200, response.code)
                val data = JSONObject(response.body!!.string()).getJSONArray("data")
                assertEquals("plamo-2b", data.getJSONObject(0).getString("id"))
            }
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/health").build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("plamo-2b", JSONObject(response.body!!.string()).getString("model"))
            }
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/nope").build()).execute().use { response ->
                assertEquals(404, response.code)
                assertNotNull(response.body)
                response.body!!.string()
            }
        }
    }
}
