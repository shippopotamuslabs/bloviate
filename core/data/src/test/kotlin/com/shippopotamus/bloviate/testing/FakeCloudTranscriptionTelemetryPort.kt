package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.CloudTranscriptionTelemetryPort

/** Hand-written fake of [CloudTranscriptionTelemetryPort] (BLO-236): records every call for assertions. */
class FakeCloudTranscriptionTelemetryPort : CloudTranscriptionTelemetryPort {

    val streamUnavailableReasons = mutableListOf<String>()
    val cloudFallbacks = mutableListOf<Pair<String, Throwable?>>()

    override fun recordStreamUnavailable(reason: String) {
        streamUnavailableReasons += reason
    }

    override fun recordCloudFallback(reason: String, cause: Throwable?) {
        cloudFallbacks += reason to cause
    }
}
