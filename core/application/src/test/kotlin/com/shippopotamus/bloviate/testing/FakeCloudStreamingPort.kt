package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.CloudStreamingPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hand-written fake of [CloudStreamingPort]; set [nextOutcome] to script
 * what the next [awaitOutcome] returns (consumed once, like the real
 * port). Every lifecycle call is recorded.
 */
class FakeCloudStreamingPort : CloudStreamingPort {

    private val mutablePartial = MutableStateFlow<String?>(null)

    override val partialText: StateFlow<String?> = mutablePartial.asStateFlow()

    /** The outcome the next [awaitOutcome] returns; null scripts "no stream ran". */
    var nextOutcome: CloudTranscriptionOutcome? = null

    var beginCallCount: Int = 0
        private set

    var finishCallCount: Int = 0
        private set

    var cancelCallCount: Int = 0
        private set

    /** Sample counts of every offered chunk, in order. */
    val offeredSampleCounts = mutableListOf<Int>()

    override fun begin() {
        beginCallCount++
    }

    override fun offer(samples: FloatArray) {
        offeredSampleCounts += samples.size
    }

    override fun requestFinish() {
        finishCallCount++
    }

    override fun cancel() {
        cancelCallCount++
        mutablePartial.value = null
    }

    override suspend fun awaitOutcome(): CloudTranscriptionOutcome? {
        val outcome = nextOutcome
        nextOutcome = null
        return outcome
    }

    /** Publishes a partial as the real port would while streaming. */
    fun emitPartial(text: String?) {
        mutablePartial.value = text
    }
}
