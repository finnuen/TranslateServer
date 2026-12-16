package lemon.translateserver.server

import lemon.translateserver.llm.BatchTokenListener
import lemon.translateserver.llm.ChatMessage
import lemon.translateserver.llm.GeneratePrompt
import lemon.translateserver.llm.LlmEngine
import lemon.translateserver.llm.ModelKind
import lemon.translateserver.llm.ModelPrompt
import lemon.translateserver.llm.PlainTextStreamer
import lemon.translateserver.llm.SegmentJsonStreamer
import lemon.translateserver.llm.SegmentPlan
import lemon.translateserver.llm.TokenListener
import lemon.translateserver.util.Utf8StreamDecoder
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A small OpenAI-compatible HTTP server backed by a local [LlmEngine].
 *
 * It exists for Lemon MTL's "Local endpoint" (base URL http://host:port/v1):
 * POST /v1/chat/completions, GET /v1/models and GET /health. Both the /v1
 * and the un-slashed paths are accepted, so forgetting /v1 in the base URL
 * still works.
 *
 * Lemon MTL sends one page as a system message plus a numbered "Segments:"
 * block and expects a JSON array of translations back. The built-in models
 * (Hy-MT2 Manga, PLaMo 3 Translate) are translation models, not chat models:
 * each segment is translated with its own prompt and the JSON array is
 * assembled while tokens arrive. A custom GGUF is treated as an ordinary chat
 * model and its reply is passed through unchanged.
 */
