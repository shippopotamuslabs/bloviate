package com.shippopotamus.bloviate.application.port

import kotlinx.coroutines.flow.StateFlow

/** Whether the cloud transcription service can take a dictation right now (BLO-234). */
enum class CloudTranscriptionStatus {

    /** No check has completed yet this session. */
    UNKNOWN,

    /** The service is configured and reachable: cloud dictation can run. */
    AVAILABLE,

    /** The service has no provider key yet, so cloud dictation cannot run. */
    UNCONFIGURED,

    /** The last check or call failed (offline, service down, signed out). */
    UNREACHABLE,
}

/** The result of one cloud transcription attempt: the text, or why it did not happen. */
sealed interface CloudTranscriptionOutcome {

    /** The cloud service transcribed the utterance. */
    data class Transcribed(val text: String) : CloudTranscriptionOutcome

    /**
     * The cloud path did not deliver. [reason] is a short machine code
     * (never user copy, never transcript text); the caller falls back to
     * the on-device engine.
     */
    data class Unavailable(val reason: String) : CloudTranscriptionOutcome
}

/**
 * Cloud transcription behind the broker function (BLO-234): audio goes to
 * Bloviate's own cloud function, which holds the provider key — the key
 * never ships in the app (`contracts/TRANSCRIPTION_RULES.md` §6).
 *
 * Implementations never throw for an expected failure: offline, signed
 * out, unconfigured, and provider failures all come back as
 * [CloudTranscriptionOutcome.Unavailable] so the engine selector can fall
 * back to the on-device engine. Cancellation propagates unchanged.
 */
interface CloudTranscriptionPort {

    /** The last known service status; [CloudTranscriptionStatus.UNKNOWN] until a check lands. */
    val status: StateFlow<CloudTranscriptionStatus>

    /** Asks the broker whether cloud transcription is configured, updating [status]. */
    suspend fun refreshStatus()

    /**
     * Transcribes one whole utterance of 16 kHz mono PCM samples
     * (normalized floats, already silence-trimmed by the session layer)
     * in a single pass. [keywords] are the user's dictionary terms, sent
     * as recognition biasing hints.
     */
    suspend fun transcribe(samples: FloatArray, keywords: List<String>): CloudTranscriptionOutcome
}
