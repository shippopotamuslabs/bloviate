package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import com.shippopotamus.bloviate.application.port.CloudTranscriptionPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hand-written fake of [CloudTranscriptionPort]; set [nextOutcome] to
 * script the next transcription, and [statusAfterRefresh] to script what
 * a status check reports. Every call is recorded.
 */
class FakeCloudTranscriptionPort : CloudTranscriptionPort {

    private val mutableStatus = MutableStateFlow(CloudTranscriptionStatus.UNKNOWN)

    override val status: StateFlow<CloudTranscriptionStatus> = mutableStatus.asStateFlow()

    /** The outcome the next [transcribe] returns. */
    var nextOutcome: CloudTranscriptionOutcome =
        CloudTranscriptionOutcome.Transcribed(text = "cloud text")

    /** The status [refreshStatus] lands on. */
    var statusAfterRefresh: CloudTranscriptionStatus = CloudTranscriptionStatus.AVAILABLE

    var refreshCallCount: Int = 0
        private set

    /** One recorded [transcribe] call: sample count plus the keywords it carried. */
    data class TranscribeCall(val sampleCount: Int, val keywords: List<String>)

    val transcribeCalls = mutableListOf<TranscribeCall>()

    override suspend fun refreshStatus() {
        refreshCallCount++
        mutableStatus.value = statusAfterRefresh
    }

    override suspend fun transcribe(samples: FloatArray, keywords: List<String>): CloudTranscriptionOutcome {
        transcribeCalls += TranscribeCall(sampleCount = samples.size, keywords = keywords)
        if (nextOutcome is CloudTranscriptionOutcome.Transcribed) {
            mutableStatus.value = CloudTranscriptionStatus.AVAILABLE
        }
        return nextOutcome
    }

    /** Sets the status directly, without a refresh call. */
    fun setStatus(status: CloudTranscriptionStatus) {
        mutableStatus.value = status
    }
}
