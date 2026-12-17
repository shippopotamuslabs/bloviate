package com.shippopotamus.bloviate.application.usecase

import com.shippopotamus.bloviate.application.port.ProcessingModePreferencePort
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Streams the user's selected processing mode. */
class ObserveProcessingModePreferenceUseCase @Inject constructor(
    private val modePreference: ProcessingModePreferencePort,
) {
    operator fun invoke(): StateFlow<ProcessingMode> = modePreference.selectedMode
}
