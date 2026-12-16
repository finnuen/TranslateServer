package lemon.translateserver

import lemon.translateserver.llm.GenerationStats
import lemon.translateserver.server.ServerMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** State machine behind the live speed indicator, the last-request card and the session totals. */
class ServerMetricsTest {

    @Test fun trackerPublishesLiveProgressThenFinalNativeFigures() {
        val metrics = ServerMetrics()
        metrics.reset(1000L)
        val tracker = metrics.requestStarted(2)
        tracker.start()

        val atStart = metrics.live.value!!
        assertEquals(0, atStart.segmentsDone)
        assertEquals(1, atStart.currentSegment)
        assertEquals(0L, atStart.generatedTokens)

        tracker.onToken()
        val afterFirst = metrics.live.value!!
        assertEquals(1L, afterFirst.generatedTokens)
        assertEquals(0.0, afterFirst.tokensPerSecond, 0.0)

        tracker.onToken()
        val afterSecond = metrics.live.value!!
        assertEquals(2L, afterSecond.generatedTokens)
        assertTrue("second token computes a speed", afterSecond.tokensPerSecond > 0.0)
        assertTrue(afterSecond.tokensPerSecond.isFinite())

        tracker.onStats(GenerationStats(generatedTokens = 3, decodeSeconds = 0.5, promptTokens = 12, prefillSeconds = 0.1))
        tracker.segmentFinished(0)
        val betweenSegments = metrics.live.value!!
        assertEquals(1, betweenSegments.segmentsDone)
        assertEquals(2, betweenSegments.currentSegment)
        assertEquals(2, betweenSegments.segmentsTotal)

        tracker.segmentStarted(1)
        val nextSegment = metrics.live.value!!
        assertEquals(1, nextSegment.segmentsDone)
        assertEquals("token total keeps counting across segments", 2L, nextSegment.generatedTokens)
        assertEquals("live speed resets for the new segment", 0.0, nextSegment.tokensPerSecond, 0.0)
        tracker.onToken()
        assertEquals("one token cannot give a speed yet", 0.0, metrics.live.value!!.tokensPerSecond, 0.0)
        tracker.onToken()
        val secondSegmentSecondToken = metrics.live.value!!
        assertEquals(4L, secondSegmentSecondToken.generatedTokens)
        assertTrue("second token of the segment computes a live speed", secondSegmentSecondToken.tokensPerSecond > 0.0)
        tracker.onStats(GenerationStats(generatedTokens = 2, decodeSeconds = 0.25, promptTokens = 8, prefillSeconds = 0.05))
        tracker.segmentFinished(1)
        tracker.finish()

        assertNull("live clears when the request ends", metrics.live.value)
        val last = metrics.last.value!!
        assertEquals(2, last.segments)
        assertEquals(5L, last.generatedTokens)
        assertEquals(0.75, last.decodeSeconds, 1e-9)
        assertEquals(5.0 / 0.75, last.tokensPerSecond, 1e-9)
        assertEquals(20L, last.promptTokens)
        assertEquals(0.15, last.prefillSeconds, 1e-9)
        assertEquals(20.0 / 0.15, last.prefillTokensPerSecond, 1e-9)
        assertTrue(last.totalMs >= 0L)

        val session = metrics.session.value
        assertEquals(1000L, session.startedAtMs)
        assertEquals(1, session.requests)
        assertEquals(0, session.errors)
        assertEquals(0, session.cancelled)
        assertEquals(2, session.segments)
        assertEquals(5L, session.generatedTokens)
        assertEquals(0.75, session.decodeSeconds, 1e-9)
        assertEquals(5.0 / 0.75, session.tokensPerSecond, 1e-9)
        assertEquals(20L, session.promptTokens)
        assertEquals(20.0 / 0.15, session.prefillTokensPerSecond, 1e-9)

        // finish() is idempotent: a double call must not count the request twice.
        tracker.finish()
        assertEquals(1, metrics.session.value.requests)
        assertEquals(5L, metrics.session.value.generatedTokens)
    }

