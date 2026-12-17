package com.shippopotamus.bloviate.application.usecase

import com.shippopotamus.bloviate.application.port.CloudTranscriptionPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Streams the last known cloud transcription status. */
class ObserveCloudTranscriptionStatusUseCase @Inject constructor(
    private val cloudTranscription: CloudTranscriptionPort,
) {
    operator fun invoke(): StateFlow<CloudTranscriptionStatus> = cloudTranscription.status
}
