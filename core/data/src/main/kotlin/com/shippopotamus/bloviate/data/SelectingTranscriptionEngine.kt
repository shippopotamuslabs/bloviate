package com.shippopotamus.bloviate.data

import android.util.Log
import com.shippopotamus.bloviate.domain.model.DictationEngine
import com.shippopotamus.bloviate.domain.model.EffectiveEngineResolver
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import com.shippopotamus.bloviate.application.port.CloudTranscriptionTelemetryPort
import com.shippopotamus.bloviate.application.port.EnginePreferencePort
import com.shippopotamus.bloviate.application.port.TranscriptionFallbackPort
import com.shippopotamus.bloviate.application.port.ModelStorePort
import com.shippopotamus.bloviate.application.port.ParakeetModelStorePort
import com.shippopotamus.bloviate.application.port.ProcessingModePreferencePort
import com.shippopotamus.bloviate.application.port.TranscriptionEngine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one bound [TranscriptionEngine]: delegates every call by the
 * persisted processing mode, resolved **at call time** — so flipping the
 * Setup toggle takes effect on the next dictation with no re-wiring
 * (`contracts/TRANSCRIPTION_RULES.md` §6 — engine choice is a
 * model-manager decision, never a call-site branch).
 *
 * On-device, delegation goes to the **effective** local engine through
 * [EffectiveEngineResolver] — the preference while its model is Ready,
 * otherwise the other engine while *its* model is Ready. When neither
 * model is Ready the session is Unavailable and no call should arrive;
 * delegation then targets the preferred engine, whose own load gate
 * produces the failure — the pre-fallback behavior.
 *
 * In cloud mode (BLO-234, opt-in), delegation goes to the cloud engine,
 * and any [CloudTranscriptionUnavailableException] from it falls back to
 * the effective local engine with the same samples while a local model
 * is Ready. With no local model Ready there is nothing to fall back to,
 * so the cloud failure itself surfaces — the caller's standard retry
 * keeps the audio, and a retry once the cloud answers transcribes it.
 * The session layer gates dictation on the same resolution (via
 * [SelectedModelStore] plus the mode preference), so the engine
 * delegated to here is always the one availability promised.
 *
 * [release] releases **both** local engines: under memory pressure,
 * whichever context is warm must go, even if it is not the effective one.
 * [isWarm] reports the engine the current mode would use — that is the
 * one the overlay service warms.
 */
@Singleton
class SelectingTranscriptionEngine @Inject constructor(
    private val whisperEngine: OnDeviceWhisperTranscriptionEngine,
    private val parakeetEngine: ParakeetTranscriptionEngine,
    private val cloudEngine: MetaCloudTranscriptionEngine,
    private val enginePreference: EnginePreferencePort,
    private val modePreference: ProcessingModePreferencePort,
    private val whisperStore: ModelStorePort,
    private val parakeetStore: ParakeetModelStorePort,
    private val telemetry: CloudTranscriptionTelemetryPort,
    private val fallback: TranscriptionFallbackPort,
) : TranscriptionEngine {

    override val mode: ProcessingMode
        get() = modePreference.selectedMode.value

    private fun selected(): TranscriptionEngine =
        when (effectiveEngine()) {
            DictationEngine.WHISPER -> whisperEngine
            DictationEngine.PARAKEET -> parakeetEngine
        }

    /** The engine the next call delegates to: effective, or the preference while nothing is Ready. */
    private fun effectiveEngine(): DictationEngine =
        EffectiveEngineResolver.resolve(
            preference = enginePreference.selectedEngine.value,
            whisperState = whisperStore.state.value,
            parakeetState = parakeetStore.state.value,
        ) ?: enginePreference.selectedEngine.value

    override suspend fun warmUp() {
        if (mode == ProcessingMode.CLOUD) {
            // The cloud half of the warm-up is the status probe; the
            // local fallback warms too, while one of its models is Ready.
            cloudEngine.warmUp()
            if (hasReadyLocalModel()) selected().warmUp()
        } else {
            selected().warmUp()
        }
    }

    override suspend fun transcribe(samples: FloatArray): String {
        if (mode != ProcessingMode.CLOUD) return selected().transcribe(samples)
        return try {
            cloudEngine.transcribe(samples)
        } catch (exception: CloudTranscriptionUnavailableException) {
            if (!hasReadyLocalModel()) throw exception
            Log.d(TAG, "cloud transcribe fell back to on-device reason=${exception.reason}")
            // BLO-236: the fallback also leaves the device — a slow
            // dictation's cause (cloud died, local ran) is diagnosable
            // without adb. Fail-safe by contract; never throws here.
            telemetry.recordCloudFallback(exception.reason, exception)
            // BLO-237: and it stops being silent on the device — the
            // send pipeline consumes this and names the fallback on
            // the bubble instead of only logging it.
            fallback.recordFallback(exception.reason)
            selected().transcribe(samples)
        }
    }

    override suspend fun release() {
        whisperEngine.release()
        parakeetEngine.release()
        cloudEngine.release()
    }

    override fun isWarm(): Boolean =
        if (mode == ProcessingMode.CLOUD) {
            // Warm when either transcription path is ready: the cloud
            // service answered as available, or the local fallback is
            // loaded. Dictation proceeds on whichever is warm.
            cloudEngine.isWarm() || (hasReadyLocalModel() && selected().isWarm())
        } else {
            selected().isWarm()
        }

    /** Whether either local engine's model is Ready — the fallback exists at all. */
    private fun hasReadyLocalModel(): Boolean =
        EffectiveEngineResolver.resolve(
            preference = enginePreference.selectedEngine.value,
            whisperState = whisperStore.state.value,
            parakeetState = parakeetStore.state.value,
        ) != null

    private companion object {
        const val TAG: String = "SelectingEngine"
    }
}
