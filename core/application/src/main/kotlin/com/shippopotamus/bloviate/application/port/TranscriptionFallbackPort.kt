package com.shippopotamus.bloviate.application.port

/**
 * Carries the cloud-to-local transcription fallback from the selecting
 * engine (which knows it happened) to the send pipeline (which shows
 * it) — BLO-237. Until now the fallback was silent: the dictation
 * simply took much longer and nothing told the user cloud had failed
 * and the on-device engine ran instead.
 *
 * One-shot: the selecting engine records the fallback reason when it
 * falls back; the recording controller consumes it after that send's
 * transcription and names the fallback on the bubble. A reason left
 * unconsumed (the send failed) is overwritten by the next fallback —
 * it describes the latest cloud failure, never a queue.
 */
interface TranscriptionFallbackPort {

    /** Records that cloud transcription fell back to on-device with [reason]. */
    fun recordFallback(reason: String)

    /** Returns the pending fallback reason and clears it, or null when none is pending. */
    fun consumeFallbackReason(): String?
}
