package lemon.translateserver.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lemon.translateserver.llm.GenerationStats

/** A request that is generating right now, for the live indicator. */
data class LiveTranslation(
    /** Segments finished so far. */
    val segmentsDone: Int,
    val segmentsTotal: Int,
    val generatedTokens: Long,
    /** Decode speed of the segment in progress (not dragged down by prefill). */
    val tokensPerSecond: Double,
    /** Time since this segment's first token; 0 before it arrives. */
    val generationMs: Long,
) {
    /** 1-based number of the segment being generated, clamped to the total. */
    val currentSegment: Int get() = (segmentsDone + 1).coerceAtMost(segmentsTotal.coerceAtLeast(1))
}

/**
 * The last request that finished successfully. Token speed comes from the
 * native decode loop (generation time only, without prompt prefill); totalMs is
 * the wall-clock time the HTTP handler spent on the request.
 */
data class LastTranslation(
    val finishedAtMs: Long,
    val totalMs: Long,
    val segments: Int,
    val generatedTokens: Long,
    val decodeSeconds: Double,
    val tokensPerSecond: Double,
    val promptTokens: Long,
    val prefillSeconds: Double,
    val prefillTokensPerSecond: Double,
)

/** Totals since the server was started. Averages are weighted by time. */
data class SessionTotals(
    val startedAtMs: Long = 0L,
    val requests: Int = 0,
    val errors: Int = 0,
    val cancelled: Int = 0,
    val segments: Int = 0,
    val generatedTokens: Long = 0L,
    val decodeSeconds: Double = 0.0,
    val promptTokens: Long = 0L,
    val prefillSeconds: Double = 0.0,
) {
    val tokensPerSecond: Double
        get() = if (decodeSeconds > 1e-9) generatedTokens / decodeSeconds else 0.0
    val prefillTokensPerSecond: Double
        get() = if (prefillSeconds > 1e-9) promptTokens / prefillSeconds else 0.0
}

/**
 * Speed figures for the server. Pure Kotlin (no Android imports) so the HTTP
 * server and its tests run on the JVM; the app, the notification and the tests
 * all read these three StateFlows.
 */
class ServerMetrics {
    private val _live = MutableStateFlow<LiveTranslation?>(null)
    val live: StateFlow<LiveTranslation?> = _live

    private val _last = MutableStateFlow<LastTranslation?>(null)
    val last: StateFlow<LastTranslation?> = _last

    private val _session = MutableStateFlow(SessionTotals())
    val session: StateFlow<SessionTotals> = _session

    /** Starts a fresh session. Called when a server begins listening. */
    @Synchronized
    fun reset(startedAtMs: Long = System.currentTimeMillis()) {
        _live.value = null
        _last.value = null
        _session.value = SessionTotals(startedAtMs = startedAtMs)
    }

    /**
     * [resetRatePerSegment] is true for serial segment generation (live speed
     * is the current segment's decode rate). Batched generation passes false:
     * several segments generate at once and are emitted in order, so live
     * speed is the overall rate since the first token.
     */
    fun requestStarted(segmentsTotal: Int, resetRatePerSegment: Boolean = true): RequestTracker =
        RequestTracker(this, segmentsTotal.coerceAtLeast(1), resetRatePerSegment)

    @Synchronized
    internal fun publishLive(live: LiveTranslation?) {
        _live.value = live
    }

    @Synchronized
    internal fun publishSuccess(last: LastTranslation) {
        _live.value = null
        _last.value = last
        val total = _session.value
        _session.value = total.copy(
            requests = total.requests + 1,
            segments = total.segments + last.segments,
            generatedTokens = total.generatedTokens + last.generatedTokens,
            decodeSeconds = total.decodeSeconds + last.decodeSeconds,
            promptTokens = total.promptTokens + last.promptTokens,
            prefillSeconds = total.prefillSeconds + last.prefillSeconds,
        )
    }

    @Synchronized
    internal fun publishUnfinished(cancelled: Boolean) {
        _live.value = null
        val total = _session.value
        _session.value = if (cancelled) {
            total.copy(cancelled = total.cancelled + 1)
        } else {
            total.copy(errors = total.errors + 1)
        }
    }
}

/**
 * Follows one chat request through the HTTP handler. One tracker belongs to
 * one request thread; [ServerMetrics] guards the published StateFlows.
 *
 * Live speed is the current segment's decode speed: from its first emitted
 * token, after N tokens and t seconds, the rate is (N - 1) / t. It resets when
 * the next segment starts, so prompt prefill between segments never drags the
 * live number down and the jump from live speed to the final speed is small.
 * Final figures prefer the native engine's numbers passed to [onStats].
 */
