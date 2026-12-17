package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.AuthSessionPort
import com.shippopotamus.bloviate.application.port.AuthState
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus
import com.shippopotamus.bloviate.application.port.UserProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

class FirebaseCloudTranscriptionClientTest {

    private class FakeCloudTranscriptionGateway(
        var transcript: String = "cloud transcript",
        var configured: Boolean = true,
        var failure: Exception? = null,
    ) : CloudTranscriptionGateway {
        var transcribeCallCount: Int = 0
            private set
        var statusCallCount: Int = 0
            private set
        var lastAudioBase64: String? = null
            private set
        var lastKeywords: List<String>? = null
            private set

        override suspend fun callTranscribeAudio(audioBase64: String, keywords: List<String>): String {
            transcribeCallCount++
            lastAudioBase64 = audioBase64
            lastKeywords = keywords
            failure?.let { throw it }
            return transcript
        }

        override suspend fun callCloudTranscriptionStatus(): Boolean {
            statusCallCount++
            failure?.let { throw it }
            return configured
        }
    }

    private class FakeAuthSession(
        var uid: String? = "uid-1",
    ) : AuthSessionPort {
        override val authState: StateFlow<AuthState> =
            MutableStateFlow(
                if (uid != null) {
                    AuthState.Authenticated(
                        UserProfile(uid = uid!!, displayName = null, email = null, photoUrl = null),
                    )
                } else {
                    AuthState.Unauthenticated
                },
            ).asStateFlow()

        override fun currentUid(): String? = uid

        override suspend fun ensureSignedIn(): String? = uid

        override suspend fun signInWithGoogle(): Result<UserProfile> =
            Result.failure(IllegalStateException("not used by this test"))

        override suspend fun signOut(): Result<Unit> = Result.success(Unit)
    }

    @Test
    fun `transcribe sends a wav of the samples and returns the transcript`() = runTest {
        val gateway = FakeCloudTranscriptionGateway()
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        val outcome = client.transcribe(FloatArray(1_600) { 0.25f }, listOf("Bloviate"))

        assertEquals(CloudTranscriptionOutcome.Transcribed("cloud transcript"), outcome)
        assertEquals(CloudTranscriptionStatus.AVAILABLE, client.status.value)
        val sentBytes = Base64.getDecoder().decode(gateway.lastAudioBase64)
        assertEquals(WavEncoder.byteSize(1_600), sentBytes.size)
        assertEquals(listOf("Bloviate"), gateway.lastKeywords)
    }

    @Test
    fun `keywords over the broker length limit are dropped, not sent`() = runTest {
        val gateway = FakeCloudTranscriptionGateway()
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        val outcome = client.transcribe(
            FloatArray(1_600),
            listOf("Bloviate", "x".repeat(65), "Parakeet"),
        )

        assertEquals(CloudTranscriptionOutcome.Transcribed("cloud transcript"), outcome)
        assertEquals(listOf("Bloviate", "Parakeet"), gateway.lastKeywords)
    }

    @Test
    fun `transcribe while signed out is unavailable without a call`() = runTest {
        val gateway = FakeCloudTranscriptionGateway()
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession(uid = null))

        val outcome = client.transcribe(FloatArray(1_600), emptyList())

        assertEquals(CloudTranscriptionOutcome.Unavailable("no-auth"), outcome)
        assertEquals(0, gateway.transcribeCallCount)
    }

    @Test
    fun `transcribe past the payload cap is unavailable without a call`() = runTest {
        val gateway = FakeCloudTranscriptionGateway()
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        // 3,400,000 samples of 16 kHz audio encode past the callable cap.
        val outcome = client.transcribe(FloatArray(3_400_000), emptyList())

        assertEquals(CloudTranscriptionOutcome.Unavailable("too-long"), outcome)
        assertEquals(0, gateway.transcribeCallCount)
    }

    @Test
    fun `an unconfigured broker maps to the cloud-unconfigured reason and status`() = runTest {
        val gateway = FakeCloudTranscriptionGateway(
            failure = CloudTranscriptionException(code = "failed-precondition"),
        )
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        val outcome = client.transcribe(FloatArray(1_600), emptyList())

        assertEquals(CloudTranscriptionOutcome.Unavailable("cloud-unconfigured"), outcome)
        assertEquals(CloudTranscriptionStatus.UNCONFIGURED, client.status.value)
    }

    @Test
    fun `a provider failure maps to its code and an unreachable status`() = runTest {
        val gateway = FakeCloudTranscriptionGateway(
            failure = CloudTranscriptionException(code = "unavailable"),
        )
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        val outcome = client.transcribe(FloatArray(1_600), emptyList())

        assertEquals(CloudTranscriptionOutcome.Unavailable("unavailable"), outcome)
        assertEquals(CloudTranscriptionStatus.UNREACHABLE, client.status.value)
    }

    @Test
    fun `refresh status reports available when the broker is configured`() = runTest {
        val gateway = FakeCloudTranscriptionGateway(configured = true)
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        client.refreshStatus()

        assertEquals(CloudTranscriptionStatus.AVAILABLE, client.status.value)
        assertEquals(1, gateway.statusCallCount)
    }

    @Test
    fun `refresh status reports unconfigured when the broker has no key`() = runTest {
        val gateway = FakeCloudTranscriptionGateway(configured = false)
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        client.refreshStatus()

        assertEquals(CloudTranscriptionStatus.UNCONFIGURED, client.status.value)
    }

    @Test
    fun `refresh status reports unreachable when the probe throws`() = runTest {
        val gateway = FakeCloudTranscriptionGateway(failure = IllegalStateException("offline"))
        val client = FirebaseCloudTranscriptionClient(gateway, FakeAuthSession())

        client.refreshStatus()

        assertEquals(CloudTranscriptionStatus.UNREACHABLE, client.status.value)
        assertTrue(gateway.statusCallCount == 1)
    }
}
