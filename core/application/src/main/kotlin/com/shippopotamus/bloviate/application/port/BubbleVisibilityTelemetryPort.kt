package com.shippopotamus.bloviate.application.port

import com.shippopotamus.bloviate.domain.model.BubbleVisibilityCommand
import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState
import com.shippopotamus.bloviate.domain.model.WatchdogExpired

/**
 * Records bubble-visibility signals for off-device diagnosis
 * (BLO-236). Logcat alone never leaves the device, so a bubble that
 * never appears is invisible without this seam. Enum states and
 * package names only: never field content. A password field's package
 * is suppressed at the boundary — kind only.
 *
 * Every method must never throw: behavior outranks telemetry, always.
 */
interface BubbleVisibilityTelemetryPort {

    /** A deduped field-focus transition from the watcher. */
    fun recordFocusTransition(state: FieldFocusState)

    /** A keyboard-visibility transition, with the window-type census that produced it. */
    fun recordKeyboardTransition(visible: Boolean, windowCensus: String)

    /**
     * A visibility command was applied by the overlay and reconciled
     * against the resident window: carries the command, the machine's
     * post-reconciliation snapshot (which also lands as custom keys
     * for later events to inherit), and [windowVisible], the window's
     * actual visibility after the command — the fact that separates a
     * show that materialized from one that was swallowed.
     */
    fun recordVisibilityCommand(
        command: BubbleVisibilityCommand,
        snapshot: BubbleVisibilitySnapshot,
        windowVisible: Boolean,
    )

    /**
     * A keyboard watchdog arm expired without the signals converging —
     * the diagnosable no-show moment. Keys and a log line only: expiry
     * is a documented, expected state (a hardware-keyboard field never
     * converges), so it is not a Crashlytics non-fatal.
     */
    fun recordWatchdogExpired(event: WatchdogExpired)
}