class OpenAiServer(
    private val port: Int,
    private val engineProvider: () -> LlmEngine?,
    private val log: (String) -> Unit = {},
    private val host: String = "0.0.0.0",
    /** Speed figures; the service passes App.metrics so its UI and notification can read them. */
    val metrics: ServerMetrics = ServerMetrics(),
) {
    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null

    /** The port actually bound; useful when [port] is 0 in tests. */
    val boundPort: Int get() = serverSocket?.localPort ?: port

    fun start() {
        check(!running) { "Server is already running" }
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(host, port))
        serverSocket = socket
        metrics.reset()
        running = true
        val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "openai-http-${threadCounter.incrementAndGet()}").apply { isDaemon = true }
        }
        workers = pool
        acceptThread = Thread({ acceptLoop(socket, pool) }, "openai-accept").apply {
            isDaemon = true
            start()
        }
        log("server listening on $host:${socket.localPort}")
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers?.shutdownNow()
        workers = null
        log("server stopped")
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (error: IOException) {
                if (running) log("accept failed: ${error.message}")
                continue
            }
            try {
                pool.execute { serve(client) }
            } catch (_: RuntimeException) {
                runCatching { client.close() }
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            handle(socket, input, output)
            output.flush()
        } catch (error: Exception) {
            if (running) log("connection error: ${error.javaClass.simpleName}: ${error.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handle(socket: Socket, input: BufferedInputStream, output: BufferedOutputStream) {
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            sendJson(output, 400, errorJson("Malformed HTTP request."))
            return
        }
        val method = parts[0].uppercase(Locale.ROOT)
        val target = parts[1]
        val path = target.substringBefore('?').trimEnd('/').ifEmpty { "/" }

        var contentLength = 0
        var chunked = false
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            when (name) {
                "content-length" -> contentLength = value.toIntOrNull() ?: 0
                "transfer-encoding" -> chunked = value.contains("chunked", ignoreCase = true)
            }
        }

        if (method == "OPTIONS") {
            writeStatus(output, 204, "No Content", emptyList(), 0)
            return
        }

        val isChat = path == "/v1/chat/completions" || path == "/chat/completions"
        val isModels = path == "/v1/models" || path == "/models"
        val isHealth = path == "/health" || path == "/v1/health"
        val isRoot = path == "/"

        try {
            if (method == "GET" && isHealth) {
                sendJson(output, 200, healthJson())
                return
            }
            if (method == "GET" && isRoot) {
                sendJson(output, 200, infoJson())
                return
            }
            if (method == "GET" && isModels) {
                sendJson(output, 200, modelsJson())
                return
            }
            if (method == "POST" && isChat) {
                if (contentLength > MAX_BODY_BYTES) throw HttpException(413, "Request body is too large.")
                val body = if (chunked) readChunked(input) else readExactly(input, contentLength)
                if (body.size > MAX_BODY_BYTES) throw HttpException(413, "Request body is too large.")
                handleChat(output, body)
                return
            }
            if (isChat || isModels || isHealth) {
                throw HttpException(405, "Method $method is not allowed on $path.")
            }
            throw HttpException(404, "Not found: $path")
        } catch (error: HttpException) {
            if (socket.isClosed) return
            try {
                sendJson(output, error.status, errorJson(error.message ?: "Request failed.", error.code))
            } catch (_: IOException) {
                // The client left before the error could be delivered.
            }
        } catch (error: Exception) {
            if (running) log("request failed: ${error.javaClass.simpleName}: ${error.message}")
            runCatching { sendJson(output, 500, errorJson("Internal error: ${error.message ?: "unknown"}")) }
        }
    }

    private fun handleChat(output: BufferedOutputStream, body: ByteArray) {
        val started = System.currentTimeMillis()
        val engine = engineProvider() ?: throw HttpException(503, "No model is loaded.")
        val root = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            throw HttpException(400, "The request body is not valid JSON.")
        }

        // Lemon MTL keeps the model chosen in its provider settings, so after
        // switching models here its next request may still name the old one.
        // Instead of failing the page, requests naming another model fall back
        // to the model that is actually loaded; the response reports the
        // loaded id. Checked before any stats or SSE headers.
        resolveModel(root, engine)

        val messages = parseMessages(root)
        val stream = root.optBoolean("stream", false)
        val requestedMax = when {
            root.has("max_tokens") && !root.isNull("max_tokens") -> root.optInt("max_tokens")
            root.has("max_completion_tokens") && !root.isNull("max_completion_tokens") ->
                root.optInt("max_completion_tokens")
            else -> null
        }
        val requestedTemperature = if (root.has("temperature") && !root.isNull("temperature")) {
            root.optDouble("temperature", 0.2).toFloat()
        } else null

        if (engine.kind == ModelKind.CUSTOM) {
            handleCustom(engine, messages, requestedMax, requestedTemperature, stream, output, started)
            return
        }

        val job = try {
            ModelPrompt.parseJob(messages)
        } catch (error: IllegalArgumentException) {
            throw HttpException(400, error.message ?: "Invalid messages.")
        }
        val plans = try {
            ModelPrompt.buildPlans(engine, job, requestedMax)
        } catch (error: IllegalArgumentException) {
            throw HttpException(400, error.message ?: "Unsupported translation request.")
        }

        // Hy-MT2 and PLaMo prefill the page's segments together and decode them
        // in parallel; live speed is then the overall rate, not one segment's.
        val useBatch = engine.supportsBatch
        val tracker = metrics.requestStarted(plans.size, resetRatePerSegment = !useBatch)
        if (stream) {
            val id = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val created = System.currentTimeMillis() / 1000
            writeSseHeaders(output)
            val sink = Sink { piece ->
                writeSseContent(output, id, created, engine.modelId, piece)
                true
            }
            val failure = if (useBatch) {
                produceSegmentsBatch(engine, plans, job.isBatch, sink, tracker)
            } else {
                produceSegments(engine, plans, job.isBatch, sink, tracker)
            }
            if (sink.clientGone) {
                tracker.finish(cancelled = true)
                log("chat stream cancelled by client (${job.segments.size} segments)")
                return
            }
            if (failure != null) {
                tracker.finish(failed = true)
                runCatching { writeSseError(output, failure) }
            } else {
                tracker.finish()
                runCatching {
                    writeSseFinish(output, id, created, engine.modelId)
                    writeSseDone(output)
                }
            }
            log(
                "chat stream ${if (failure == null) "ok" else "error"} model=${engine.modelId} " +
                    "segments=${job.segments.size} ${job.sourceLanguage ?: "?"}->${job.targetLanguage ?: "?"} " +
                    "ms=${System.currentTimeMillis() - started}" + (failure?.let { " error=$it" } ?: ""),
            )
        } else {
            val builder = StringBuilder()
            val sink = Sink { piece -> builder.append(piece); true }
            val failure = if (useBatch) {
                produceSegmentsBatch(engine, plans, job.isBatch, sink, tracker)
            } else {
                produceSegments(engine, plans, job.isBatch, sink, tracker)
            }
            if (failure != null) {
                tracker.finish(failed = true)
                log("chat error model=${engine.modelId}: $failure")
                throw HttpException(500, failure)
            }
            tracker.finish()
            sendJson(output, 200, completionJson(engine.modelId, builder.toString()))
            log(
                "chat ok model=${engine.modelId} segments=${job.segments.size} " +
                    "ms=${System.currentTimeMillis() - started}",
            )
        }
    }

    private fun handleCustom(
        engine: LlmEngine,
        messages: List<ChatMessage>,
        requestedMax: Int?,
        requestedTemperature: Float?,
        stream: Boolean,
        output: BufferedOutputStream,
        started: Long,
    ) {
        val formatted = engine.formatChat(messages, true) ?: ModelPrompt.chatMlFallback(messages)
        val prompt = GeneratePrompt(
            prompt = formatted.toByteArray(Charsets.UTF_8),
            maxTokens = (requestedMax ?: ModelPrompt.DEFAULT_CUSTOM_TOKENS).coerceIn(16, 4096),
            sampler = ModelPrompt.samplerForCustom(requestedTemperature),
            stopStrings = emptyList(),
            // A template that starts with its own special token (chatml, llama3)
            // would get a second BOS if llama.cpp added one; parse_special alone
            // encodes every special token the template wrote.
            addSpecial = false,
            parseSpecial = true,
        )

        val tracker = metrics.requestStarted(1)
        if (stream) {
            val id = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val created = System.currentTimeMillis() / 1000
            writeSseHeaders(output)
            val sink = Sink { piece ->
                writeSseContent(output, id, created, engine.modelId, piece)
                true
            }
            val failure = generatePlain(engine, listOf(prompt), sink, tracker, trim = false)
            if (sink.clientGone) {
                tracker.finish(cancelled = true)
                log("custom chat stream cancelled by client")
                return
            }
            if (failure != null) {
                tracker.finish(failed = true)
                runCatching { writeSseError(output, failure) }
            } else {
                tracker.finish()
                runCatching {
                    writeSseFinish(output, id, created, engine.modelId)
                    writeSseDone(output)
                }
            }
            log("custom chat stream ${if (failure == null) "ok" else "error"} model=${engine.modelId} " +
                "ms=${System.currentTimeMillis() - started}" + (failure?.let { " error=$it" } ?: ""))
        } else {
            val builder = StringBuilder()
            val sink = Sink { piece -> builder.append(piece); true }
            val failure = generatePlain(engine, listOf(prompt), sink, tracker, trim = false)
            if (failure != null) {
                tracker.finish(failed = true)
                log("custom chat error model=${engine.modelId}: $failure")
                throw HttpException(500, failure)
            }
            tracker.finish()
            sendJson(output, 200, completionJson(engine.modelId, builder.toString()))
            log("custom chat ok model=${engine.modelId} ms=${System.currentTimeMillis() - started}")
        }
    }

    private class Sink(val emit: (String) -> Boolean) {
        var clientGone: Boolean = false

        fun send(piece: String): Boolean {
            if (clientGone) return false
            if (piece.isEmpty()) return true
            val kept = try {
                emit(piece)
            } catch (_: IOException) {
                false
            }
            if (!kept) clientGone = true
            return kept
        }
    }

    /**
     * Batched counterpart of [produceSegments] for engines that translate the
     * page's segments in parallel. The engine calls [BatchTokenListener] in
     * strict segment order: start(i), tokens, end(i), so the same JSON-array
     * or plain-text streamer sees one segment at a time. Returns an error
     * message, or null on success/cancellation (check sink.clientGone).
     */
    private fun produceSegmentsBatch(
        engine: LlmEngine,
        plans: List<SegmentPlan>,
        jsonArray: Boolean,
        sink: Sink,
        tracker: RequestTracker,
    ): String? {
        tracker.start()
        if (jsonArray) {
            val streamer = SegmentJsonStreamer { sink.send(it) }
            if (!streamer.start()) return null
            val decoders = Array(plans.size) { Utf8StreamDecoder() }
            var stopped = false
            val failure = engine.generateBatch(
                plans.map { it.prompt },
                object : BatchTokenListener {
                    override fun onSegmentStart(segment: Int) {
                        if (stopped) return
                        tracker.segmentStarted(segment)
                        decoders[segment] = Utf8StreamDecoder()
                        if (!streamer.beginSegment()) stopped = true
                    }

                    override fun onToken(segment: Int, piece: ByteArray): Boolean {
                        if (stopped) return false
                        tracker.onToken()
                        val text = decoders[segment].feed(piece)
                        if (text.isEmpty()) return true
                        if (!streamer.feed(text)) {
                            stopped = true
                            return false
                        }
                        return true
                    }

                    override fun onSegmentEnd(segment: Int) {
                        if (stopped) return
                        val tail = decoders[segment].finish()
                        if (tail.isNotEmpty() && !streamer.feed(tail)) {
                            stopped = true
                            return
                        }
                        if (!streamer.endSegment()) stopped = true
                    }
                },
                onStats = { stats -> tracker.onStats(stats) },
            )
            if (failure != null) return failure
            if (stopped || sink.clientGone) {
                sink.clientGone = true
                return null
            }
            if (!streamer.finish()) {
                sink.clientGone = true
                return null
            }
            return null
        }

        // Plain request (one segment, no JSON wrapper).
        val streamer = PlainTextStreamer { sink.send(it) }
        val decoder = Utf8StreamDecoder()
        val failure = engine.generateBatch(
            plans.map { it.prompt },
            object : BatchTokenListener {
                override fun onToken(segment: Int, piece: ByteArray): Boolean {
                    tracker.onToken()
                    val text = decoder.feed(piece)
                    if (text.isEmpty()) return true
                    return streamer.feed(text)
                }

                override fun onSegmentEnd(segment: Int) {
                    val tail = decoder.finish()
                    if (tail.isNotEmpty()) streamer.feed(tail)
                }
            },
            onStats = { stats -> tracker.onStats(stats) },
        )
        if (failure != null) return failure
        if (sink.clientGone) return null
        return null
    }

    /**
     * Runs one built-in generation per segment, feeding either the JSON-array
     * streamer (Lemon MTL batch) or the plain-text streamer. Returns an error
     * message, or null on success or client cancellation (check sink.clientGone).
     */
    private fun produceSegments(
        engine: LlmEngine,
        plans: List<SegmentPlan>,
        jsonArray: Boolean,
        sink: Sink,
        tracker: RequestTracker,
    ): String? {
        tracker.start()
        if (jsonArray) {
            val streamer = SegmentJsonStreamer { sink.send(it) }
            if (!streamer.start()) return null
            for ((index, plan) in plans.withIndex()) {
                if (!streamer.beginSegment()) return null
                tracker.segmentStarted(index)
                val failure = generateInto(engine, plan.prompt, sink, tracker) { text -> streamer.feed(text) }
                if (failure != null) return failure
                if (sink.clientGone) return null
                tracker.segmentFinished(index)
                if (!streamer.endSegment()) return null
            }
            streamer.finish()
            return null
        }
        val streamer = PlainTextStreamer { sink.send(it) }
        for ((index, plan) in plans.withIndex()) {
            tracker.segmentStarted(index)
            val failure = generateInto(engine, plan.prompt, sink, tracker) { text -> streamer.feed(text) }
            if (failure != null) return failure
            if (sink.clientGone) return null
            tracker.segmentFinished(index)
        }
        return null
    }

    private fun generateInto(
        engine: LlmEngine,
        prompt: GeneratePrompt,
        sink: Sink,
        tracker: RequestTracker?,
        onText: (String) -> Boolean,
    ): String? {
        val decoder = Utf8StreamDecoder()
        var stoppedBySink = false
        var failure: String? = null
        try {
            failure = engine.generate(
                prompt,
                object : TokenListener {
                    override fun onToken(piece: ByteArray): Boolean {
                        // Count the raw token before UTF-8 decoding: a piece
                        // that only completes a character is still a token.
                        tracker?.onToken()
                        val text = decoder.feed(piece)
                        if (text.isEmpty()) return true
                        val keep = onText(text)
                        if (!keep) stoppedBySink = true
                        return keep
                    }
                },
                onStats = { stats -> tracker?.onStats(stats) },
            )
        } catch (error: Exception) {
            failure = error.message ?: error.javaClass.simpleName
        }
        if (failure != null) return failure
        if (sink.clientGone || stoppedBySink) return null
        val tail = decoder.finish()
        if (tail.isNotEmpty()) onText(tail)
        return null
    }

    private fun generatePlain(
        engine: LlmEngine,
        prompts: List<GeneratePrompt>,
        sink: Sink,
        tracker: RequestTracker,
        trim: Boolean,
    ): String? {
        tracker.start()
        for ((index, prompt) in prompts.withIndex()) {
            val streamer = if (trim) PlainTextStreamer { sink.send(it) } else null
            tracker.segmentStarted(index)
            val failure = generateInto(engine, prompt, sink, tracker) { text ->
                if (streamer != null) streamer.feed(text) else sink.send(text)
            }
            if (failure != null) return failure
            if (sink.clientGone) return null
            tracker.segmentFinished(index)
        }
        return null
    }

    /**
     * Requests that name a different model (a stale Lemon MTL selection, an
     * empty model field, or a typo) use the loaded model instead of failing.
     * The comparison ignores surrounding spaces and ASCII case.
     */
    private fun resolveModel(root: JSONObject, engine: LlmEngine) {
        val requested = root.optString("model", "").trim()
        if (requested.equals(engine.modelId, ignoreCase = true)) return
        val asked = requested.ifEmpty { "(none)" }.take(48)
        log("model fallback: requested=$asked loaded=${engine.modelId}; using loaded model")
    }

    private fun parseMessages(root: JSONObject): List<ChatMessage> {
        val array = root.optJSONArray("messages")
            ?: throw HttpException(400, "The request has no messages array.")
        if (array.length() == 0) throw HttpException(400, "The messages array is empty.")
        val messages = ArrayList<ChatMessage>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val role = item.optString("role", "user").ifBlank { "user" }
            val content = when (val value = item.opt("content")) {
                is String -> value
                is JSONArray -> buildString {
                    for (j in 0 until value.length()) {
                        val part = value.optJSONObject(j)
                        if (part != null && part.optString("type") == "text") append(part.optString("text"))
                    }
                }
                is JSONObject -> value.optString("text", value.optString("content"))
                else -> ""
            }
            messages.add(ChatMessage(role, content))
        }
        return messages
    }

    // ---- JSON bodies -------------------------------------------------------

    private fun healthJson(): JSONObject = JSONObject()
        .put("status", "ok")
        .put("model", engineProvider()?.modelId ?: "none")

    private fun infoJson(): JSONObject = JSONObject()
        .put("name", "TranslateServer")
        .put("model", engineProvider()?.modelId ?: "none")
        .put("endpoints", JSONArray().put("/v1/chat/completions").put("/v1/models").put("/health"))

    private fun modelsJson(): JSONObject {
        val modelId = engineProvider()?.modelId ?: "none"
        val data = JSONArray().put(
            JSONObject()
                .put("id", modelId)
                .put("object", "model")
                .put("created", 0)
                .put("owned_by", "local"),
        )
        return JSONObject().put("object", "list").put("data", data)
    }

    private fun completionJson(model: String, content: String): JSONObject {
        val message = JSONObject().put("role", "assistant").put("content", content)
        val choice = JSONObject()
            .put("index", 0)
            .put("message", message)
            .put("finish_reason", "stop")
        return JSONObject()
            .put("id", "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(24)}")
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
    }

    private fun errorJson(message: String, code: String? = null): JSONObject {
        val error = JSONObject().put("message", message).put("type", "invalid_request_error")
        if (code != null) error.put("code", code)
        return JSONObject().put("error", error)
    }

    // ---- HTTP I/O ----------------------------------------------------------

    private fun writeStatus(
        output: BufferedOutputStream,
        status: Int,
        reason: String,
        headers: List<Pair<String, String>>,
        contentLength: Long?,
    ) {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        for ((name, value) in headers) head.append(name).append(": ").append(value).append("\r\n")
        if (contentLength != null) head.append("Content-Length: ").append(contentLength).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun sendJson(output: BufferedOutputStream, status: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        writeStatus(
            output,
            status,
            reasonOf(status),
            listOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Allow-Headers" to "Content-Type, Authorization",
                "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
            ),
            bytes.size.toLong(),
        )
        output.write(bytes)
        output.flush()
    }

    private fun writeSseHeaders(output: BufferedOutputStream) {
        writeStatus(
            output,
            200,
            "OK",
            listOf(
                "Content-Type" to "text/event-stream; charset=utf-8",
                "Cache-Control" to "no-cache",
                "X-Accel-Buffering" to "no",
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Allow-Headers" to "Content-Type, Authorization",
            ),
            null,
        )
    }

    private fun writeSseEvent(output: BufferedOutputStream, json: JSONObject) {
        output.write("data: ".toByteArray(Charsets.UTF_8))
        output.write(json.toString().toByteArray(Charsets.UTF_8))
        output.write("\n\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeSseContent(output: BufferedOutputStream, id: String, created: Long, model: String, piece: String) {
        val choice = JSONObject()
            .put("index", 0)
            .put("delta", JSONObject().put("content", piece))
            .put("finish_reason", JSONObject.NULL)
        val chunk = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
        writeSseEvent(output, chunk)
    }

    private fun writeSseFinish(output: BufferedOutputStream, id: String, created: Long, model: String) {
        val choice = JSONObject()
            .put("index", 0)
            .put("delta", JSONObject())
            .put("finish_reason", "stop")
        val chunk = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
        writeSseEvent(output, chunk)
    }

    private fun writeSseError(output: BufferedOutputStream, message: String) {
        writeSseEvent(output, errorJson(message))
        writeSseDone(output)
    }

    private fun writeSseDone(output: BufferedOutputStream) {
        output.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (bytes.size() == 0) null else bytes.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) break
            bytes.write(b)
            if (bytes.size() > 64 * 1024) throw HttpException(431, "HTTP header line is too long.")
        }
        var text = bytes.toString(Charsets.ISO_8859_1.name())
        if (text.endsWith("\r")) text = text.dropLast(1)
        return text
    }

    private fun readExactly(input: BufferedInputStream, length: Int): ByteArray {
        if (length < 0) throw HttpException(400, "Invalid Content-Length.")
        val out = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(out, read, length - read)
            if (n < 0) throw EOFException("The request body ended after $read of $length bytes.")
            read += n
        }
        return out
    }

    private fun readChunked(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: throw EOFException("Chunked body ended early.")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw HttpException(400, "Malformed chunked request body.")
            if (size == 0) {
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (out.size() + size > MAX_BODY_BYTES) throw HttpException(413, "Request body is too large.")
            out.write(readExactly(input, size))
            readLine(input) // The CRLF that ends the chunk.
        }
        return out.toByteArray()
    }

    private fun reasonOf(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private class HttpException(val status: Int, message: String, val code: String? = null) : RuntimeException(message)

    private companion object {
        const val MAX_BODY_BYTES = 8 * 1024 * 1024
        val threadCounter = AtomicInteger()
    }
}
