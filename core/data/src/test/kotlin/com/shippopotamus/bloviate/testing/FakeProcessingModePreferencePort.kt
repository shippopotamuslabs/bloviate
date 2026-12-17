package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.ProcessingModePreferencePort
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hand-written fake of [ProcessingModePreferencePort]; drive the
 * selection directly. The default initial value mirrors the real store's
 * default (on-device: cloud is opt-in, BLO-234); pass another mode to
 * start elsewhere.
 */
class FakeProcessingModePreferencePort(
    initial: ProcessingMode = ProcessingMode.ON_DEVICE,
) : ProcessingModePreferencePort {

    private val mutableSelected = MutableStateFlow(initial)

    override val selectedMode: StateFlow<ProcessingMode> = mutableSelected.asStateFlow()

    var selectCallCount: Int = 0
        private set

    override suspend fun selectMode(mode: ProcessingMode) {
        selectCallCount++
        mutableSelected.value = mode
    }

    /** Sets the selection without counting a select call. */
    fun setSelected(mode: ProcessingMode) {
        mutableSelected.value = mode
    }
}