class RequestTracker internal constructor(
    private val metrics: ServerMetrics,
    val segmentsTotal: Int,
    private val resetRatePerSegment: Boolean = true,
) {
    private val startedNanos = System.nanoTime()
    private var firstTokenNanos = 0L
    private var liveTokens = 0L
    private var segmentFirstTokenNanos = 0L
    private var segmentTokens = 0L
    private var completedSegments = 0
    private var lastLiveEmitNanos = 0L
    private var finished = false

    private var sawNativeStats = false
    private var nativeTokens = 0L
    private var nativePromptTokens = 0L
    private var nativeDecodeNanos = 0L
    private var nativePrefillNanos = 0L

    /** Marks the request as generating (before the first segment starts). */
    fun start() {
        if (finished) return
        completedSegments = 0
        segmentTokens = 0
        segmentFirstTokenNanos = 0L
        publishLive(force = true)
    }

    /** A segment's prompt is about to be sent to the engine. [index] is 0-based. */
    fun segmentStarted(index: Int) {
        if (finished) return
        completedSegments = index.coerceIn(0, segmentsTotal)
        if (resetRatePerSegment) {
            segmentTokens = 0
            segmentFirstTokenNanos = 0L
        }
        publishLive(force = true)
    }

    /** One token piece arrived from the engine (already excluding stop tokens). */
    fun onToken() {
        if (finished) return
        val now = System.nanoTime()
        if (firstTokenNanos == 0L) firstTokenNanos = now
        liveTokens++
        if (segmentFirstTokenNanos == 0L) {
            segmentFirstTokenNanos = now
            segmentTokens = 1L
            publishLive(now, force = true)
            return
        }
        segmentTokens++
        // The second token of a segment publishes at once so a real speed
        // appears as soon as it can be computed (1 / time since the segment's
        // first token); later tokens are rate-limited to LIVE_INTERVAL_MS.
        publishLive(now, force = segmentTokens == 2L)
    }

    /** Native timings for the segment that just finished. */
    fun onStats(stats: GenerationStats) {
        if (finished) return
        sawNativeStats = true
        nativeTokens += stats.generatedTokens
        nativePromptTokens += stats.promptTokens
        nativeDecodeNanos += (stats.decodeSeconds * 1_000_000_000.0).toLong()
        nativePrefillNanos += (stats.prefillSeconds * 1_000_000_000.0).toLong()
    }

    /** A segment finished; [index] is 0-based. */
    fun segmentFinished(index: Int) {
        if (finished) return
        completedSegments = (index + 1).coerceIn(0, segmentsTotal)
        publishLive(force = true)
    }

    /**
     * Ends the request. Failed and cancelled requests clear the live indicator
     * and bump the session counters, but leave the last successful request in
     * place. Safe to call more than once.
     */
    fun finish(failed: Boolean = false, cancelled: Boolean = false) {
        if (finished) return
        finished = true
        if (failed || cancelled) {
            metrics.publishUnfinished(cancelled = cancelled)
            return
        }
        val now = System.nanoTime()
        val tokens = if (sawNativeStats) nativeTokens else liveTokens
        val decodeSeconds = when {
            sawNativeStats -> nativeDecodeNanos / 1_000_000_000.0
            liveTokens > 0 && firstTokenNanos != 0L ->
                ((now - firstTokenNanos).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
            else -> 0.0
        }
        val promptTokens = if (sawNativeStats) nativePromptTokens else 0L
        val prefillSeconds = if (sawNativeStats) nativePrefillNanos / 1_000_000_000.0 else 0.0
        val total = LastTranslation(
            finishedAtMs = System.currentTimeMillis(),
            totalMs = ((now - startedNanos).coerceAtLeast(0L)) / 1_000_000L,
            segments = segmentsTotal,
            generatedTokens = tokens,
            decodeSeconds = decodeSeconds,
            tokensPerSecond = rate(tokens, decodeSeconds),
            promptTokens = promptTokens,
            prefillSeconds = prefillSeconds,
            prefillTokensPerSecond = rate(promptTokens, prefillSeconds),
        )
        metrics.publishSuccess(total)
    }

    private fun publishLive(force: Boolean) = publishLive(System.nanoTime(), force)

    private fun publishLive(now: Long, force: Boolean) {
        if (finished) return
        if (!force && lastLiveEmitNanos != 0L && now - lastLiveEmitNanos < LIVE_INTERVAL_MS * 1_000_000L) {
            return
        }
        lastLiveEmitNanos = now
        val segmentFirst = segmentFirstTokenNanos
        val rate = if (segmentFirst != 0L && segmentTokens >= 2) {
            (segmentTokens - 1).toDouble() * 1_000_000_000.0 / (now - segmentFirst).coerceAtLeast(1L).toDouble()
        } else {
            0.0
        }
        // Time spent generating the current segment; 0 before its first token.
        val segmentMs = if (segmentFirst != 0L) (now - segmentFirst).coerceAtLeast(0L) / 1_000_000L else 0L
        metrics.publishLive(
            LiveTranslation(
                segmentsDone = completedSegments,
                segmentsTotal = segmentsTotal,
                generatedTokens = liveTokens,
                tokensPerSecond = rate,
                generationMs = segmentMs,
            ),
        )
    }

    private fun rate(tokens: Long, seconds: Double): Double =
        if (seconds > 1e-9) tokens.toDouble() / seconds else 0.0

    private companion object {
        /** Live StateFlow emissions at most this far apart while tokens stream in. */
        const val LIVE_INTERVAL_MS = 100L
    }
}
