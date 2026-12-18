package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.domain.model.PersonalDictionary
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import com.shippopotamus.bloviate.testing.FakeCloudStreamingPort
import com.shippopotamus.bloviate.testing.FakeCloudTranscriptionPort
import com.shippopotamus.bloviate.testing.FakeDictionaryPort
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MetaCloudTranscriptionEngineTest {

    private val fakeCloudPort = FakeCloudTranscriptionPort()
    private val fakeDictionary = FakeDictionaryPort(
        PersonalDictionary(
            words = listOf("Bloviate", "Parakeet"),
            corrections = listOf(PersonalDictionary.Correction(heardAs = "perikit", replacement = "Parakeet")),
        ),
    )
    private val fakeStreaming = FakeCloudStreamingPort()
    private val engine = MetaCloudTranscriptionEngine(fakeCloudPort, fakeStreaming, fakeDictionary)

    @Test
    fun `mode is cloud`() {
        assertEquals(ProcessingMode.CLOUD, engine.mode)
    }

    @Test
    fun `transcribe returns the cloud transcript`() = runTest {
        val text = engine.transcribe(FloatArray(1_600))

        assertEquals("cloud text", text)
    }

    @Test
    fun `a streamed transcript wins and the one-shot broker is not called`() = runTest {
        fakeStreaming.nextOutcome = CloudTranscriptionOutcome.Transcribed(text = "streamed text")

        val text = engine.transcribe(FloatArray(1_600))

        assertEquals("streamed text", text)
        assertTrue(fakeCloudPort.transcribeCalls.isEmpty())
    }

    @Test
    fun `a failed stream falls back to the one-shot broker`() = runTest {
        fakeStreaming.nextOutcome = CloudTranscriptionOutcome.Unavailable(reason = "provider-unavailable")

        val text = engine.transcribe(FloatArray(1_600))

        assertEquals("cloud text", text)
        assertEquals(1, fakeCloudPort.transcribeCalls.size)
    }

    @Test
    fun `the stream outcome is consumed once and a retry goes one-shot`() = runTest {
        fakeStreaming.nextOutcome = CloudTranscriptionOutcome.Transcribed(text = "streamed text")

        assertEquals("streamed text", engine.transcribe(FloatArray(1_600)))
        assertEquals("cloud text", engine.transcribe(FloatArray(1_600)))
        assertEquals(1, fakeCloudPort.transcribeCalls.size)
    }

    @Test
    fun `transcribe sends the dictionary terms as keywords, deduplicated`() = runTest {
        engine.transcribe(FloatArray(1_600))

        assertEquals(listOf("Bloviate", "Parakeet"), fakeCloudPort.transcribeCalls.single().keywords)
    }

    @Test
    fun `an unavailable outcome throws the fallback exception with its reason`() = runTest {
        fakeCloudPort.nextOutcome = CloudTranscriptionOutcome.Unavailable(reason = "cloud-unconfigured")

        val exception = try {
            engine.transcribe(FloatArray(1_600))
            null
        } catch (thrown: CloudTranscriptionUnavailableException) {
            thrown
        }

        assertEquals("cloud-unconfigured", exception?.reason)
    }

    @Test
    fun `warm up refreshes status and isWarm follows availability`() = runTest {
        assertFalse(engine.isWarm())

        engine.warmUp()

        assertEquals(1, fakeCloudPort.refreshCallCount)
        assertTrue(engine.isWarm())
    }
}
