package com.shippopotamus.bloviate.application.port

import com.shippopotamus.bloviate.domain.model.ProcessingMode
import kotlinx.coroutines.flow.StateFlow

/**
 * The user's persisted processing-mode choice (BLO-234): on-device by
 * default, cloud only when the user opts in. The pipeline resolves the
 * mode from this preference at send time (`contracts/TRANSCRIPTION_RULES.md`
 * §6: mode choice is a model-manager decision, never a call-site branch).
 *
 * The default is [ProcessingMode.ON_DEVICE] — cloud is off until the user
 * turns it on, and the on-device engine stays the fallback whenever the
 * cloud path cannot deliver.
 */
interface ProcessingModePreferencePort {

    /** The currently selected processing mode; [ProcessingMode.ON_DEVICE] until changed. */
    val selectedMode: StateFlow<ProcessingMode>

    /** Persists [mode] as the selected processing mode. */
    suspend fun selectMode(mode: ProcessingMode)
}
