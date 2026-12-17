package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.BubbleTelemetryPort
import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState

/** Hand-written fake of [BubbleTelemetryPort] (BLO-236): records every call for assertions. */
class FakeBubbleTelemetryPort : BubbleTelemetryPort {

    val focusTransitions = mutableListOf<FieldFocusState>()
    val keyboardTransitions = mutableListOf<Pair<Boolean, String>>()
    val visibilityCommands = mutableListOf<Pair<String, BubbleVisibilitySnapshot>>()
    val watchdogExpiries = mutableListOf<WatchdogExpiry>()
    val streamUnavailableReasons = mutableListOf<String>()
    val cloudFallbacks = mutableListOf<Pair<String, Throwable?>>()

    data class WatchdogExpiry(
        val focusState: FieldFocusState,
        val keyboardVisible: Boolean,
        val windowCensus: String,
        val mirrored: Boolean,
        val polls: Int,
    )

    override fun recordFocusTransition(state: FieldFocusState) {
        focusTransitions += state
    }

    override fun recordKeyboardTransition(visible: Boolean, windowCensus: String) {
        keyboardTransitions += visible to windowCensus
    }

    override fun recordVisibilityCommand(command: String, snapshot: BubbleVisibilitySnapshot) {
        visibilityCommands += command to snapshot
    }

    override fun recordWatchdogExpired(
        focusState: FieldFocusState,
        keyboardVisible: Boolean,
        windowCensus: String,
        mirrored: Boolean,
        polls: Int,
    ) {
        watchdogExpiries += WatchdogExpiry(focusState, keyboardVisible, windowCensus, mirrored, polls)
    }

    override fun recordStreamUnavailable(reason: String) {
        streamUnavailableReasons += reason
    }

    override fun recordCloudFallback(reason: String, cause: Throwable?) {
        cloudFallbacks += reason to cause
    }
}
