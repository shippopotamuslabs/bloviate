package com.shippopotamus.bloviate.data

import android.util.Log
import com.shippopotamus.bloviate.application.port.AuthSessionPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionTelemetryPort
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
 * the engine consumes via [awaitOutcome]. Listener callbacks are bound
 * to the stream's generation: a stale session's late callback can never
 * settle a newer stream. Any failure — unreachable relay, rejected
 * caller, provider error — settles as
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
    private val telemetry: CloudTranscriptionTelemetryPort,
    private val scope: CoroutineScope,
) : CloudStreamingPort {

    private enum class Phase { IDLE, CONNECTING, LIVE, SETTLED }

    private val lock = Any()
    private var phase: Phase = Phase.IDLE
    private var generation: Int = 0
    private var session: CloudStreamingGateway.Session? = null
    private var outcome: CompletableDeferred<CloudTranscriptionOutcome>? = null
    private var preReadyAudio: MutableList<ByteArray> = mutableListOf()
    private var preReadyBytes: Int = 0
    private var finishWhenReady: Boolean = false

    private val mutablePartial = MutableStateFlow<String?>(null)
    override val partialText: StateFlow<String?> = mutablePartial.asStateFlow()

    override fun begin() {
        val gen: Int
        synchronized(lock) {
            if (phase != Phase.IDLE) {
                // A stale stream from an earlier dictation can never
                // block this one: abandon it (its outcome completes as
                // replaced) and start fresh.
                Log.d(TAG, "stream begin outcome=replaced reason=stale-stream")
                teardownLocked()
            }
            phase = Phase.CONNECTING
            generation += 1
            gen = generation
            outcome = CompletableDeferred()
            resetBuffersLocked()
            mutablePartial.value = null
        }
        scope.launch {
            try {
                if (auth.ensureSignedIn() == null) {
                    settle(gen, CloudTranscriptionOutcome.Unavailable(reason = "no-auth"))
                    return@launch
                }
                val opened = gateway.openSession(dictionaryKeywords(), listenerFor(gen))
                var unwanted = false
                synchronized(lock) {
                    if (gen != generation || phase == Phase.IDLE || phase == Phase.SETTLED) {
                        // Cancelled or settled while connecting: the
                        // session is unwanted; tear it down.
                        unwanted = true
                    } else {
                        session = opened
                        if (phase == Phase.LIVE) {
                            // Ready raced the handle: flush under the
                            // lock so no live offer can overtake the
                            // buffered audio.
                            flushAndFinishLocked()
                        }
                    }
                }
                if (unwanted) {
                    opened.cancel()
                    return@launch
                }
            } catch (exception: CloudStreamingException) {
                Log.d(TAG, "stream open outcome=unavailable reason=${exception.reason}")
                settle(gen, CloudTranscriptionOutcome.Unavailable(reason = exception.reason))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                Log.d(TAG, "stream open outcome=unavailable reason=transport-error", exception)
                settle(gen, CloudTranscriptionOutcome.Unavailable(reason = "transport-error"))
            }
        }
    }

    override fun offer(samples: FloatArray) {
        if (samples.isEmpty()) return
        // The session offers chunks only for a stream it began; with no
        // live stream the offer must cost nothing — not even an encode.
        synchronized(lock) {
            if (phase == Phase.IDLE || phase == Phase.SETTLED) return
        }
        val pcm = WavEncoder.encodePcm16(samples)
        synchronized(lock) {
            when (phase) {
                Phase.LIVE -> {
                    val live = session
                    if (live != null) {
                        live.sendAudio(pcm)
                    } else {
                        // Ready arrived but the handle has not landed:
                        // buffer, begin() flushes when it stores it.
                        bufferPreReadyLocked(pcm)
                    }
                }
                Phase.CONNECTING -> bufferPreReadyLocked(pcm)
                Phase.IDLE, Phase.SETTLED -> Unit
            }
        }
    }

    override fun requestFinish() {
        synchronized(lock) {
            when (phase) {
                Phase.LIVE -> {
                    val live = session
                    if (live != null) {
                        live.finish()
                    } else {
                        finishWhenReady = true
                    }
                }
                Phase.CONNECTING -> finishWhenReady = true
                Phase.IDLE, Phase.SETTLED -> Unit
            }
        }
    }

    override fun cancel() {
        synchronized(lock) {
            if (phase == Phase.IDLE) return
            teardownLocked()
        }
    }

    override suspend fun awaitOutcome(): CloudTranscriptionOutcome? {
        val pending = synchronized(lock) {
            if (phase == Phase.IDLE) null else outcome
        } ?: return null
        val result = try {
            withTimeoutOrNull(OUTCOME_TIMEOUT_MS) { pending.await() }
        } catch (cancellation: CancellationException) {
            // The caller went away mid-await: consume the stream so its
            // outcome can never leak into the next dictation.
            consume(pending)
            throw cancellation
        }
        consume(pending)
        if (result == null) {
            Log.d(TAG, "stream outcome=unavailable reason=stream-timeout")
            telemetry.recordStreamUnavailable("stream-timeout")
            return CloudTranscriptionOutcome.Unavailable(reason = "stream-timeout")
        }
        return result
    }

    /** Consumes [pending] exactly once and tears the session down. */
    private fun consume(pending: CompletableDeferred<CloudTranscriptionOutcome>) {
        synchronized(lock) {
            if (outcome === pending) {
                teardownLocked()
            }
        }
    }

    /**
     * The one full teardown: bumps the generation (inerting the dying
     * session's late callbacks), completes any pending outcome as
     * replaced so no awaiter strands, cancels the session, and resets
     * every per-stream field. Caller holds [lock].
     */
    private fun teardownLocked() {
        generation += 1
        phase = Phase.IDLE
        outcome?.complete(CloudTranscriptionOutcome.Unavailable(reason = "stream-replaced"))
        outcome = null
        session?.cancel()
        session = null
        resetBuffersLocked()
        mutablePartial.value = null
    }

    private fun listenerFor(gen: Int): CloudStreamingGateway.Listener =
        object : CloudStreamingGateway.Listener {
            override fun onReady(sessionId: String) {
                synchronized(lock) {
                    if (gen != generation || phase != Phase.CONNECTING) return
                    phase = Phase.LIVE
                    // If the handle has not landed yet, begin() runs
                    // the same flush when it stores it.
                    if (session != null) {
                        flushAndFinishLocked()
                    }
                }
            }

            override fun onPartial(text: String) {
                synchronized(lock) {
                    if (gen == generation && phase == Phase.LIVE) {
                        mutablePartial.value = text
                    }
                }
            }

            override fun onFinal(text: String) {
                settle(gen, CloudTranscriptionOutcome.Transcribed(text = text))
            }

            override fun onFailure(reason: String) {
                Log.d(TAG, "stream outcome=unavailable reason=$reason")
                settle(gen, CloudTranscriptionOutcome.Unavailable(reason = reason))
            }
        }

    private fun settle(gen: Int, result: CloudTranscriptionOutcome) {
        synchronized(lock) {
            settleLocked(gen, result)
        }
    }

    /** The settle transition. Caller holds [lock]. */
    private fun settleLocked(gen: Int, result: CloudTranscriptionOutcome) {
        if (gen != generation) return
        if (phase == Phase.SETTLED || phase == Phase.IDLE) return
        phase = Phase.SETTLED
        mutablePartial.value = null
        // BLO-236: a stream that settles unavailable died somewhere —
        // its reason code leaves the device so the silent route into
        // the fallback chain is diagnosable without adb. The telemetry
        // port is fail-safe by contract, so calling it under the lock
        // can never throw into the settle.
        if (result is CloudTranscriptionOutcome.Unavailable) {
            telemetry.recordStreamUnavailable(result.reason)
        }
        outcome?.complete(result)
    }

    /**
     * Flushes the pre-ready buffer into the stored session and honors
     * a finish requested before the session could take it — under the
     * lock, so no live offer can overtake the buffered audio. Caller
     * holds [lock]; the session handle must be stored.
     */
    private fun flushAndFinishLocked() {
        val live = session ?: return
        drainPreReadyLocked().forEach { frame -> live.sendAudio(frame) }
        if (finishWhenReady) {
            finishWhenReady = false
            live.finish()
        }
    }

    /**
     * Buffers one frame while the session is not ready to take it.
     * Past the cap the stream is abandoned (the relay is too slow to go
     * live for this dictation) and the fallback chain takes the full
     * local capture. Caller holds [lock].
     */
    private fun bufferPreReadyLocked(pcm: ByteArray) {
        if (preReadyBytes + pcm.size > MAX_PRE_READY_BYTES) {
            Log.d(TAG, "stream outcome=unavailable reason=relay-slow")
            settleLocked(generation, CloudTranscriptionOutcome.Unavailable(reason = "relay-slow"))
            session?.cancel()
            session = null
            return
        }
        preReadyAudio += pcm
        preReadyBytes += pcm.size
    }

    /** Takes the buffered frames and resets the buffer. Caller holds [lock]. */
    private fun drainPreReadyLocked(): List<ByteArray> {
        val buffered = preReadyAudio
        preReadyAudio = mutableListOf()
        preReadyBytes = 0
        return buffered
    }

    /** Resets the pre-ready buffer and the finish flag. Caller holds [lock]. */
    private fun resetBuffersLocked() {
        preReadyAudio = mutableListOf()
        preReadyBytes = 0
        finishWhenReady = false
    }

    /**
     * The dictionary's canonical terms in the shape the relay accepts
     * (its caps mirror the broker's): at most [MAX_KEYWORDS], each at
     * most [MAX_KEYWORD_CHARS] characters — an over-length entry is
     * dropped rather than poisoning every call.
     */
    private fun dictionaryKeywords(): List<String> =
        shapedDictionaryKeywords(dictionary)
            .filter { term -> term.length <= MAX_KEYWORD_CHARS }
            .take(MAX_KEYWORDS)

    private companion object {
        const val TAG: String = "FirebaseCloudStreaming"

        /**
         * Audio buffered while the relay session opens: sixteen
         * seconds of 16 kHz PCM16 (512,000 bytes at 32,000 bytes/sec).
         *
         * The budget is sized from the measured worst-case
         * time-to-ready, not from the happy path (BLO-237, root-caused
         * from the Dec 18, 2026 field failure): a cold Cloud Run relay
         * took ~3.5 s from upgrade request to startup probe, relay
         * auth + quota ~1.2 s, token fetches ~1 s, and the relay waits
         * up to 10 s for the Meta handshake ack (its ACK_TIMEOUT_MS)
         * before it may signal ready — ~16 s end to end. The old
         * 4-second cap (128,000 bytes) therefore abandoned every
         * cold-start stream deterministically: on Dec 18 the buffer
         * crossed the cap ~4.0 s after capture start and the client
         * cancelled a session the relay had created only 1.6 s earlier,
         * leaving the dictation to the one-shot + local fallback chain.
         *
         * The flush is legal for the same reason the relay's own
         * pre-ack buffer is (MAX_PRE_ACK_BYTES, ~10 s): the session
         * runs in PUSH_TO_TALK mode, so the pre-roll is a delimited
         * turn buffer, not live audio racing ahead of realtime.
         * Past the cap the stream is still abandoned and the fallback
         * chain takes the full local capture.
         */
        const val MAX_PRE_READY_BYTES: Int = 512_000

        /** The relay answers a finish within seconds; this bounds the wait. */
        const val OUTCOME_TIMEOUT_MS: Long = 20_000L
        const val MAX_KEYWORDS: Int = 100
        const val MAX_KEYWORD_CHARS: Int = 64
    }
}
