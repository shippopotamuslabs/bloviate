package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.AuthState
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.domain.model.PersonalDictionary
import com.shippopotamus.bloviate.testing.FakeAuthSession
import com.shippopotamus.bloviate.testing.FakeDictionaryPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FirebaseCloudStreamingClientTest {

    /** A gateway whose session the test drives through the listener. */
    private class FakeGateway : CloudStreamingGateway {
        var keywords: List<String> = emptyList()
        var listener: CloudStreamingGateway.Listener? = null
        var openFailure: CloudStreamingException? = null
        val session = FakeSession()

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
            this.listener = listener
            return session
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

    private fun clientIn(scope: CoroutineScope): FirebaseCloudStreamingClient =
        FirebaseCloudStreamingClient(gateway, auth, dictionary, scope)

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
}
