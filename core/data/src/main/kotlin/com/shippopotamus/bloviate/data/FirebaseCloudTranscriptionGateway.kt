package com.shippopotamus.bloviate.data

import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** [CloudTranscriptionGateway] over the broker HTTPS callables (BLO-234). */
@Singleton
class FirebaseCloudTranscriptionGateway @Inject constructor() : CloudTranscriptionGateway {

    private val functions: FirebaseFunctions by lazy { FirebaseFunctions.getInstance() }

    override suspend fun callTranscribeAudio(audioBase64: String, keywords: List<String>): String {
        val data = callCallable(
            functionName = TRANSCRIBE_FUNCTION_NAME,
            timeoutSeconds = TRANSCRIBE_TIMEOUT_SECONDS,
            payload = mapOf(
                "audioBase64" to audioBase64,
                "format" to AUDIO_FORMAT,
                "keywords" to keywords,
            ),
        )
        val payload = data as? Map<*, *>
        val transcript = payload?.get("transcript") as? String
        if (transcript.isNullOrBlank()) throw CloudTranscriptionException(code = "bad-response")
        return transcript
    }

    override suspend fun callCloudTranscriptionStatus(): Boolean {
        val data = callCallable(
            functionName = STATUS_FUNCTION_NAME,
            timeoutSeconds = STATUS_TIMEOUT_SECONDS,
            payload = emptyMap<String, Any>(),
        )
        val payload = data as? Map<*, *>
        return payload?.get("configured") as? Boolean ?: false
    }

    private suspend fun callCallable(
        functionName: String,
        timeoutSeconds: Long,
        payload: Map<String, Any>,
    ): Any? {
        return try {
            suspendCancellableCoroutine<Any?> { continuation ->
                // A hung broker must fail in bounded time: the caller is
                // suspended on this call, and dictation's local fallback
                // waits for the answer (deadline-exceeded maps to
                // unreachable in the client, like any transport failure).
                functions.getHttpsCallable(functionName)
                    .apply { setTimeout(timeoutSeconds, TimeUnit.SECONDS) }
                    .call(payload)
                    .addOnCompleteListener { task ->
                        if (!continuation.isActive) return@addOnCompleteListener
                        if (task.isSuccessful) {
                            continuation.resume(task.result?.data)
                        } else {
                            continuation.resumeWithException(
                                task.exception ?: CloudTranscriptionException(code = "transport-error"),
                            )
                        }
                    }
            }
        } catch (exception: Exception) {
            throw mapCallableFailure(exception)
        }
    }

    /**
     * The one failure mapping for both callables: Firebase's exception
     * becomes a [CloudTranscriptionException] carrying the callable's
     * error code in kebab-case; cancellation and our own exception pass
     * through untouched; anything else is a transport error.
     */
    private fun mapCallableFailure(exception: Exception): Throwable = when (exception) {
        is CancellationException -> exception
        is CloudTranscriptionException -> exception
        is FirebaseFunctionsException -> CloudTranscriptionException(
            code = exception.code.name.lowercase().replace('_', '-'),
            message = exception.message,
            cause = exception,
        )
        else -> CloudTranscriptionException(
            code = "transport-error",
            message = exception.message,
            cause = exception,
        )
    }

    private companion object {
        const val TRANSCRIBE_FUNCTION_NAME: String = "transcribeAudio"
        const val STATUS_FUNCTION_NAME: String = "cloudTranscriptionStatus"
        const val AUDIO_FORMAT: String = "wav"
        const val TRANSCRIBE_TIMEOUT_SECONDS: Long = 90
        const val STATUS_TIMEOUT_SECONDS: Long = 15
    }
}
