package com.shippopotamus.bloviate.data

/** Failure of a streaming session, carrying a short machine [reason] code. */
class CloudStreamingException(
    val reason: String,
    message: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Opens WebSocket sessions to the ASR relay (BLO-235). The relay is a
 * public Cloud Run endpoint; the session is authorized in-band with a
 * Firebase ID token and an App Check token, which this gateway fetches
 * from the Firebase SDKs — the app never holds the provider key.
 *
 * Listener callbacks arrive on transport threads and exactly one
 * terminal callback ([Listener.onFinal] or [Listener.onFailure]) fires
 * per session. Logs and exceptions carry reason codes only — never
 * tokens, audio, or transcript text beyond the partials the listener
 * exists to receive.
 */
interface CloudStreamingGateway {

    /** Callbacks for one streaming session. */
    interface Listener {
        /** The relay accepted the session and the provider is live; audio may flow. */
        fun onReady(sessionId: String)

        /** A cumulative partial transcript, for display only. */
        fun onPartial(text: String)

        /** The completed transcript for the turn. Terminal. */
        fun onFinal(text: String)

        /** The session failed with a stable [reason] code. Terminal. */
        fun onFailure(reason: String)
    }

    /** One open streaming session. */
    interface Session {
        /** Queues one PCM16 frame for the provider. */
        fun sendAudio(pcm: ByteArray)

        /** Ends the turn; the final transcript follows via the listener. */
        fun finish()

        /** Tears the session down; no final is produced. */
        fun cancel()
    }

    /**
     * Connects and sends the session's start frame, returning the live
     * session handle. Throws [CloudStreamingException] when the caller
     * cannot be authorized (`no-auth`) or the relay cannot be reached
     * (`relay-unreachable`).
     */
    suspend fun openSession(keywords: List<String>, listener: Listener): Session
}
