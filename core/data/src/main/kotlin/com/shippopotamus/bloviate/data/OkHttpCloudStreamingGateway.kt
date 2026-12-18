package com.shippopotamus.bloviate.data

import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.auth.FirebaseAuth
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

/**
 * [CloudStreamingGateway] over an OkHttp WebSocket to the ASR relay
 * (BLO-235). The relay's protocol is documented in relay/src/protocol.ts;
 * this class is its client half: authorize in-band with a Firebase ID
 * token + App Check token, send the start frame on open, stream PCM16
 * frames as captured, and settle exactly one terminal callback.
 */
@Singleton
class OkHttpCloudStreamingGateway @Inject constructor() : CloudStreamingGateway {

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .build()

    override suspend fun openSession(
        keywords: List<String>,
        listener: CloudStreamingGateway.Listener,
    ): CloudStreamingGateway.Session {
        val idToken = fetchIdToken()
        val appCheckToken = fetchAppCheckToken()
        val request = Request.Builder()
            .url(RELAY_URL)
            .header(HEADER_AUTHORIZATION, "Bearer $idToken")
            .header(HEADER_APP_CHECK, appCheckToken)
            .build()
        val socketListener = RelaySocketListener(keywords, listener)
        val socket = httpClient.newWebSocket(request, socketListener)
        return RelaySession(socket, socketListener)
    }

    private suspend fun fetchIdToken(): String {
        val user = FirebaseAuth.getInstance().currentUser
            ?: throw CloudStreamingException(reason = "no-auth")
        val result = awaitTask { user.getIdToken(false) }
        return result.token ?: throw CloudStreamingException(reason = "no-auth")
    }

    private suspend fun fetchAppCheckToken(): String {
        val result = try {
            awaitTask { FirebaseAppCheck.getInstance().getAppCheckToken(false) }
        } catch (exception: CloudStreamingException) {
            throw exception
        } catch (exception: Exception) {
            throw CloudStreamingException(reason = "app-check", cause = exception)
        }
        return result.token
    }

    /** Awaits a Firebase Task with the functions gateway's listener pattern. */
    private suspend fun <T> awaitTask(taskFactory: () -> Task<T>): T =
        suspendCancellableCoroutine { continuation ->
            val task = try {
                taskFactory()
            } catch (exception: Exception) {
                continuation.resumeWithException(
                    CloudStreamingException(reason = "token-error", cause = exception),
                )
                return@suspendCancellableCoroutine
            }
            task.addOnCompleteListener { completed ->
                if (!continuation.isActive) return@addOnCompleteListener
                val value = completed.result
                if (completed.isSuccessful && value != null) {
                    continuation.resume(value)
                } else {
                    continuation.resumeWithException(
                        CloudStreamingException(
                            reason = "token-error",
                            cause = completed.exception,
                        ),
                    )
                }
            }
        }

    private class RelaySession(
        private val socket: WebSocket,
        private val socketListener: RelaySocketListener,
    ) : CloudStreamingGateway.Session {

        override fun sendAudio(pcm: ByteArray) {
            if (!socket.send(pcm.toByteString())) {
                // Queue full or socket closing: the session is dead; the
                // listener failure routes the engine to its fallback.
                socketListener.failFromTransport()
            }
        }

        override fun finish() {
            socket.send(FINISH_FRAME)
        }

        override fun cancel() {
            socketListener.suppressTerminal()
            socket.send(CANCEL_FRAME)
            socket.close(CLOSE_NORMAL, null)
        }

        private companion object {
            const val CLOSE_NORMAL: Int = 1000
            const val FINISH_FRAME: String = "{\"type\":\"finish\"}"
            const val CANCEL_FRAME: String = "{\"type\":\"cancel\"}"
        }
    }

