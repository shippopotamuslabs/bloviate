package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.AuthState
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.domain.model.PersonalDictionary
import com.shippopotamus.bloviate.testing.FakeAuthSession
import com.shippopotamus.bloviate.testing.FakeCloudTranscriptionTelemetryPort
import com.shippopotamus.bloviate.testing.FakeDictionaryPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FirebaseCloudStreamingClientTest {

    /** A gateway whose sessions the test drives through their listeners. */
    private class FakeGateway : CloudStreamingGateway {
        var keywords: List<String> = emptyList()
        var openFailure: CloudStreamingException? = null

        /** When true, the listener hears ready before openSession returns the handle. */
        var readyBeforeReturn: Boolean = false

        val listeners = mutableListOf<CloudStreamingGateway.Listener>()
        val sessions = mutableListOf<FakeSession>()
        val listener: CloudStreamingGateway.Listener? get() = listeners.lastOrNull()
        val session: FakeSession get() = sessions.last()

        inner class FakeSession : CloudStreamingGateway.Session {
            val audioSizes = mutableListOf<Int>()
            var finished = false
            var cancelled = false

            override fun sendAudio(pcm: ByteArray) {
                audioSizes += pcm.size
            }

            override fun finish() {
                finished = true
            }

            override fun cancel() {
                cancelled = true
            }
        }

        override suspend fun openSession(
            keywords: List<String>,
            listener: CloudStreamingGateway.Listener,
        ): CloudStreamingGateway.Session {
            openFailure?.let { throw it }
            this.keywords = keywords
            listeners += listener
            val created = FakeSession()
            sessions += created
            if (readyBeforeReturn) {
                listener.onReady("sess-early")
            }
            return created
        }
    }

    private val gateway = FakeGateway()
    private val auth = FakeAuthSession(FakeAuthSession.authenticated(uid = "uid-1"))
    private val dictionary = FakeDictionaryPort(
        PersonalDictionary(
            words = listOf("Bloviate"),
            corrections = listOf(PersonalDictionary.Correction(heardAs = "stratom", replacement = "Stratum")),
        ),
    )

    private val telemetry = FakeCloudTranscriptionTelemetryPort()

    private fun clientIn(scope: CoroutineScope): FirebaseCloudStreamingClient =
        FirebaseCloudStreamingClient(gateway, auth, dictionary, telemetry, scope)

    @Test
    fun `begin opens with dictionary keywords and pre-ready audio flushes on ready`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        assertEquals(listOf("Bloviate", "Stratum"), gateway.keywords)

        client.offer(FloatArray(1_600))
        runCurrent()
        assertEquals(emptyList<Int>(), gateway.session.audioSizes)

        gateway.listener?.onReady("sess-1")
        runCurrent()
        assertEquals(listOf(3_200), gateway.session.audioSizes)

        client.offer(FloatArray(800))
        runCurrent()
        assertEquals(listOf(3_200, 1_600), gateway.session.audioSizes)
    }

    @Test
    fun `pre-ready audio past the old four-second cap is buffered and flushes on ready`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()

        // 100,000 samples = 200,000 bytes of PCM: past the old 128,000
        // cap that abandoned cold-start streams (BLO-237), inside the
        // 512,000 budget sized for cold start + Meta handshake.
        client.offer(FloatArray(100_000))
        runCurrent()
        assertEquals(emptyList<Int>(), gateway.session.audioSizes)

        gateway.listener?.onReady("sess-1")
        runCurrent()
        assertEquals(listOf(200_000), gateway.session.audioSizes)
    }

    @Test
    fun `pre-ready audio past the cold-start budget abandons the stream as relay-slow`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()

        // 300,000 samples = 600,000 bytes: past even the cold-start
        // budget, so the stream is abandoned and the session cancelled.
        client.offer(FloatArray(300_000))
        runCurrent()

        assertEquals(true, gateway.session.cancelled)
        val outcome = client.awaitOutcome()
        assertEquals(
            CloudTranscriptionOutcome.Unavailable(reason = "relay-slow"),
            outcome,
        )
        // BLO-236: the death reason leaves the device via telemetry.
        assertEquals(listOf("relay-slow"), telemetry.streamUnavailableReasons)
    }

    @Test
    fun `partials publish while live and the final settles the outcome once`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-1")
        gateway.listener?.onPartial("hello wor")
        runCurrent()
        assertEquals("hello wor", client.partialText.value)

        client.requestFinish()
        runCurrent()
        assertEquals(true, gateway.session.finished)

        gateway.listener?.onFinal("hello world")
        runCurrent()
        assertNull(client.partialText.value)
        assertEquals(
            CloudTranscriptionOutcome.Transcribed(text = "hello world"),
            client.awaitOutcome(),
        )
        // Consumed: a second await finds no stream outcome.
        assertNull(client.awaitOutcome())
    }

    @Test
    fun `a transport failure settles as unavailable with its reason`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-1")
        gateway.listener?.onFailure("provider-unavailable")

        assertEquals(
            CloudTranscriptionOutcome.Unavailable(reason = "provider-unavailable"),
            client.awaitOutcome(),
        )
    }

    @Test
    fun `a stream death records its reason to telemetry`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-1")
        gateway.listener?.onFailure("provider-unavailable")
        client.awaitOutcome()

        // BLO-236: the death reason leaves the device, not just logcat.
        assertEquals(listOf("provider-unavailable"), telemetry.streamUnavailableReasons)
    }

    @Test
    fun `a transcribed stream records no telemetry death`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-1")
        gateway.listener?.onFinal("hello world")
        client.awaitOutcome()

        assertEquals(emptyList<String>(), telemetry.streamUnavailableReasons)
    }

    @Test
    fun `an unsigned caller settles as no-auth without opening a session`() = runTest {
        auth.publish(AuthState.Unauthenticated)
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()

        assertEquals(
            CloudTranscriptionOutcome.Unavailable(reason = "no-auth"),
            client.awaitOutcome(),
        )
        assertNull(gateway.listener)
    }

    @Test
    fun `a gateway open failure settles with the gateway reason`() = runTest {
        gateway.openFailure = CloudStreamingException(reason = "relay-unreachable")
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()

        assertEquals(
            CloudTranscriptionOutcome.Unavailable(reason = "relay-unreachable"),
            client.awaitOutcome(),
        )
    }

    @Test
    fun `cancel tears the session down and leaves no outcome`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-1")
        gateway.listener?.onPartial("draft")
        runCurrent()

        client.cancel()
        runCurrent()
        assertEquals(true, gateway.session.cancelled)
        assertNull(client.partialText.value)
        assertNull(client.awaitOutcome())
    }

    @Test
    fun `finish requested while connecting is honored when ready arrives`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        client.requestFinish()
        runCurrent()
        assertEquals(false, gateway.session.finished)

        gateway.listener?.onReady("sess-1")
        runCurrent()
        assertEquals(true, gateway.session.finished)
    }

    @Test
    fun `awaitOutcome with no stream returns null immediately`() = runTest {
        val client = clientIn(backgroundScope)
        assertNull(client.awaitOutcome())
    }

    @Test
    fun `a stale session's late failure cannot settle the next stream`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        val staleListener = gateway.listeners[0]
        staleListener.onReady("sess-1")
        client.cancel()
        runCurrent()

        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-2")
        // The first session's socket finally errors, after its stream
        // was replaced: its listener is generation-stale and inert.
        staleListener.onFailure("provider-unavailable")
        runCurrent()

        gateway.listener?.onFinal("second stream text")
        assertEquals(
            CloudTranscriptionOutcome.Transcribed(text = "second stream text"),
            client.awaitOutcome(),
        )
    }

    @Test
    fun `begin replaces a stale stream instead of being blocked by it`() = runTest {
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        gateway.listener?.onReady("sess-1")
        // The first stream is never consumed (its dictation vanished
        // down a path that skipped the engine). A new begin must not
        // be blocked by it.
        client.begin()
        runCurrent()
        assertEquals(true, gateway.sessions[0].cancelled)
        assertEquals(2, gateway.sessions.size)

        gateway.listener?.onReady("sess-2")
        gateway.listener?.onFinal("fresh text")
        assertEquals(
            CloudTranscriptionOutcome.Transcribed(text = "fresh text"),
            client.awaitOutcome(),
        )
    }

    @Test
    fun `audio offered in the ready-before-handle window is buffered, not dropped`() = runTest {
        gateway.readyBeforeReturn = true
        val client = clientIn(backgroundScope)
        client.begin()
        runCurrent()
        // Ready fired inside openSession, before the handle was stored;
        // the offer below lands in that window and must still stream.
        client.offer(FloatArray(1_600))
        runCurrent()
        assertEquals(listOf(3_200), gateway.session.audioSizes)

        client.requestFinish()
        runCurrent()
        assertEquals(true, gateway.session.finished)
    }
}
