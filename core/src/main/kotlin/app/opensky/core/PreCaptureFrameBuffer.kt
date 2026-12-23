package app.opensky.core

import java.util.concurrent.atomic.AtomicReference

/**
 * Immutable pre-captured frame stored by the background screen-change watcher while the VLM
 * is thinking or after an action settles (API 34+ zero-flicker window capture only).
 */
data class PreCapturedFrame(
    val epochId: Long,
    val packageName: String,
    val uiFingerprint: Long,
    val frameHash: Long,
    val base64Jpeg: String,
    val width: Int,
    val height: Int,
    val isLikelySecureBlack: Boolean,
    val maxEdgePx: Int,
    val capturedAtMs: Long,
    val somControlCount: Int = 0
)

/**
 * Single-slot, lock-free pre-captured frame buffer with strict `HumanPriorityArbiter` gating
 * and instant invalidation on any epoch, package, or UI fingerprint drift.
 */
class PreCaptureFrameBuffer {
    private val slot = AtomicReference<PreCapturedFrame?>(null)

    fun store(frame: PreCapturedFrame, arbiter: HumanPriorityArbiter): Boolean {
        if (!arbiter.isScreenshotAllowed || !arbiter.isEpochCurrent(frame.epochId)) {
            slot.set(null)
            return false
        }
        if (frame.isLikelySecureBlack || frame.packageName.isBlank() || frame.uiFingerprint == 0L) {
            slot.set(null)
            return false
        }
        slot.set(frame)
        return true
    }

    fun consumeIfValid(
        arbiter: HumanPriorityArbiter,
        packageName: String,
        uiFingerprint: Long,
        requiredMaxEdgePx: Int,
        requiredSomCount: Int,
        maxAgeMs: Long = 1_400L,
        nowMs: Long = System.currentTimeMillis()
    ): PreCapturedFrame? {
        val candidate = slot.getAndSet(null) ?: return null
        if (!arbiter.isScreenshotAllowed || !arbiter.isEpochCurrent(candidate.epochId)) return null
        if (candidate.isLikelySecureBlack) return null
        if (candidate.packageName != packageName || candidate.uiFingerprint != uiFingerprint) return null
        if (candidate.maxEdgePx < requiredMaxEdgePx) return null
        if (candidate.somControlCount != requiredSomCount) return null
        val age = nowMs - candidate.capturedAtMs
        if (age < 0L || age > maxAgeMs) return null
        return candidate
    }

    fun invalidate() {
        slot.set(null)
    }

    fun hasBufferedFrame(): Boolean = slot.get() != null
}

/**
 * Perceptual 64-bit dHash frame-diff gate for skipping redundant JPEG re-encoding when the
 * screen has not meaningfully changed between turns (tolerating <= 2 bits for blinking cursors
 * or clock ticks, while always rejecting package or fingerprint mutations).
 */
object FrameDiffGate {
    fun hammingDistance(hashA: Long, hashB: Long): Int =
        java.lang.Long.bitCount(hashA xor hashB)

    fun isFrameUnchanged(
        prevPkg: String,
        prevUiFp: Long,
        prevHash: Long,
        currPkg: String,
        currUiFp: Long,
        currHash: Long,
        maxHammingDiff: Int = 2
    ): Boolean {
        if (prevPkg.isBlank() || currPkg.isBlank() || prevPkg != currPkg) return false
        if (prevUiFp == 0L || currUiFp == 0L || prevUiFp != currUiFp) return false
        if (prevHash == 0L || currHash == 0L) return false
        return hammingDistance(prevHash, currHash) <= maxHammingDiff
    }
}