    private class RelaySocketListener(
        private val keywords: List<String>,
        private val listener: CloudStreamingGateway.Listener,
    ) : WebSocketListener() {

        private val settled = AtomicBoolean(false)
        private val terminalSuppressed = AtomicBoolean(false)
        private var errorReason: String? = null

        fun suppressTerminal() {
            terminalSuppressed.set(true)
        }

        fun failFromTransport() {
            settleFailure(REASON_RELAY_UNREACHABLE)
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(startFrame(keywords))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (exception: Exception) {
                Log.d(TAG, "relay frame outcome=ignored reason=malformed", exception)
                return
            }
            when (frame["type"]?.jsonPrimitive?.content) {
                FRAME_READY -> listener.onReady(
                    frame["sessionId"]?.jsonPrimitive?.content.orEmpty(),
                )
                FRAME_PARTIAL -> frame["text"]?.jsonPrimitive?.content?.let { partial ->
                    listener.onPartial(partial)
                }
                FRAME_FINAL -> settleFinal(frame["text"]?.jsonPrimitive?.content.orEmpty())
                FRAME_ERROR -> {
                    errorReason = frame["reason"]?.jsonPrimitive?.content ?: REASON_RELAY_ERROR
                    webSocket.close(CLOSE_NORMAL, null)
                }
                else -> Unit // Unknown frame types are ignored by design.
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(CLOSE_NORMAL, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val pendingError = errorReason
            if (pendingError != null) {
                settleFailure(pendingError)
            } else if (code != CLOSE_NORMAL) {
                settleFailure(reasonForCloseCode(code))
            }
        }

        override fun onFailure(webSocket: WebSocket, throwable: Throwable, response: Response?) {
            Log.d(TAG, "relay socket outcome=failure reason=transport", throwable)
            settleFailure(errorReason ?: REASON_RELAY_UNREACHABLE)
        }

        private fun settleFinal(text: String) {
            if (terminalSuppressed.get()) return
            if (settled.compareAndSet(false, true)) {
                if (text.isBlank()) {
                    listener.onFailure(REASON_EMPTY_TRANSCRIPT)
                } else {
                    listener.onFinal(text)
                }
            }
        }

        private fun settleFailure(reason: String) {
            if (terminalSuppressed.get()) return
            if (settled.compareAndSet(false, true)) {
                listener.onFailure(reason)
            }
        }

        private fun reasonForCloseCode(code: Int): String = when (code) {
            CLOSE_UNAUTHENTICATED -> "unauthenticated"
            CLOSE_QUOTA_EXCEEDED -> "quota-exceeded"
            CLOSE_UNCONFIGURED -> "cloud-unconfigured"
            else -> REASON_RELAY_UNREACHABLE
        }

        private fun startFrame(keywords: List<String>): String = buildJsonObject {
            put("type", FRAME_START)
            putJsonArray("keywords") {
                keywords.forEach { term -> add(term) }
            }
        }.toString()

        private companion object {
            const val CLOSE_NORMAL: Int = 1000
            const val CLOSE_UNAUTHENTICATED: Int = 4401
            const val CLOSE_QUOTA_EXCEEDED: Int = 4429
            const val CLOSE_UNCONFIGURED: Int = 4503
            const val FRAME_START: String = "start"
            const val FRAME_READY: String = "ready"
            const val FRAME_PARTIAL: String = "partial"
            const val FRAME_FINAL: String = "final"
            const val FRAME_ERROR: String = "error"
            const val REASON_RELAY_ERROR: String = "relay-error"
            const val REASON_RELAY_UNREACHABLE: String = "relay-unreachable"
            const val REASON_EMPTY_TRANSCRIPT: String = "empty-transcript"
        }
    }

    private companion object {
        const val TAG: String = "OkHttpCloudStreaming"
        const val RELAY_URL: String =
            "wss://bloviate-asr-relay-74044613867.us-central1.run.app/v1/asr/realtime"
        const val HEADER_AUTHORIZATION: String = "Authorization"
        const val HEADER_APP_CHECK: String = "X-Firebase-AppCheck"
        const val CONNECT_TIMEOUT_SECONDS: Long = 10L
        const val PING_INTERVAL_SECONDS: Long = 20L
    }
}
