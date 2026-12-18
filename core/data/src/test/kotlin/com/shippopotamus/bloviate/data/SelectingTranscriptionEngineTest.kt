package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.domain.model.DictationEngine
import com.shippopotamus.bloviate.domain.model.ModelState
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.testing.FakeCloudTranscriptionTelemetryPort
import com.shippopotamus.bloviate.testing.FakeCloudStreamingPort
import com.shippopotamus.bloviate.testing.FakeCloudTranscriptionPort
import com.shippopotamus.bloviate.testing.FakeDictionaryPort
import com.shippopotamus.bloviate.testing.FakeEnginePreferencePort
import com.shippopotamus.bloviate.testing.FakeProcessingModePreferencePort
import com.shippopotamus.bloviate.testing.FakeTranscriptionFallbackPort
import com.shippopotamus.bloviate.testing.FakeModelStorePort
import com.shippopotamus.bloviate.testing.FakeParakeetModelStorePort
import com.shippopotamus.bloviate.testing.FakeWhisperEngine
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The pipeline's engine selection (ENC-54): the one bound
 * [com.shippopotamus.bloviate.application.port.TranscriptionEngine] delegates to
 * the **effective** engine — the preference while its model is Ready, the
 * other engine while only its model is Ready — resolved at call time
 * through `EffectiveEngineResolver`. Both delegates are the real engines,
 * over faked native boundaries.
 */
class SelectingTranscriptionEngineTest {

    private val fakeWhisper = FakeWhisperEngine().apply { transcript = "whisper text" }
    private val fakeWhisperStore = FakeModelStorePort().apply { setReady() }
    private val whisperEngine = OnDeviceWhisperTranscriptionEngine(fakeWhisper, fakeWhisperStore)

    private val fakeParakeetStore = FakeParakeetModelStorePort().apply { setReady() }
    private val fakeParakeetFactory = FakeParakeetRecognizerFactory().apply {
        nextTranscript = "parakeet text"
    }
    private val parakeetEngine = ParakeetTranscriptionEngine(fakeParakeetStore).apply {
        recognizerFactory = fakeParakeetFactory::create
    }

    // Starts on Whisper so the pre-flip tests name their starting engine.
    private val fakePreference = FakeEnginePreferencePort(DictationEngine.WHISPER)

    private val fakeCloudPort = FakeCloudTranscriptionPort()
    private val cloudEngine =
        MetaCloudTranscriptionEngine(fakeCloudPort, FakeCloudStreamingPort(), FakeDictionaryPort())
    private val fakeModePreference = FakeProcessingModePreferencePort()

    private val fakeTelemetry = FakeCloudTranscriptionTelemetryPort()
    private val fakeFallback = FakeTranscriptionFallbackPort()

    private val selector = SelectingTranscriptionEngine(
        whisperEngine,
        parakeetEngine,
        cloudEngine,
        fakePreference,
        fakeModePreference,
        fakeWhisperStore,
        fakeParakeetStore,
        fakeTelemetry,
        fakeFallback,
    )

    @Test
    fun `mode is on-device`() {
        assertEquals(ProcessingMode.ON_DEVICE, selector.mode)
    }

    @Test
    fun `transcribe uses whisper while whisper is selected`() = runTest {
        val text = selector.transcribe(FloatArray(1_600))

        assertEquals("whisper text", text)
        assertEquals(1, fakeWhisper.transcribedSampleCounts.size)
        assertTrue(fakeParakeetFactory.createdWith.isEmpty())
    }

    @Test
    fun `flipping the preference routes the next transcribe to parakeet`() = runTest {
        selector.transcribe(FloatArray(1_600))
        fakePreference.setSelected(DictationEngine.PARAKEET)

        val text = selector.transcribe(FloatArray(1_600))

        assertEquals("parakeet text", text)
        assertEquals(1, fakeWhisper.transcribedSampleCounts.size)
        assertEquals(1, fakeParakeetFactory.recognizers.single().transcribeCallCount)
    }

    @Test
    fun `parakeet preference falls back to whisper while the parakeet model is not ready`() = runTest {
        fakeParakeetStore.setState(ModelState.Absent)
        fakePreference.setSelected(DictationEngine.PARAKEET)

        val text = selector.transcribe(FloatArray(1_600))

        assertEquals("whisper text", text)
        assertTrue(fakeParakeetFactory.createdWith.isEmpty())
    }

    @Test
    fun `whisper preference falls back to parakeet while the whisper model is not ready`() = runTest {
        fakeWhisperStore.setState(ModelState.Failed("disk gone"))

        val text = selector.transcribe(FloatArray(1_600))

        assertEquals("parakeet text", text)
        assertTrue(fakeWhisper.transcribedSampleCounts.isEmpty())
    }

    @Test
    fun `fallback lifts the moment the preferred model becomes ready`() = runTest {
        fakeParakeetStore.setState(ModelState.Downloading(progressFraction = 0.5f))
        fakePreference.setSelected(DictationEngine.PARAKEET)
        assertEquals("whisper text", selector.transcribe(FloatArray(1_600)))

        fakeParakeetStore.setReady()

        assertEquals("parakeet text", selector.transcribe(FloatArray(1_600)))
    }

    @Test
    fun `with neither model ready, delegation still targets the preference`() = runTest {
        // The session layer reports Unavailable in this state, so no call
        // should arrive — but if one does, the preferred engine's own load
        // gate is what fails, exactly as before the fallback existed. (The
        // fake stores keep their verified paths while not Ready, so the
        // delegates can run and prove which one was targeted.)
        fakeWhisperStore.setState(ModelState.Absent)
        fakeParakeetStore.setState(ModelState.Absent)

        assertEquals("whisper text", selector.transcribe(FloatArray(1_600)))

        fakePreference.setSelected(DictationEngine.PARAKEET)

        assertEquals("parakeet text", selector.transcribe(FloatArray(1_600)))
    }

