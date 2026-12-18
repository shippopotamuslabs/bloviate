package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.CloudStreamingPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.application.port.CloudTranscriptionPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus
import com.shippopotamus.bloviate.application.port.DictionaryPort
import com.shippopotamus.bloviate.application.port.TranscriptionEngine
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import javax.inject.Inject
import javax.inject.Singleton

/** The cloud path could not deliver; [reason] is a short machine code from the cloud port. */
class CloudTranscriptionUnavailableException(
    val reason: String,
) : Exception("cloud transcription unavailable: $reason")

/**
 * The cloud [TranscriptionEngine] (BLO-234, streaming added BLO-235):
 * Meta Muse Voice Transcribe behind Bloviate's own backends, which
 * hold the provider key. The fallback order is the ticket's: the live
 * stream's outcome first (the recording session streamed this utterance
 * to the ASR relay while it was captured), then the broker's one-shot
 * call with the whole silence-trimmed utterance, then — via
 * [CloudTranscriptionUnavailableException] — the selecting engine's
 * on-device fallback with the same samples. The one-shot endpoint runs
 * in PUSH_TO_TALK mode, so the client still delimits the turn and the
 * returned transcript is the model's single-pass result for the full
 * audio, never a stitch of partials.
 *
 * There is no local context to keep warm: [warmUp] only refreshes the
 * known service status, [release] is a no-op, and [isWarm] reports
 * whether the service last answered as available.
 */
@Singleton
class MetaCloudTranscriptionEngine @Inject constructor(
    private val cloudTranscription: CloudTranscriptionPort,
    private val cloudStreaming: CloudStreamingPort,
    private val dictionary: DictionaryPort,
) : TranscriptionEngine {

    override val mode: ProcessingMode = ProcessingMode.CLOUD

    override suspend fun warmUp() {
        cloudTranscription.refreshStatus()
    }

    override suspend fun transcribe(samples: FloatArray): String {
        // The stream's outcome is consumed exactly once: a retry tap
        // after a failed send finds none and goes straight to one-shot.
        when (val streamOutcome = cloudStreaming.awaitOutcome()) {
            is CloudTranscriptionOutcome.Transcribed -> return streamOutcome.text
            is CloudTranscriptionOutcome.Unavailable, null -> Unit
        }
        return when (val outcome = cloudTranscription.transcribe(samples, dictionaryKeywords())) {
            is CloudTranscriptionOutcome.Transcribed -> outcome.text
            is CloudTranscriptionOutcome.Unavailable -> throw CloudTranscriptionUnavailableException(outcome.reason)
        }
    }

    override suspend fun release() = Unit

    override fun isWarm(): Boolean = cloudTranscription.status.value == CloudTranscriptionStatus.AVAILABLE

    /**
     * The dictionary's canonical terms as recognition-biasing hints: the
     * words themselves plus the replacement side of each correction. The
     * dictionary post-replacement still runs on the returned transcript
     * downstream, exactly as it does for the on-device engines.
     */
    private fun dictionaryKeywords(): List<String> {
        val current = dictionary.dictionary.value
        return (current.words + current.corrections.map { correction -> correction.replacement })
            .map { term -> term.trim() }
            .filter { term -> term.isNotEmpty() }
            .distinct()
    }
}
