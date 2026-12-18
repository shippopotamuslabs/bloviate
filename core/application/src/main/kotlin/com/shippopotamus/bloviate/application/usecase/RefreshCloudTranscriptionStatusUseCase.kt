package com.shippopotamus.bloviate.application.usecase

import com.shippopotamus.bloviate.application.port.CloudTranscriptionPort
import javax.inject.Inject

/** Asks the broker whether cloud transcription is configured, refreshing the observed status. */
class RefreshCloudTranscriptionStatusUseCase @Inject constructor(
    private val cloudTranscription: CloudTranscriptionPort,
) {
    suspend operator fun invoke() {
        cloudTranscription.refreshStatus()
    }
}
