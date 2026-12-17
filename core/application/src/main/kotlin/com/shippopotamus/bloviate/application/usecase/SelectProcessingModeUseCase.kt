package com.shippopotamus.bloviate.application.usecase

import com.shippopotamus.bloviate.application.port.ProcessingModePreferencePort
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import javax.inject.Inject

/** Persists the user's processing-mode choice; the next dictation uses it. */
class SelectProcessingModeUseCase @Inject constructor(
    private val modePreference: ProcessingModePreferencePort,
) {
    suspend operator fun invoke(mode: ProcessingMode) {
        modePreference.selectMode(mode)
    }
}
