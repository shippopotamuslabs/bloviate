package com.shippopotamus.bloviate.service

import android.os.SystemClock
import android.util.Log
import com.shippopotamus.bloviate.domain.diagnostics.CadenceCounters
import com.shippopotamus.bloviate.application.evaluator.StylingTextPostProcessor
import com.shippopotamus.bloviate.domain.evaluator.WaveformHistory
import com.shippopotamus.bloviate.domain.model.AutoFinishReason
import com.shippopotamus.bloviate.domain.model.EffectiveEngineResolver
import com.shippopotamus.bloviate.domain.model.InsertionResult
import com.shippopotamus.bloviate.domain.model.RecordingBarState
import com.shippopotamus.bloviate.domain.model.RecordingSessionState
import com.shippopotamus.bloviate.application.port.EnginePreferencePort
import com.shippopotamus.bloviate.application.port.ModelStorePort
import com.shippopotamus.bloviate.application.port.ParakeetModelStorePort
import com.shippopotamus.bloviate.application.port.RecordingSessionPort
import com.shippopotamus.bloviate.application.port.SendProgressPort
import com.shippopotamus.bloviate.application.port.SendStage
import com.shippopotamus.bloviate.application.port.TranscriptSinkPort
import com.shippopotamus.bloviate.application.port.TranscriptionEngine
import com.shippopotamus.bloviate.application.port.TranscriptionFallbackPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * State machine behind the recording bar (ENC-61): translates the recording
 * session's state (ENC-60) and the bar's button taps into [RecordingBarState]
 * for the overlay composition, and drives the send pipeline — stop →
 * transcribe (whole utterance, one pass) → [StylingTextPostProcessor]
 * styling (local chain, plus the LLM for AI styles when a key is stored) →
 * [TranscriptSinkPort] insertion (ENC-62). The bar shows Done only when the
 * sink reports the text actually inserted; a refused/failed insertion
 * surfaces Error.
 *
 * Interaction model (Sean's design, ENC-48): tap the mic bubble to start,
 * tap the bar's X to cancel, tap the bar's check to stop + transcribe.
 * There is no hold-to-talk. Recordings the session auto-finishes
 * (dead air, safety backstop) arrive on
 * [RecordingSessionPort.autoStoppedRecordings] and take the same send
 * path as a check tap, with the reason riding into Done.
 *
 * Failure keeps the stopped samples for one retry (`ARCHITECTURE_RULES.md`
 * §5.3): while the Error state is up, tapping the bubble re-runs the send
 * pipeline from the retained samples — no re-recording. The buffer clears
 * on success, when the Error window elapses, when the host field is left,
 * and after the single retry is spent.
 *
 * Done, Error, and NotStyled are transient: the controller returns them
 * to Idle on a timer ([DONE_DISPLAY_MS] / [ERROR_DISPLAY_MS] /
 * [NOT_STYLED_DISPLAY_MS]), and the overlay
 * composition reports its own display-window elapse through
 * [onTransientStateElapsed] as a backstop — whichever fires first wins.
 *
 * The host window hiding cancels an active recording and discards an
 * in-flight send only when a password field gained focus — above all,
 * nothing is ever produced for a password field. Any other host-hide
 * (a shade peek, a keyboard dismissal) finishes a live recording
 * through the stop path and lets a running send deliver or retain
 * (ENC-156).
 *
 * Owned by [BubbleOverlayService] for its lifetime; all collector and
 * pipeline jobs run on the service's scope, blocking stop/transcribe work
 * on [workDispatcher].
 */
class BubbleRecordingController(
    private val session: RecordingSessionPort,
    private val transcriptionEngine: TranscriptionEngine,
    private val stylingProcessor: StylingTextPostProcessor,
    private val transcriptSink: TranscriptSinkPort,
    private val enginePreference: EnginePreferencePort,
    private val whisperStore: ModelStorePort,
    private val parakeetStore: ParakeetModelStorePort,
    private val transcriptionFallback: TranscriptionFallbackPort,
    private val scope: CoroutineScope,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val doneDisplayMs: Long = DONE_DISPLAY_MS,
    private val errorDisplayMs: Long = ERROR_DISPLAY_MS,
    private val notStyledDisplayMs: Long = NOT_STYLED_DISPLAY_MS,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val isEngineWarming: () -> Boolean = { false },
) {

    /** Rolling amplitude window rendered by the bar's waveform. */
    val waveform: WaveformHistory = WaveformHistory()

    private val mutableBarState = MutableStateFlow<RecordingBarState>(RecordingBarState.Idle)

    /** The bar's current visual state; the overlay composition renders this. */
    val barState: StateFlow<RecordingBarState> = mutableBarState.asStateFlow()

    private var sessionCollectJob: Job? = null
    private var autoStopCollectJob: Job? = null
    private var pipelineJob: Job? = null
    private var resetJob: Job? = null

    /**
     * ENC-69 cadence instrumentation: whether the session stream is inside
     * a recording (drives [CadenceCounters.begin]/totals) and the job that
     * logs the per-second cadence summary while it runs.
     */
    private var cadenceRecordingSeen: Boolean = false
    private var cadenceJob: Job? = null

    /**
     * Monotonic tick for the current recording, published as
     * [RecordingBarState.Recording.frame]. Bumped on each publish (a new
     * elapsed tick), so successive bar states are always distinct even if
     * two publishes ever carried the same elapsed value. Reset whenever a
     * recording is (re)entered from Idle.
     */
    private var recordingFrame: Long = 0L

    /**
     * The stopped samples of a failed send, kept for the one retry tap
     * (§5.3). Null when there is nothing to retry.
     */
    private var retainedSamples: FloatArray? = null

    /**
     * ENC-155: whether this controller has seen an active recording the
     * send pipeline has not yet consumed. The bar state cannot answer
     * that — the session publishes Idle before the auto-finish emission
     * lands, so a session-first ordering parks the bar at Idle while the
     * auto-finished samples are still in flight. Gating the auto-finish
     * path on the bar alone is what silently dropped every other
     * auto-finished dictation.
     */
    private var recordingSeen: Boolean = false

    /**
     * ENC-155: samples already handed to (or through) the send pipeline,
     * by reference. An auto-finish arrives through two triggers — the
     * session's Idle (consumed via [RecordingSessionPort.stop]) and the
     * auto-stopped emission — carrying the same array and the same
     * reason; whichever lands second is the same recording, not a second
     * send. Cleared when the bar settles back to Idle.
     */
    private var finishedSamples: FloatArray? = null

    init {
        sessionCollectJob = scope.launch { collectSessionState() }
        autoStopCollectJob = scope.launch { collectAutoStopped() }
    }

    /**
     * Mic bubble tapped: start a recording, or flash the error state when
     * the session can't. While the Error state is up and a failed send's
     * samples are retained, the tap is the §5.3 retry instead — it re-runs
     * the pipeline from the retained samples (one retry only).
     *
     * While the engine is warming (ENC-126) the tap is a clean no-op:
     * no recording, no error, nothing queued — the bubble's warming
     * indication is the affordance until the engine is ready.
     */
    fun onBubbleTap() {
        if (isEngineWarming()) {
            Log.d(TAG, "Bubble tapped while the speech engine is warming; ignoring")
            return
        }
        val retained = retainedSamples
        if (mutableBarState.value == RecordingBarState.Error && retained != null) {
            Log.d(TAG, "Retrying the failed send from the retained recording")
            cancelResetJob()
            mutableBarState.update { RecordingBarState.Transcribing }
            pipelineJob = scope.launch {
                transcribeAndFinish(retained, stoppedAtMs = nowMs(), isRetry = true)
            }
            return
        }
        if (mutableBarState.value != RecordingBarState.Idle) return
        when (val sessionState = session.state.value) {
            is RecordingSessionState.Recording -> {
                // The bar fell behind the session (e.g. window re-shown mid-recording): resync.
                mutableBarState.update {
                    RecordingBarState.Recording(sessionState.elapsedMs, recordingFrame)
                }
            }
            RecordingSessionState.Idle -> {
                waveform.clear()
                session.start()
            }
            RecordingSessionState.Unavailable -> {
                Log.w(TAG, "Bubble tapped while the session is unavailable (model or microphone)")
                showError()
            }
        }
    }

    /** The bar's X tapped: discard the recording; nothing is transcribed or inserted. */
    fun onCancelTap() {
        if (mutableBarState.value !is RecordingBarState.Recording) return
        session.cancel()
        waveform.clear()
        recordingSeen = false
        finishedSamples = null
        mutableBarState.update { RecordingBarState.Idle }
        Log.d(TAG, "Recording cancelled from the bar; buffered audio discarded by the user")
    }

    /** The bar's check tapped: stop the recording and run the send pipeline. */
    fun onSendTap() {
        if (mutableBarState.value !is RecordingBarState.Recording) return
        cancelResetJob()
        recordingSeen = false
        mutableBarState.update { RecordingBarState.Transcribing }
        pipelineJob = scope.launch {
            try {
                val result = withContext(workDispatcher) { session.stop() }
                finishedSamples = result.samples
                transcribeAndFinish(result.samples, stoppedAtMs = nowMs(), autoFinish = result.autoFinish)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.w(TAG, "Could not stop the recording for transcription", exception)
                showError()
            }
        }
    }

    /**
     * The bubble window is going away (field focus lost — critically, a
     * password field may have gained it).
     *
     * ENC-156: only a genuine password-field focus ([isPasswordFocus])
     * cancels an active recording and discards an in-flight send —
     * captured audio is never silently discarded on any other path. A
     * non-password hide (a notification-shade peek, a keyboard
     * dismissal the exemption did not cover) finishes a live recording
     * through the same stop path as a check tap and lets a running
     * send deliver or retain: the transcript lands, or the samples
     * stay available for one retry tap. A retained retry belongs to
     * the password field's predecessor only in the password case; a
     * non-password hide keeps it, and the sink still refuses to insert
     * into a password field, so a retry can never leak text there.
     */
    fun onHostHidden(isPasswordFocus: Boolean) {
        cancelResetJob()
        if (isPasswordFocus) {
            // A retained retry belongs to the field that was just left;
            // from a password focus it must never fire anywhere else.
            retainedSamples = null
            recordingSeen = false
            finishedSamples = null
            when (mutableBarState.value) {
                is RecordingBarState.Recording -> {
                    session.cancel()
                    waveform.clear()
                    Log.d(TAG, "Host hidden by a password field while recording; recording cancelled")
                }
                RecordingBarState.Transcribing,
                RecordingBarState.Polishing,
                -> {
                    pipelineJob?.cancel()
                    Log.d(TAG, "Host hidden by a password field while sending; transcript discarded with reason: password focus")
                }
                RecordingBarState.Idle,
                is RecordingBarState.Done,
                is RecordingBarState.NotStyled,
                RecordingBarState.CloudFellBack,
                RecordingBarState.Error,
                -> Unit
            }
            mutableBarState.update { RecordingBarState.Idle }
            return
        }
        when (val bar = mutableBarState.value) {
            is RecordingBarState.Recording -> {
                waveform.clear()
                mutableBarState.update { RecordingBarState.Transcribing }
                Log.d(TAG, "Host hidden by a non-password cause while recording; finishing via stop()")
                pipelineJob = scope.launch {
                    try {
                        val result = withContext(workDispatcher) { session.stop() }
                        recordingSeen = false
                        finishedSamples = result.samples
                        transcribeAndFinish(
                            result.samples,
                            stoppedAtMs = nowMs(),
                            autoFinish = result.autoFinish,
                        )
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: Exception) {
                        recordingSeen = false
                        Log.w(TAG, "Non-password hide found no samples to send; returning to idle", exception)
                        mutableBarState.update { RecordingBarState.Idle }
                    }
                }
            }
            RecordingBarState.Transcribing,
            RecordingBarState.Polishing,
            -> {
                Log.d(TAG, "Host hidden by a non-password cause while sending; letting the send finish")
            }
            RecordingBarState.Error -> {
                Log.d(TAG, "Host hidden by a non-password cause during the error window; keeping the retained retry")
            }
            RecordingBarState.Idle,
            is RecordingBarState.Done,
            is RecordingBarState.NotStyled,
            RecordingBarState.CloudFellBack,
            -> {
                Log.d(TAG, "Host hidden by a non-password cause while the bar is $bar")
                mutableBarState.update { RecordingBarState.Idle }
            }
        }
    }

    /** Memory pressure (TRANSCRIPTION_RULES §4): the waveform history is a releasable cache. */
    fun onLowMemory() {
        waveform.clear()
    }

    /**
     * The Done/Error display window has elapsed, reported by the overlay
     * composition's own effect (ENC-65). The controller's timer
     * ([scheduleReset]) is the primary return path; the composition calls
     * this as a backstop so a transient state can never be stranded on the
     * bubble if the controller's timer is ever swallowed by the overlay's
     * lifecycle. Whichever fires first wins — the transition is guarded,
     * so the second call is a no-op.
     */
    fun onTransientStateElapsed() {
        cancelResetJob()
        returnToIdleIfTransient()
    }

    /** Cancels all collectors and in-flight work; the owning service is going away. */
    fun shutdown() {
        sessionCollectJob?.cancel()
        autoStopCollectJob?.cancel()
        pipelineJob?.cancel()
        cancelResetJob()
        stopCadenceSummary()
    }

    private suspend fun collectSessionState() {
        session.state.collect { state ->
            when (state) {
                is RecordingSessionState.Recording -> {
                    CadenceCounters.sessionReceipt() // ENC-69 cadence counters (L2r)
                    if (!cadenceRecordingSeen) {
                        cadenceRecordingSeen = true
                        CadenceCounters.begin(nowMs())
                        startCadenceSummary()
                    }
                    recordingSeen = true
                    // The levels must keep updating on every session update:
                    // the waveform Canvas reads them through its deferred
                    // lambda at draw time. The return value is deliberately
                    // ignored — see the publish gate below.
                    waveform.record(state.amplitude)
                    val bar = mutableBarState.value
                    if (bar == RecordingBarState.Idle) {
                        // (Re)entering the bar: start the redraw tick.
                        recordingFrame = 1L
                        mutableBarState.update {
                            RecordingBarState.Recording(state.elapsedMs, recordingFrame)
                        }
                        CadenceCounters.barPublish() // ENC-69 cadence counters (L2p)
                    } else if (bar is RecordingBarState.Recording &&
                        state.elapsedMs / 1_000 != bar.elapsedMs / 1_000
                    ) {
                        // Publish only when the DISPLAYED second changes.
                        // Session elapsed advances per ~33ms amplitude
                        // window, so gating on any elapsed change still
                        // republishes at ~30 Hz (ENC-162): each republish
                        // recomposes the overlay mid-drag and corrupts
                        // pointer deltas (drag jitter), while the m:ss
                        // readout cannot show a finer change anyway.
                        // Waveform changes must NOT republish — the Canvas
                        // self-paces its redraw at display rate via its own
                        // frame clock, re-reading the levels above without
                        // any republish. In settled silence the elapsed
                        // stops advancing, so the bar rests (ENC-69).
                        recordingFrame += 1
                        mutableBarState.update {
                            RecordingBarState.Recording(state.elapsedMs, recordingFrame)
                        }
                        CadenceCounters.barPublish() // ENC-69 cadence counters (L2p)
                    }
                }
                RecordingSessionState.Idle,
                RecordingSessionState.Unavailable,
                -> {
                    if (cadenceRecordingSeen) {
                        cadenceRecordingSeen = false
                        stopCadenceSummary()
                        Log.d(TAG, CadenceCounters.totalsLine())
                        CadenceCounters.end()
                    }
                    // ENC-155: the session ended under a live bar the bar's
                    // buttons did not stop — an auto-finish (dead air or
                    // the safety backstop), or a capture failure. That is
                    // the SAME single finish path as a check tap: pull the
                    // stopped samples via stop() (for an auto-finish, the
                    // trimmed samples the auto-stopped emission also
                    // carries, with the reason attached) and run the send
                    // pipeline. Falling straight back to Idle here is what
                    // silently dropped auto-finished dictations whenever
                    // this collector won the race against the emission.
                    if (mutableBarState.value is RecordingBarState.Recording) {
                        waveform.clear()
                        cancelResetJob()
                        mutableBarState.update { RecordingBarState.Transcribing }
                        pipelineJob = scope.launch {
                            try {
                                val result = withContext(workDispatcher) { session.stop() }
                                recordingSeen = false
                                finishedSamples = result.samples
                                Log.d(TAG, "Session ended under a live bar; sending via stop()")
                                transcribeAndFinish(
                                    result.samples,
                                    stoppedAtMs = nowMs(),
                                    autoFinish = result.autoFinish,
                                )
                            } catch (exception: CancellationException) {
                                throw exception
                            } catch (exception: Exception) {
                                recordingSeen = false
                                Log.w(
                                    TAG,
                                    "Session ended without samples while recording " +
                                        "(cancelled); nothing to transcribe",
                                    exception,
                                )
                                mutableBarState.update { RecordingBarState.Idle }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * ENC-69 cadence instrumentation: once a second while the session
     * records, log the per-layer counts (see [CadenceCounters]). Pure
     * observation — the job publishes nothing and touches no state.
     */
    private fun startCadenceSummary() {
        if (cadenceJob != null) return
        cadenceJob = scope.launch {
            while (currentCoroutineContext().isActive) {
                delay(CadenceCounters.SUMMARY_INTERVAL_MS)
                CadenceCounters.summaryLineIfDue(nowMs())?.let { line -> Log.d(TAG, line) }
            }
        }
    }

    private fun stopCadenceSummary() {
        cadenceJob?.cancel()
        cadenceJob = null
    }

    /**
     * ENC-155: the auto-finish trigger. An auto-finished recording
     * reaches transcription unconditionally — the gate is the pipeline,
     * never the bar state. The session publishes Idle before this
     * emission lands, so a session-first ordering parks the bar at
     * [RecordingBarState.Transcribing] (via [collectSessionState]'s
     * stop path) while these samples are still in flight; that arrival
     * carries the same array and the same reason — not a second send.
     * Every outcome is logged; silently discarding captured audio from
     * this path is impossible.
     */
    private suspend fun collectAutoStopped() {
        session.autoStoppedRecordings.collect { result ->
            if (result.samples === finishedSamples) {
                Log.d(TAG, "Duplicate auto-finished emission for samples already in the send path; ignoring")
                return@collect
            }
            val bar = mutableBarState.value
            if (bar is RecordingBarState.Transcribing || bar is RecordingBarState.Polishing) {
                Log.w(TAG, "Auto-finished recording arrived while a send is already running; ignoring the duplicate")
                return@collect
            }
            if (bar.isSettledOutcome()) {
                Log.w(TAG, "Auto-finished recording arrived after the send finished; ignoring")
                return@collect
            }
            if (bar is RecordingBarState.Recording || recordingSeen) {
                Log.d(TAG, "Auto-finish (${result.autoFinish}); sending the auto-stopped recording")
                recordingSeen = false
                finishedSamples = result.samples
                cancelResetJob()
                mutableBarState.update { RecordingBarState.Transcribing }
                pipelineJob = scope.launch {
                    transcribeAndFinish(result.samples, stoppedAtMs = nowMs(), autoFinish = result.autoFinish)
                }
            } else {
                Log.w(TAG, "Auto-finished recording arrived with no active recording; ignoring")
            }
        }
    }

    /**
     * The send pipeline: transcribe → style → insert. Done is shown only
     * when the sink reports the text inserted (or nothing insertable
     * remained after cleanup). Any failure keeps [samples] for the one
     * retry tap — unless this run already is the retry — and shows Error.
     *
     * Stop→insert latency (the Phase 2 exit metric) is logged from
     * [stoppedAtMs], captured the moment `session.stop()` returned. A/B
     * telemetry (ENC-54): every transcription also logs the engine that ran
     * — the **effective** engine, resolved at send time through
     * `EffectiveEngineResolver` (the preference, or the fallback while the
     * preferred model is not Ready), which is the engine the bound
     * `TranscriptionEngine` delegates to — the audio length, the engine
     * time, and a short output preview, so Whisper vs Parakeet can be
     * compared from logcat alone.
     */
    private suspend fun transcribeAndFinish(
        samples: FloatArray,
        stoppedAtMs: Long,
        isRetry: Boolean = false,
        autoFinish: AutoFinishReason? = null,
    ) {
        try {
            // BLO-237: drop any fallback reason a previous failed send
            // left unconsumed — the notice below must describe THIS
            // send's transcription, never an earlier one.
            transcriptionFallback.consumeFallbackReason()
            val engineName = (
                EffectiveEngineResolver.resolve(
                    preference = enginePreference.selectedEngine.value,
                    whisperState = whisperStore.state.value,
                    parakeetState = parakeetStore.state.value,
                ) ?: enginePreference.selectedEngine.value
                ).name
            val rawTranscript = withContext(workDispatcher) {
                val transcribeStartMs = nowMs()
                val raw = transcriptionEngine.transcribe(samples)
                Log.d(
                    TAG,
                    "transcription engine=$engineName" +
                        " audioMs=${samples.size * MS_PER_SECOND / SAMPLE_RATE_HZ}" +
                        " transcribeMs=${nowMs() - transcribeStartMs}" +
                        " text=${raw.take(TRANSCRIPT_PREVIEW_CHARS)}",
                )
                raw
            }
            // BLO-237: did this send's transcription fall back from
            // cloud to on-device? Consumed exactly once per send; the
            // insert outcome below decides whether the bubble names it.
            val cloudFallbackReason = transcriptionFallback.consumeFallbackReason()
            if (cloudFallbackReason != null) {
                Log.d(TAG, "send transcribed on-device after cloud fallback reason=$cloudFallbackReason")
            }
            val transcribedAtMs = nowMs()
            val styled = withContext(workDispatcher) {
                stylingProcessor.process(
                    rawTranscript,
                    progress = SendProgressPort { stage -> onSendStage(stage) },
                )
            }
            Log.d(
                TAG,
                "style id=${styled.styleId} llmMs=${styled.llmMs ?: "-"} fellBack=${styled.fellBack}" +
                    " reason=${styled.fellBackReason ?: "-"} styledChars=${styled.text.length}" +
                    " model=${styled.model ?: "-"} provider=${styled.provider ?: "-"}",
            )
            val cleaned = styled.text
            if (cleaned.isBlank()) {
                Log.d(TAG, "Transcript was empty after cleanup; nothing to insert")
                retainedSamples = null
                showDone(autoFinish = autoFinish)
                return
            }
            val result = transcriptSink.onTranscript(cleaned)
            val insertedAtMs = nowMs()
            Log.d(
                TAG,
                "stop->insert latencyMs=${insertedAtMs - stoppedAtMs} engine=$engineName " +
                    "(transcribeMs=${transcribedAtMs - stoppedAtMs}, insertMs=${insertedAtMs - transcribedAtMs})",
            )
            when (result) {
                is InsertionResult.Inserted -> {
                    retainedSamples = null
                    // BLO-237: a cloud transcription fallback is named
                    // first — it explains both the slow send and the
                    // on-device result. It outranks the style notice:
                    // one pill per send, and this is the bigger fact.
                    if (cloudFallbackReason != null) {
                        showCloudFellBack()
                    } else {
                        // BLO-147: the raw text is in the field either
                        // way — but when styling fell back for an
                        // entitlement or sign-in cause, the bubble names
                        // it instead of the plain Done check. Transport
                        // trouble stays silent.
                        val notice = if (styled.fellBack) {
                            styleFallbackNotice(styled.fellBackReason)
                        } else {
                            null
                        }
                        if (notice != null) {
                            showNotStyled(notice)
                        } else {
                            showDone(autoFinish = autoFinish)
                        }
                    }
                }
                is InsertionResult.Refused -> {
                    Log.w(TAG, "Insertion refused: ${result.reason}")
                    retainForRetry(samples, isRetry)
                    showError()
                }
                is InsertionResult.Failed -> {
                    Log.w(TAG, "Insertion failed: ${result.detail}")
                    retainForRetry(samples, isRetry)
                    showError()
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.w(TAG, "Transcription failed; the recording is kept for one retry tap", exception)
            retainForRetry(samples, isRetry)
            showError()
        }
    }

    /**
     * Stage transitions reported by the send pipeline (ENC-76): the bar
     * names the stage it is in, so the flip to
     * [RecordingBarState.Polishing] lands the moment the styling stage
     * commits to its LLM call. Guarded to the transcribing window — a
     * stray report after the pipeline has moved on changes nothing.
     */
    private fun onSendStage(stage: SendStage) {
        if (stage == SendStage.POLISHING && mutableBarState.value == RecordingBarState.Transcribing) {
            mutableBarState.update { RecordingBarState.Polishing }
        }
    }

    /** Keeps [samples] for the retry tap, unless this run already spent the one retry. */
    private fun retainForRetry(samples: FloatArray, isRetry: Boolean) {
        if (isRetry) {
            retainedSamples = null
            Log.d(TAG, "The one retry is spent; discarding ${samples.size} samples with reason: retry consumed")
        } else {
            retainedSamples = samples
            Log.d(TAG, "Send failed; retaining ${samples.size} samples for one retry tap")
        }
    }

    private fun showDone(autoFinish: AutoFinishReason? = null) {
        mutableBarState.update { RecordingBarState.Done(autoFinish = autoFinish) }
        Log.d(TAG, "Send finished; showing Done (autoFinish=$autoFinish)")
        scheduleReset(doneDisplayMs)
    }

    private fun showError() {
        mutableBarState.update { RecordingBarState.Error }
        scheduleReset(errorDisplayMs)
    }

    /**
     * BLO-147: the insert landed but the style pass fell back for a
     * [notice] cause. Same transient shape as [showDone], with a longer
     * window — the pill carries a sentence, not a check, so it stays up
     * long enough to read.
     */
    private fun showNotStyled(notice: RecordingBarState.StyleFallbackNotice) {
        mutableBarState.update { RecordingBarState.NotStyled(notice) }
        Log.d(TAG, "Send finished unstyled; showing the fallback notice ($notice)")
        scheduleReset(notStyledDisplayMs)
    }

    /**
     * BLO-237: the insert landed, but cloud transcription failed and
     * the on-device engine did the work. Same transient pill shape as
     * [showNotStyled] — the pill carries a sentence, so it gets the
     * longer window too.
     */
    private fun showCloudFellBack() {
        mutableBarState.update { RecordingBarState.CloudFellBack }
        Log.d(TAG, "Send finished on-device after a cloud fallback; showing the fallback notice")
        scheduleReset(notStyledDisplayMs)
    }

    /** Done/Error are transient: fall back to the mic bubble after their display window. */
    private fun scheduleReset(delayMs: Long) {
        cancelResetJob()
        resetJob = scope.launch {
            delay(delayMs)
            returnToIdleIfTransient()
        }
    }

    /**
     * The post-send outcome states: the send is over and its pill is
     * only showing — Done, the two fallback notices (BLO-147, BLO-237),
     * and Error. A settled bar ignores late auto-finish emissions and
     * returns to Idle when its display window elapses.
     */
    private fun RecordingBarState.isSettledOutcome(): Boolean = when (this) {
        is RecordingBarState.Done,
        is RecordingBarState.NotStyled,
        RecordingBarState.CloudFellBack,
        RecordingBarState.Error,
        -> true
        else -> false
    }

    /** Transient states (Done/Error) fall back to the mic bubble; anything else is left alone. */
    private fun returnToIdleIfTransient() {
        val bar = mutableBarState.value
        if (bar.isSettledOutcome()) {
            if (bar == RecordingBarState.Error) {
                // The retry window has closed; the retained buffer's
                // lifetime (§5.3: "long enough for one retry tap") is over.
                retainedSamples = null
                Log.d(TAG, "Error window elapsed; discarding the retained retry with reason: window elapsed")
            }
            recordingSeen = false
            finishedSamples = null
            mutableBarState.update { RecordingBarState.Idle }
        }
    }

    private fun cancelResetJob() {
        resetJob?.cancel()
        resetJob = null
    }

    private companion object {
        const val TAG: String = "BubbleOverlay"

        /** Capture rate of the session layer; converts sample counts to audio milliseconds. */
        const val SAMPLE_RATE_HZ: Long = 16_000L
        const val MS_PER_SECOND: Long = 1_000L

        /** A/B telemetry: how much of each raw transcript the debug log previews. */
        const val TRANSCRIPT_PREVIEW_CHARS: Int = 40
        const val DONE_DISPLAY_MS: Long = 1_200L
        const val ERROR_DISPLAY_MS: Long = 1_500L

        /**
         * Display window for the [RecordingBarState.NotStyled] pill
         * (BLO-147): longer than Done — the pill carries a sentence, not
         * a check, so it stays up long enough to read.
         */
        const val NOT_STYLED_DISPLAY_MS: Long = 3_000L

        /**
         * Maps a style fallback reason onto the notice the bubble shows
         * (BLO-147). Only entitlement and sign-in causes surface — every
         * other reason (transport trouble, quota, unknown codes) stays
         * silent on Done, so a transient outage never nags.
         */
        fun styleFallbackNotice(reason: String?): RecordingBarState.StyleFallbackNotice? =
            when (reason) {
                "permission-denied" ->
                    RecordingBarState.StyleFallbackNotice.SUBSCRIPTION_REQUIRED
                "no-auth" ->
                    RecordingBarState.StyleFallbackNotice.SIGN_IN_REQUIRED
                else -> null
            }
    }
}
