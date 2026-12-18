package com.shippopotamus.bloviate.data

import android.util.Log
import com.shippopotamus.bloviate.application.port.AuthSessionPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.application.port.CloudTranscriptionPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [CloudTranscriptionPort] via the broker Firebase Functions (BLO-234).
 * The provider key lives in the Function's secret config — no key exists
 * on device. Every expected failure becomes
 * [CloudTranscriptionOutcome.Unavailable] with a short reason code so the
 * engine selector can fall back to the on-device engine; only
 * cancellation is rethrown. Logs carry reason codes and sizes only —
 * never audio, transcripts, or key material.
 */
@Singleton
class FirebaseCloudTranscriptionClient @Inject constructor(
    private val gateway: CloudTranscriptionGateway,
    private val auth: AuthSessionPort,
) : CloudTranscriptionPort {

    private val mutableStatus = MutableStateFlow(CloudTranscriptionStatus.UNKNOWN)

    override val status: StateFlow<CloudTranscriptionStatus> = mutableStatus.asStateFlow()

    override suspend fun refreshStatus() {
        try {
            if (auth.ensureSignedIn() == null) {
                mutableStatus.value = CloudTranscriptionStatus.UNREACHABLE
                return
            }
            val configured = gateway.callCloudTranscriptionStatus()
            mutableStatus.value = if (configured) {
                CloudTranscriptionStatus.AVAILABLE
            } else {
                CloudTranscriptionStatus.UNCONFIGURED
            }
        } catch (exception: CloudTranscriptionException) {
            mutableStatus.value = statusFor(exception.code)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            Log.d(TAG, "cloud status outcome=unreachable reason=transport-error", exception)
            mutableStatus.value = CloudTranscriptionStatus.UNREACHABLE
        }
    }

    override suspend fun transcribe(samples: FloatArray, keywords: List<String>): CloudTranscriptionOutcome {
        if (samples.isEmpty()) return CloudTranscriptionOutcome.Unavailable(reason = "empty-audio")
        if (WavEncoder.byteSize(samples.size) > MAX_WAV_BYTES) {
            Log.d(TAG, "cloud transcribe outcome=unavailable reason=too-long samples=${samples.size}")
            return CloudTranscriptionOutcome.Unavailable(reason = "too-long")
        }
        return try {
            if (auth.ensureSignedIn() == null) {
                CloudTranscriptionOutcome.Unavailable(reason = "no-auth")
            } else {
                val audioBase64 = Base64.getEncoder().encodeToString(WavEncoder.encode(samples))
                val transcript = gateway.callTranscribeAudio(
                    audioBase64 = audioBase64,
                    keywords = brokerKeywords(keywords),
                )
                mutableStatus.value = CloudTranscriptionStatus.AVAILABLE
                CloudTranscriptionOutcome.Transcribed(text = transcript)
            }
        } catch (exception: CloudTranscriptionException) {
            Log.d(TAG, "cloud transcribe outcome=unavailable reason=${exception.code}")
            mutableStatus.value = statusFor(exception.code)
            CloudTranscriptionOutcome.Unavailable(reason = reasonFor(exception.code))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            Log.d(TAG, "cloud transcribe outcome=unavailable reason=transport-error", exception)
            mutableStatus.value = CloudTranscriptionStatus.UNREACHABLE
            CloudTranscriptionOutcome.Unavailable(reason = "transport-error")
        }
    }

    /**
     * The terms the broker accepts: at most [MAX_KEYWORDS], each at most
     * [MAX_KEYWORD_CHARS] characters. Dictionary entries have no length
     * limit, and the broker rejects an over-length term outright — one
     * long entry must not poison every cloud call, so it is dropped here.
     */
    private fun brokerKeywords(keywords: List<String>): List<String> =
        keywords.filter { term -> term.isNotBlank() && term.length <= MAX_KEYWORD_CHARS }
            .take(MAX_KEYWORDS)

    /** The broker's "no key configured" answer is a status, not a failure. */
    private fun statusFor(code: String): CloudTranscriptionStatus = if (code == CODE_FAILED_PRECONDITION) {
        CloudTranscriptionStatus.UNCONFIGURED
    } else {
        CloudTranscriptionStatus.UNREACHABLE
    }

    private fun reasonFor(code: String): String = if (code == CODE_FAILED_PRECONDITION) {
        "cloud-unconfigured"
    } else {
        code
    }

    private companion object {
        const val TAG: String = "FirebaseCloudStt"
        const val CODE_FAILED_PRECONDITION: String = "failed-precondition"

        /**
         * Largest WAV the callable path carries: the base64 payload must
         * stay under the callable request limit, which lands at about
         * three and a half minutes of 16 kHz audio. Longer dictations
         * report `too-long` and the selector falls back to the on-device
         * engine — the dictation is never lost.
         */
        const val MAX_WAV_BYTES: Int = 6_700_000
        const val MAX_KEYWORDS: Int = 100
        const val MAX_KEYWORD_CHARS: Int = 64
    }
}
