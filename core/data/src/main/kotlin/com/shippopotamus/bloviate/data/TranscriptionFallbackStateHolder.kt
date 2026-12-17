package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.TranscriptionFallbackPort
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory holder behind [TranscriptionFallbackPort] (BLO-237): the
 * latest cloud-fallback reason, held until the send pipeline consumes
 * it for the bubble notice. Nothing is persisted — a fallback is a
 * fact about the send that just happened, not state.
 */
@Singleton
class TranscriptionFallbackStateHolder @Inject constructor() : TranscriptionFallbackPort {

    @Volatile
    private var pendingReason: String? = null

    override fun recordFallback(reason: String) {
        pendingReason = reason
    }

    override fun consumeFallbackReason(): String? {
        val reason = pendingReason
        pendingReason = null
        return reason
    }
}
