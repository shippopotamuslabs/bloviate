package com.shippopotamus.bloviate.data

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
 * The cloud [TranscriptionEngine] (BLO-234): Meta Muse Voice Transcribe
 * behind Bloviate's broker Function, which holds the provider key. The
 * engine sends one whole, silence-trimmed utterance per call — the
 * broker's one-shot endpoint runs in PUSH_TO_TALK mode, so the client
 * still delimits the turn and the returned transcript is the model's
 * single-pass result for the full audio, never a stitch of partials.
 *
 * There is no local context to keep warm: [warmUp] only refreshes the
 * known service status, [release] is a no-op, and [isWarm] reports
 * whether the service last answered as available. Failures surface as
 * [CloudTranscriptionUnavailableException] so the selecting engine can
 * fall back to the on-device engine with the same samples.
 */
@Singleton
class MetaCloudTranscriptionEngine @Inject constructor(
    private val cloudTranscription: CloudTranscriptionPort,
    private val dictionary: DictionaryPort,
) : TranscriptionEngine {

    override val mode: ProcessingMode = ProcessingMode.CLOUD

    override suspend fun warmUp() {
        cloudTranscription.refreshStatus()
    }

    override suspend fun transcribe(samples: FloatArray): String {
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
