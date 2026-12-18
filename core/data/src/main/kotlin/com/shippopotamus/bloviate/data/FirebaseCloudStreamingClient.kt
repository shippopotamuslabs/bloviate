package com.shippopotamus.bloviate.data

import android.util.Log
import com.shippopotamus.bloviate.application.port.AuthSessionPort
import com.shippopotamus.bloviate.application.port.CloudStreamingPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.application.port.DictionaryPort
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [CloudStreamingPort] over the ASR relay (BLO-235).
 *
 * State machine, guarded by [lock] because the entry points arrive from
 * three threads (capture, transport callbacks, the engine's coroutine):
 * a stream is CONNECTING while the relay session opens (audio offered
 * meanwhile is buffered, bounded — the live source cannot wait), LIVE
 * once the relay reports ready, and settles exactly once into an outcome
 * the engine consumes via [awaitOutcome]. Any failure — unreachable
 * relay, rejected caller, provider error — settles as
 * [CloudTranscriptionOutcome.Unavailable] with a short reason code, and
 * the locally captured audio remains the authoritative copy throughout:
 * streaming can only ever lose itself, never the dictation.
 *
 * Logs carry reason codes and sizes only — never audio, transcripts,
 * partials, or tokens.
 */
@Singleton
class FirebaseCloudStreamingClient @Inject constructor(
    private val gateway: CloudStreamingGateway,
    private val auth: AuthSessionPort,
    private val dictionary: DictionaryPort,
    private val scope: CoroutineScope,
) : CloudStreamingPort {

    private enum class Phase { IDLE, CONNECTING, LIVE, SETTLED }

    private val lock = Any()
    private var phase: Phase = Phase.IDLE
    private var session: CloudStreamingGateway.Session? = null
    private var outcome: CompletableDeferred<CloudTranscriptionOutcome>? = null
    private var preReadyAudio: MutableList<ByteArray> = mutableListOf()
    private var preReadyBytes: Int = 0
    private var finishWhenReady: Boolean = false

    private val mutablePartial = MutableStateFlow<String?>(null)
    override val partialText: StateFlow<String?> = mutablePartial.asStateFlow()

    override fun begin() {
        synchronized(lock) {
            if (phase != Phase.IDLE) {
                Log.d(TAG, "stream begin outcome=ignored reason=already-active")
                return
            }
            phase = Phase.CONNECTING
            outcome = CompletableDeferred()
            preReadyAudio = mutableListOf()
            preReadyBytes = 0
            finishWhenReady = false
            mutablePartial.value = null
        }
        scope.launch {
            try {
                if (auth.ensureSignedIn() == null) {
                    settle(CloudTranscriptionOutcome.Unavailable(reason = "no-auth"))
                    return@launch
                }
                val opened = gateway.openSession(dictionaryKeywords(), sessionListener)
                var flush: List<ByteArray> = emptyList()
                var toFinish = false
                synchronized(lock) {
                    if (phase == Phase.CONNECTING || phase == Phase.LIVE) {
                        session = opened
                        if (phase == Phase.LIVE) {
                            // Ready raced the handle: the buffer is
                            // still queued, so flush it from here.
                            flush = preReadyAudio
                            preReadyAudio = mutableListOf()
                            preReadyBytes = 0
                            toFinish = finishWhenReady
                        }
                    } else {
                        // Cancelled or settled while connecting: the
                        // session is unwanted; tear it down.
                        opened.cancel()
                        return@launch
                    }
                }
                flush.forEach { frame -> opened.sendAudio(frame) }
                if (toFinish) opened.finish()
            } catch (exception: CloudStreamingException) {
                Log.d(TAG, "stream open outcome=unavailable reason=${exception.reason}")
                settle(CloudTranscriptionOutcome.Unavailable(reason = exception.reason))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                Log.d(TAG, "stream open outcome=unavailable reason=transport-error", exception)
                settle(CloudTranscriptionOutcome.Unavailable(reason = "transport-error"))
            }
        }
    }

    override fun offer(samples: FloatArray) {
        if (samples.isEmpty()) return
        // The session offers every chunk in every mode; with no live
        // stream (the on-device default) the offer must cost nothing —
        // in particular not a PCM encode.
        synchronized(lock) {
            if (phase == Phase.IDLE || phase == Phase.SETTLED) return
        }
        val pcm = WavEncoder.encodePcm16(samples)
        synchronized(lock) {
            when (phase) {
                Phase.LIVE -> session?.sendAudio(pcm)
                Phase.CONNECTING -> {
                    if (preReadyBytes + pcm.size > MAX_PRE_READY_BYTES) {
                        // The relay is too slow to go live for this
                        // dictation: abandon the stream (the one-shot
                        // fallback takes the full local capture).
                        Log.d(TAG, "stream outcome=unavailable reason=relay-slow")
                        val pending = outcome
                        phase = Phase.SETTLED
                        session?.cancel()
                        session = null
                        pending?.complete(
                            CloudTranscriptionOutcome.Unavailable(reason = "relay-slow"),
                        )
                    } else {
                        preReadyAudio += pcm
                        preReadyBytes += pcm.size
                    }
                }
                Phase.IDLE, Phase.SETTLED -> Unit
            }
        }
    }

    override fun requestFinish() {
        synchronized(lock) {
            when (phase) {
                Phase.LIVE -> session?.finish()
                Phase.CONNECTING -> finishWhenReady = true
                Phase.IDLE, Phase.SETTLED -> Unit
            }
        }
    }

    override fun cancel() {
        synchronized(lock) {
            if (phase == Phase.IDLE) return
            phase = Phase.IDLE
            session?.cancel()
            session = null
            // A cancelled stream leaves no outcome: the dictation was
            // discarded, so nothing awaits one.
            outcome = null
            preReadyAudio = mutableListOf()
            preReadyBytes = 0
            mutablePartial.value = null
        }
    }

    override suspend fun awaitOutcome(): CloudTranscriptionOutcome? {
        val pending = synchronized(lock) {
            if (phase == Phase.IDLE) null else outcome
        } ?: return null
        val result = withTimeoutOrNull(OUTCOME_TIMEOUT_MS) { pending.await() }
        synchronized(lock) {
            // Consumed exactly once, whatever the result: the retry path
            // must not see this stream again.
            if (outcome === pending) {
                outcome = null
                phase = Phase.IDLE
                if (result == null) {
                    // Timed out: tear the socket down here, since the
                    // reset above makes cancel() a no-op.
                    session?.cancel()
                }
                session = null
                mutablePartial.value = null
            }
        }
        if (result == null) {
            Log.d(TAG, "stream outcome=unavailable reason=stream-timeout")
            return CloudTranscriptionOutcome.Unavailable(reason = "stream-timeout")
        }
        return result
    }

    private val sessionListener = object : CloudStreamingGateway.Listener {
        override fun onReady(sessionId: String) {
            var toFinish = false
            synchronized(lock) {
                if (phase != Phase.CONNECTING) return
                phase = Phase.LIVE
                val live = session ?: run {
                    // The handle lands in begin() a moment later; it
                    // flushes the buffer when it does.
                    return
                }
                val buffered = preReadyAudio
                preReadyAudio = mutableListOf()
                preReadyBytes = 0
                buffered.forEach { frame -> live.sendAudio(frame) }
                toFinish = finishWhenReady
            }
            if (toFinish) {
                synchronized(lock) { session?.finish() }
            }
        }

        override fun onPartial(text: String) {
            synchronized(lock) {
                if (phase == Phase.LIVE) {
                    mutablePartial.value = text
                }
            }
        }

        override fun onFinal(text: String) {
            settle(CloudTranscriptionOutcome.Transcribed(text = text))
        }

        override fun onFailure(reason: String) {
            Log.d(TAG, "stream outcome=unavailable reason=$reason")
            settle(CloudTranscriptionOutcome.Unavailable(reason = reason))
        }
    }

    private fun settle(result: CloudTranscriptionOutcome) {
        synchronized(lock) {
            if (phase == Phase.SETTLED || phase == Phase.IDLE) return
            phase = Phase.SETTLED
            mutablePartial.value = null
            outcome?.complete(result)
        }
    }

    /**
     * The dictionary's canonical terms as recognition-biasing hints, in
     * the shape the relay accepts (its caps mirror the broker's): the
     * words themselves plus the replacement side of each correction.
     */
    private fun dictionaryKeywords(): List<String> {
        val current = dictionary.dictionary.value
        return (current.words + current.corrections.map { correction -> correction.replacement })
            .map { term -> term.trim() }
            .filter { term -> term.isNotEmpty() && term.length <= MAX_KEYWORD_CHARS }
            .distinct()
            .take(MAX_KEYWORDS)
    }

    private companion object {
        const val TAG: String = "FirebaseCloudStreaming"

        /**
         * Audio buffered while the relay session opens: about four
         * seconds. The provider enforces realtime pacing with only a
         * few seconds of headroom, so a longer pre-roll could never be
         * delivered legally; past the cap the stream is abandoned and
         * the fallback chain takes the full local capture.
         */
        const val MAX_PRE_READY_BYTES: Int = 128_000

        /** The relay answers a finish within seconds; this bounds the wait. */
        const val OUTCOME_TIMEOUT_MS: Long = 20_000L
        const val MAX_KEYWORDS: Int = 100
        const val MAX_KEYWORD_CHARS: Int = 64
    }
}
