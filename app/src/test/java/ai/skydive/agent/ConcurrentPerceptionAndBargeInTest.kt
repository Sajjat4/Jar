package ai.skydive.agent

import ai.skydive.agent.automation.BargeInHub
import ai.skydive.agent.automation.RealTimeSkydiveEngine
import ai.skydive.agent.automation.RealTimeSkydiveEngine.MidActionRedirect
import ai.skydive.agent.automation.RealTimeSkydiveEngine.NavTarget
import ai.skydive.agent.automation.RealTimeSkydiveEngine.RelativeDirection
import ai.skydive.agent.vision.ConcurrentPerceptionCoordinator
import ai.skydive.agent.voice.LiveReplyGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConcurrentPerceptionAndBargeInTest {

    @Before
    fun setUp() {
        RealTimeSkydiveEngine.clearSpeculativeLaunchCache()
    }

    @Test
    fun concurrentPerceptionCoordinator_decouplesDigestAndVideoLanes() {
        val coord = ConcurrentPerceptionCoordinator(minVideoIntervalMs = 150L, maxFrameAgeMs = 800L)

        // UI digest dispatches independently even when video capture is busy in flight
        assertTrue(coord.tryAcquireVideoCapture(nowMs = 1_000L, force = false))
        assertFalse(coord.tryAcquireVideoCapture(nowMs = 1_010L, force = true)) // coalesced while in-flight

        assertTrue(coord.shouldDispatchDigest("com.android.chrome", "hash_a"))
        coord.markDigestDispatched("com.android.chrome", "hash_a")
        assertFalse(coord.shouldDispatchDigest("com.android.chrome", "hash_a")) // deduped unchanged digest
        assertTrue(coord.shouldDispatchDigest("com.android.chrome", "hash_b"))

        coord.releaseVideoCapture()
        // Respects min interval when not forced, allows forced transition immediately
        assertFalse(coord.tryAcquireVideoCapture(nowMs = 1_050L, force = false))
        assertTrue(coord.tryAcquireVideoCapture(nowMs = 1_050L, force = true))

        assertTrue(coord.shouldDispatchVideo("com.android.chrome", "v1", nowMs = 1_060L))
        coord.markVideoDispatched("com.android.chrome", "v1", nowMs = 1_060L)
        assertFalse(coord.shouldDispatchVideo("com.android.chrome", "v1", nowMs = 1_100L))
        assertTrue(coord.shouldDispatchVideo("com.android.chrome", "v1", nowMs = 1_100L, force = true))

        assertTrue(coord.isPacketFresh(capturedAtMs = 1_000L, nowMs = 1_500L))
        assertFalse(coord.isPacketFresh(capturedAtMs = 1_000L, nowMs = 2_000L))

        val metrics = coord.metrics()
        assertEquals(1L, metrics.digestEmits)
        assertEquals(1L, metrics.digestDedupSkips)
        assertEquals(1L, metrics.videoEmits)
        assertEquals(1L, metrics.videoDedupSkips)
        assertEquals(2L, metrics.videoBusySkips)
        assertEquals(1L, metrics.parallelTransitions)
    }

    @Test
    fun liveReplyGate_interruptsPendingToolOrThinkingTurnBeforeFirstAudio() {
        val gate = LiveReplyGate()
        gate.markPendingResponse()
        // User barges in before Gemini sends first audio PCM byte
        gate.interrupt(now = 5_000L)
        assertTrue(gate.discard(now = 5_200L))
        assertFalse(gate.acceptOutput(now = 5_200L))

        // New interrupting speech turn finishes and resets gate cleanly
        gate.reset()
        assertFalse(gate.discard(now = 5_300L))
        assertTrue(gate.acceptOutput(now = 5_300L))
    }

    @Test
    fun bargeInHub_invalidatesPreviousActionGenerationImmediately() {
        val gen1 = BargeInHub.currentGeneration()
        assertTrue(BargeInHub.isCurrent(gen1))
        val gen2 = BargeInHub.trigger("user_redirect")
        assertFalse(BargeInHub.isCurrent(gen1))
        assertTrue(BargeInHub.isCurrent(gen2))
        assertEquals("user_redirect", BargeInHub.lastReason)
    }

    @Test
    fun midActionRedirectParser_handlesMultilingualRedirectsAndGuardsNegations() {
        val appRedirectBn = RealTimeSkydiveEngine.parseMidActionRedirect("না ওটা না, ইউটিউব খোলো")
        assertTrue(appRedirectBn is MidActionRedirect.OpenApp)
        assertEquals("YouTube", (appRedirectBn as MidActionRedirect.OpenApp).launch.canonicalAppQuery)

        val appRedirectEn = RealTimeSkydiveEngine.parseMidActionRedirect("no not that, open Chrome instead")
        assertTrue(appRedirectEn is MidActionRedirect.OpenApp)
        assertEquals("Chrome", (appRedirectEn as MidActionRedirect.OpenApp).launch.canonicalAppQuery)

        val bareAppAfterWait = RealTimeSkydiveEngine.parseMidActionRedirect("wait, YouTube instead")
        assertTrue(bareAppAfterWait is MidActionRedirect.OpenApp)
        assertEquals("YouTube", (bareAppAfterWait as MidActionRedirect.OpenApp).launch.canonicalAppQuery)

        val relRedirect = RealTimeSkydiveEngine.parseMidActionRedirect("না ওটা না, নিচেরটা")
        assertEquals(MidActionRedirect.RelativeTap(RelativeDirection.BELOW), relRedirect)

        val tapNamedEn = RealTimeSkydiveEngine.parseMidActionRedirect("no, tap Inbox instead")
        assertTrue(tapNamedEn is MidActionRedirect.TapNamedTarget)
        assertEquals("Inbox", (tapNamedEn as MidActionRedirect.TapNamedTarget).targetLabel)

        val tapNamedBn = RealTimeSkydiveEngine.parseMidActionRedirect("না ওটা না, সার্চে চাপ দাও")
        assertTrue(tapNamedBn is MidActionRedirect.TapNamedTarget)
        assertNotNull((tapNamedBn as MidActionRedirect.TapNamedTarget).targetLabel)

        val navBack = RealTimeSkydiveEngine.parseMidActionRedirect("না ফিরে যাও")
        assertEquals(MidActionRedirect.Navigate(NavTarget.BACK), navBack)

        val navHome = RealTimeSkydiveEngine.parseMidActionRedirect("হোমে যাও")
        assertEquals(MidActionRedirect.Navigate(NavTarget.HOME), navHome)

        val scrollDown = RealTimeSkydiveEngine.parseMidActionRedirect("wait, scroll down instead")
        assertEquals(MidActionRedirect.ScrollDirection(down = true), scrollDown)

        val scrollUp = RealTimeSkydiveEngine.parseMidActionRedirect("উপরে স্ক্রল করো")
        assertEquals(MidActionRedirect.ScrollDirection(down = false), scrollUp)

        assertEquals(MidActionRedirect.StopOnly, RealTimeSkydiveEngine.parseMidActionRedirect("থামো"))
        assertEquals(MidActionRedirect.StopOnly, RealTimeSkydiveEngine.parseMidActionRedirect("stop"))

        // Safety guards: negations and questions must NOT trigger mid-action redirects
        assertNull(RealTimeSkydiveEngine.parseMidActionRedirect("ক্রোম খুলো না"))
        assertNull(RealTimeSkydiveEngine.parseMidActionRedirect("don't open YouTube"))
        assertNull(RealTimeSkydiveEngine.parseMidActionRedirect("কীভাবে ইউটিউব খুলব?"))
    }
}
