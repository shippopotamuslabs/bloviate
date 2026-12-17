package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.TranscriptionFallbackPort

/** Hand-written fake of [TranscriptionFallbackPort] (BLO-237): records and serves the pending reason. */
class FakeTranscriptionFallbackPort : TranscriptionFallbackPort {

    val recordedReasons = mutableListOf<String>()
    private var pendingReason: String? = null

    override fun recordFallback(reason: String) {
        recordedReasons += reason
        pendingReason = reason
    }

    override fun consumeFallbackReason(): String? {
        val reason = pendingReason
        pendingReason = null
        return reason
    }
}
