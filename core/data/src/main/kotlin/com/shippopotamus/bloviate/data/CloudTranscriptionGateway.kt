package com.shippopotamus.bloviate.data

/** Failure of a cloud transcription Function call, carrying the callable's error [code]. */
class CloudTranscriptionException(
    val code: String,
    message: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Calls the deployed cloud transcription callables (BLO-234): the broker
 * Function that holds the provider key, and its status probe. Throws
 * [CloudTranscriptionException] carrying the callable's error code (e.g.
 * `failed-precondition` while no key is configured, `unavailable` when
 * the provider does not answer).
 */
interface CloudTranscriptionGateway {

    /**
     * Transcribes [audioBase64] (a complete WAV file, base64) via the
     * broker, biasing recognition toward [keywords]. Returns the final
     * transcript for the whole utterance.
     */
    suspend fun callTranscribeAudio(audioBase64: String, keywords: List<String>): String

    /** True when the broker has a provider key configured. */
    suspend fun callCloudTranscriptionStatus(): Boolean
}
