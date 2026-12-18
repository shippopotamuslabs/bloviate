package com.shippopotamus.bloviate.application.port

/**
 * Records cloud-transcription signals for off-device diagnosis
 * (BLO-236): a stream that dies mid-start and a dictation that falls
 * back to the on-device engine are invisible from logcat alone. Reason
 * codes only: never transcripts or audio.
 *
 * Every method must never throw: behavior outranks telemetry, always.
 */
interface CloudTranscriptionTelemetryPort {

    /**
     * A cloud streaming session settled as unavailable: [reason] is the
     * streaming client's stable reason code (relay-slow, transport,
     * provider codes, ...). Reasons the fallback chain recovers from
     * by design are recorded as keys and a log line; only an
     * unexpected reason is recorded as a non-fatal, so recovered
     * dictations cannot flood Crashlytics and mask real failures.
     */
    fun recordStreamUnavailable(reason: String)

    /**
     * Cloud transcription failed and the dictation fell back to the
     * on-device engine: [reason] is the cloud port's reason code and
     * [cause] the failure that produced it, when one exists. The
     * fallback is the designed recovery, so this is keys and a log
     * line, never a non-fatal.
     */
    fun recordCloudFallback(reason: String, cause: Throwable? = null)
}