    @Test
    fun `warm up warms only the selected engine`() = runTest {
        selector.warmUp()

        assertTrue(fakeWhisper.isLoaded())
        assertTrue(fakeParakeetFactory.createdWith.isEmpty())
        assertTrue(selector.isWarm())

        fakePreference.setSelected(DictationEngine.PARAKEET)
        assertFalse(selector.isWarm())

        selector.warmUp()

        assertEquals(1, fakeParakeetFactory.createdWith.size)
        assertTrue(selector.isWarm())
    }

    @Test
    fun `warm up warms the fallback engine while the preferred model is not ready`() = runTest {
        fakeParakeetStore.setState(ModelState.Absent)
        fakePreference.setSelected(DictationEngine.PARAKEET)

        selector.warmUp()

        assertTrue(fakeWhisper.isLoaded())
        assertTrue(fakeParakeetFactory.createdWith.isEmpty())
        assertTrue(selector.isWarm())
    }

    @Test
    fun `mode follows the persisted preference`() {
        assertEquals(ProcessingMode.ON_DEVICE, selector.mode)

        fakeModePreference.setSelected(ProcessingMode.CLOUD)

        assertEquals(ProcessingMode.CLOUD, selector.mode)
    }

    @Test
    fun `cloud mode routes transcribe to the cloud engine`() = runTest {
        fakeModePreference.setSelected(ProcessingMode.CLOUD)

        val text = selector.transcribe(FloatArray(1_600))

        assertEquals("cloud text", text)
        assertEquals(1, fakeCloudPort.transcribeCalls.size)
        assertTrue(fakeWhisper.transcribedSampleCounts.isEmpty())
        assertTrue(fakeParakeetFactory.createdWith.isEmpty())
    }

    @Test
    fun `cloud failure falls back to the effective local engine`() = runTest {
        fakeModePreference.setSelected(ProcessingMode.CLOUD)
        fakeCloudPort.nextOutcome = CloudTranscriptionOutcome.Unavailable(reason = "cloud-unconfigured")

        val text = selector.transcribe(FloatArray(1_600))

        assertEquals("whisper text", text)
        assertEquals(1, fakeCloudPort.transcribeCalls.size)
        assertEquals(1, fakeWhisper.transcribedSampleCounts.size)
        // BLO-236: the fallback is recorded to telemetry with its reason.
        assertEquals(listOf("cloud-unconfigured"), fakeTelemetry.cloudFallbacks.map { it.first })
        // BLO-237: and it is recorded for the bubble notice, consumable
        // exactly once by the send pipeline.
        assertEquals(listOf("cloud-unconfigured"), fakeFallback.recordedReasons)
        assertEquals("cloud-unconfigured", fakeFallback.consumeFallbackReason())
        assertEquals(null, fakeFallback.consumeFallbackReason())
    }

    @Test
    fun `cloud success records no fallback`() = runTest {
        fakeModePreference.setSelected(ProcessingMode.CLOUD)

        selector.transcribe(FloatArray(1_600))

        assertTrue(fakeFallback.recordedReasons.isEmpty())
        assertEquals(null, fakeFallback.consumeFallbackReason())
    }

    @Test
    fun `cloud failure with no local model ready surfaces the cloud failure`() = runTest {
        fakeModePreference.setSelected(ProcessingMode.CLOUD)
        fakeCloudPort.nextOutcome = CloudTranscriptionOutcome.Unavailable(reason = "unavailable")
        fakeWhisperStore.setState(ModelState.Absent)
        fakeParakeetStore.setState(ModelState.Absent)

        val exception = try {
            selector.transcribe(FloatArray(1_600))
            null
        } catch (thrown: CloudTranscriptionUnavailableException) {
            thrown
        }

        // No fallback exists, so the failure is the cloud failure itself —
        // never a local engine's not-loaded throw — and the caller's
        // retry keeps the audio for when the cloud answers.
        assertEquals("unavailable", exception?.reason)
        assertTrue(fakeWhisper.transcribedSampleCounts.isEmpty())
    }

    @Test
    fun `cloud warm up also warms the local fallback`() = runTest {
        fakeModePreference.setSelected(ProcessingMode.CLOUD)
        fakeCloudPort.statusAfterRefresh =
            com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus.UNCONFIGURED

        selector.warmUp()

        assertEquals(1, fakeCloudPort.refreshCallCount)
        assertTrue(fakeWhisper.isLoaded())
        // Warm reads true on the local path alone: dictation proceeds.
        assertTrue(selector.isWarm())
    }

    @Test
    fun `cloud mode warm up refreshes the cloud status`() = runTest {
        fakeModePreference.setSelected(ProcessingMode.CLOUD)
        // No local model: the probe is the only thing to warm.
        fakeWhisperStore.setState(ModelState.Absent)
        fakeParakeetStore.setState(ModelState.Absent)

        selector.warmUp()

        assertEquals(1, fakeCloudPort.refreshCallCount)
        assertTrue(selector.isWarm())
        assertFalse(fakeWhisper.isLoaded())
    }

    @Test
    fun `release releases both engines, whichever is warm`() = runTest {
        selector.warmUp()
        fakePreference.setSelected(DictationEngine.PARAKEET)
        selector.warmUp()

        selector.release()

        assertEquals(1, fakeWhisper.closeCount)
        assertEquals(1, fakeParakeetFactory.recognizers.single().closeCount)
        assertFalse(selector.isWarm())
    }
}
