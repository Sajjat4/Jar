package ai.skydive.agent.vision

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates continuous multimodal perception across independent concurrent lanes:
 * - Audio uplink lane remains 100% decoupled and never waits on screen capture or digest IO.
 * - UI digest lane pushes structural tree deltas in <=16 ms coalesced bursts.
 * - Video frame lane captures in-memory JPEG frames concurrently on separate IO workers,
 *   coalescing in-flight requests so stale frames never pile up behind slow captures.
 */
class ConcurrentPerceptionCoordinator(
    private val minVideoIntervalMs: Long = 160L,
    private val maxFrameAgeMs: Long = 900L
) {
    private val digestEmits = AtomicLong(0L)
    private val digestDedupSkips = AtomicLong(0L)
    private val videoEmits = AtomicLong(0L)
    private val videoDedupSkips = AtomicLong(0L)
    private val videoBusySkips = AtomicLong(0L)
    private val parallelTransitions = AtomicLong(0L)

    private val videoInFlight = AtomicBoolean(false)
    private val activeAudioTurn = AtomicLong(0L)
    private val lastVideoRequestAtMs = AtomicLong(0L)
    private val lastVideoEmitAtMs = AtomicLong(0L)

    @Volatile private var lastDigestKey: String = ""
    @Volatile private var lastVideoKey: String = ""

    data class PerceptionMetrics(
        val digestEmits: Long,
        val digestDedupSkips: Long,
        val videoEmits: Long,
        val videoDedupSkips: Long,
        val videoBusySkips: Long,
        val parallelTransitions: Long,
        val activeAudioTurn: Long
    )

    fun reset() {
        lastDigestKey = ""
        lastVideoKey = ""
        videoInFlight.set(false)
        lastVideoRequestAtMs.set(0L)
        lastVideoEmitAtMs.set(0L)
        activeAudioTurn.set(0L)
        digestEmits.set(0L)
        digestDedupSkips.set(0L)
        videoEmits.set(0L)
        videoDedupSkips.set(0L)
        videoBusySkips.set(0L)
        parallelTransitions.set(0L)
    }

    fun onSpeechTurnAdvanced(utteranceId: Long) {
        activeAudioTurn.set(utteranceId)
    }

    fun shouldDispatchDigest(packageName: String, digestHash: String, force: Boolean = false): Boolean {
        if (packageName.isBlank() || digestHash.isBlank()) return false
        val key = "$packageName:$digestHash"
        if (!force && key == lastDigestKey) {
            digestDedupSkips.incrementAndGet()
            return false
        }
        return true
    }

    fun markDigestDispatched(packageName: String, digestHash: String) {
        if (packageName.isBlank() || digestHash.isBlank()) return
        lastDigestKey = "$packageName:$digestHash"
        digestEmits.incrementAndGet()
    }

    fun tryAcquireVideoCapture(nowMs: Long, force: Boolean = false): Boolean {
        val lastReq = lastVideoRequestAtMs.get()
        if (!force && nowMs - lastReq in 0L until minVideoIntervalMs) {
            videoBusySkips.incrementAndGet()
            return false
        }
        if (!videoInFlight.compareAndSet(false, true)) {
            videoBusySkips.incrementAndGet()
            return false
        }
        lastVideoRequestAtMs.set(nowMs)
        if (force) {
            parallelTransitions.incrementAndGet()
        }
        return true
    }

    fun releaseVideoCapture() {
        videoInFlight.set(false)
    }

    fun shouldDispatchVideo(packageName: String, frameHash: String, nowMs: Long, force: Boolean = false): Boolean {
        if (packageName.isBlank() || frameHash.isBlank()) return false
        val key = "$packageName:$frameHash"
        if (!force && key == lastVideoKey) {
            videoDedupSkips.incrementAndGet()
            return false
        }
        return true
    }

    fun markVideoDispatched(packageName: String, frameHash: String, nowMs: Long) {
        if (packageName.isBlank() || frameHash.isBlank()) return
        lastVideoKey = "$packageName:$frameHash"
        lastVideoEmitAtMs.set(nowMs)
        videoEmits.incrementAndGet()
    }

    fun isPacketFresh(capturedAtMs: Long, nowMs: Long): Boolean {
        val age = nowMs - capturedAtMs
        return age in 0L..maxFrameAgeMs
    }

    fun clearForegroundHistory() {
        lastDigestKey = ""
        lastVideoKey = ""
    }

    fun metrics(): PerceptionMetrics = PerceptionMetrics(
        digestEmits = digestEmits.get(),
        digestDedupSkips = digestDedupSkips.get(),
        videoEmits = videoEmits.get(),
        videoDedupSkips = videoDedupSkips.get(),
        videoBusySkips = videoBusySkips.get(),
        parallelTransitions = parallelTransitions.get(),
        activeAudioTurn = activeAudioTurn.get()
    )
}
