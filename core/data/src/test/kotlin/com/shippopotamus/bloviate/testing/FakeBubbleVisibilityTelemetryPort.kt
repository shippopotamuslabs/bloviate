package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.BubbleVisibilityTelemetryPort
import com.shippopotamus.bloviate.domain.model.BubbleVisibilityCommand
import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState
import com.shippopotamus.bloviate.domain.model.WatchdogExpired

/** Hand-written fake of [BubbleVisibilityTelemetryPort] (BLO-236): records every call for assertions. */
class FakeBubbleVisibilityTelemetryPort : BubbleVisibilityTelemetryPort {

    val focusTransitions = mutableListOf<FieldFocusState>()
    val keyboardTransitions = mutableListOf<Pair<Boolean, String>>()
    val visibilityCommands = mutableListOf<VisibilityCommandCall>()
    val watchdogExpiries = mutableListOf<WatchdogExpired>()

    data class VisibilityCommandCall(
        val command: BubbleVisibilityCommand,
        val snapshot: BubbleVisibilitySnapshot,
        val windowVisible: Boolean,
    )

    override fun recordFocusTransition(state: FieldFocusState) {
        focusTransitions += state
    }

    override fun recordKeyboardTransition(visible: Boolean, windowCensus: String) {
        keyboardTransitions += visible to windowCensus
    }

    override fun recordVisibilityCommand(
        command: BubbleVisibilityCommand,
        snapshot: BubbleVisibilitySnapshot,
        windowVisible: Boolean,
    ) {
        visibilityCommands += VisibilityCommandCall(command, snapshot, windowVisible)
    }

    override fun recordWatchdogExpired(event: WatchdogExpired) {
        watchdogExpiries += event
    }
}