    @Test fun engineWithoutNativeStatsFallsBackToListenerTokenCount() {
        val metrics = ServerMetrics()
        metrics.reset()
        val tracker = metrics.requestStarted(1)
        tracker.start()
        tracker.onToken()
        tracker.onToken()
        tracker.onToken()
        tracker.finish()

        val last = metrics.last.value!!
        assertEquals(1, last.segments)
        assertEquals(3L, last.generatedTokens)
        assertEquals(0L, last.promptTokens)
        assertTrue(last.tokensPerSecond > 0.0)
        assertTrue(last.tokensPerSecond.isFinite())
        assertEquals(3L, metrics.session.value.generatedTokens)
    }

    @Test fun failedAndCancelledRequestsClearLiveButKeepLastSuccessfulRequest() {
        val metrics = ServerMetrics()
        metrics.reset()
        val first = metrics.requestStarted(1)
        first.start()
        first.onToken()
        first.onStats(GenerationStats(4, 0.2, 6, 0.05))
        first.finish()
        val snapshot = metrics.last.value
        assertNotNull(snapshot)

        val failed = metrics.requestStarted(3)
        failed.start()
        failed.onToken()
        failed.finish(failed = true)
        assertNull(metrics.live.value)
        assertEquals("a failure leaves the previous last card alone", snapshot, metrics.last.value)

        val cancelled = metrics.requestStarted(2)
        cancelled.start()
        cancelled.finish(cancelled = true)
        assertNull(metrics.live.value)
        assertEquals(snapshot, metrics.last.value)

        val session = metrics.session.value
        assertEquals(1, session.requests)
        assertEquals(1, session.errors)
        assertEquals(1, session.cancelled)
        assertEquals(4L, session.generatedTokens)

        // A second success accumulates; averages are weighted by time.
        val second = metrics.requestStarted(1)
        second.start()
        second.onStats(GenerationStats(6, 0.6, 9, 0.1))
        second.finish()
        val totals = metrics.session.value
        assertEquals(2, totals.requests)
        assertEquals(10L, totals.generatedTokens)
        assertEquals(0.8, totals.decodeSeconds, 1e-9)
        assertEquals(12.5, totals.tokensPerSecond, 1e-9)
        assertEquals(15L, totals.promptTokens)
        assertEquals(100.0, totals.prefillTokensPerSecond, 1e-9)
        assertEquals(6L, metrics.last.value!!.generatedTokens)
    }

    @Test fun batchTrackerKeepsOneOverallLiveRateAcrossSegments() {
        val metrics = ServerMetrics()
        metrics.reset()
        val tracker = metrics.requestStarted(2, resetRatePerSegment = false)
        tracker.start()
        tracker.onToken()
        tracker.onToken()
        val beforeNext = metrics.live.value!!
        assertTrue(beforeNext.tokensPerSecond > 0.0)
        tracker.segmentStarted(1)
        val afterNextStart = metrics.live.value!!
        assertEquals(1, afterNextStart.segmentsDone)
        // Unlike a serial request, starting the next segment does not reset
        // the live rate to zero: batched tokens arrive in segment order but
        // are generated in parallel.
        assertTrue(afterNextStart.tokensPerSecond > 0.0)
        tracker.onToken()
        tracker.onStats(GenerationStats(generatedTokens = 12, decodeSeconds = 0.6, promptTokens = 30, prefillSeconds = 0.3))
        tracker.finish()
        assertNull(metrics.live.value)
        val last = metrics.last.value!!
        assertEquals(12L, last.generatedTokens)
        assertEquals(20.0, last.tokensPerSecond, 1e-9)
        assertEquals(2, last.segments)
    }

    @Test fun resetClearsLiveLastAndSessionForANewServerRun() {
        val metrics = ServerMetrics()
        metrics.reset(10L)
        val tracker = metrics.requestStarted(1)
        tracker.start()
        tracker.onToken()
        tracker.onStats(GenerationStats(1, 0.1, 2, 0.02))
        tracker.finish()
        assertNotNull(metrics.last.value)
        assertEquals(1, metrics.session.value.requests)

        metrics.reset(5050L)
        assertNull(metrics.live.value)
        assertNull(metrics.last.value)
        assertEquals(0, metrics.session.value.requests)
        assertEquals(0L, metrics.session.value.generatedTokens)
        assertEquals(5050L, metrics.session.value.startedAtMs)
    }
}
