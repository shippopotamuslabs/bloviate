package com.shippopotamus.bloviate.application.port

import kotlinx.coroutines.flow.StateFlow

/**
 * Live streaming for cloud transcription (BLO-235): while a dictation is
 * being recorded in cloud mode, its audio streams to the ASR relay,
 * which forwards it to Muse Voice Transcribe realtime. The relay holds
 * the provider key; no key material exists on device.
 *
 * The lifecycle mirrors a recording exactly and is driven by the
 * recording session: [begin] at start, [offer] per captured chunk,
 * [requestFinish] at a normal finish, [cancel] at a discard. All three
 * are non-blocking and safe to call in any state — streaming is an
 * optimization layered over the capture, never a dependency of it: the
 * audio is always captured locally in full, and any stream failure
 * resolves as [CloudTranscriptionOutcome.Unavailable] so the engine can
 * fall back to the one-shot broker and then the on-device engine. A
 * dictation is never lost because a stream failed.
 *
 * [partialText] carries the provider's cumulative partial transcript
 * while a stream is live. It is DISPLAY-ONLY by contract
 * (TRANSCRIPTION_RULES §6): it is never inserted into a field and never
 * fed to post-processing. The styling step receives the completed
 * transcript once, from the finished pipeline, exactly as it does for
 * the one-shot and on-device paths.
 */
interface CloudStreamingPort {

    /** The live partial transcript for display, or null when no stream is showing one. */
    val partialText: StateFlow<String?>

    /** Opens a stream for the dictation that is starting. Never blocks. */
    fun begin()

    /** Offers one captured chunk to the live stream. Never blocks. */
    fun offer(samples: FloatArray)

    /** Ends the turn: the relay flushes and answers with the final transcript. */
    fun requestFinish()

    /** Discards the stream: no final is produced and nothing is inserted. */
    fun cancel()

    /**
     * The outcome of the current utterance's stream, consumed exactly
     * once: [CloudTranscriptionOutcome.Transcribed] when the stream
     * delivered the final transcript, [CloudTranscriptionOutcome.Unavailable]
     * when it failed, and null when no stream ran for this utterance
     * (on-device mode, or the outcome was already consumed — the retry
     * path after a failed send goes straight to the one-shot broker
     * with the retained samples).
     */
    suspend fun awaitOutcome(): CloudTranscriptionOutcome?
}
