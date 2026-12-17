package com.shippopotamus.bloviate.application.port

import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState

/**
 * Records bubble-visibility and cloud-stream signals for off-device
 * diagnosis (BLO-236). Logcat alone never leaves the device, so a
 * bubble that never appears — and a cloud stream that dies mid-start —
 * are invisible without this seam. Reason codes, enum states, and
 * package names only: never field content, transcripts, or audio.
 *
 * Every method must never throw: behavior outranks telemetry, always.
 */
interface BubbleTelemetryPort {

    /** A deduped field-focus transition from the watcher. */
    fun recordFocusTransition(state: FieldFocusState)

    /** A keyboard-visibility transition, with the window-type census that produced it. */
    fun recordKeyboardTransition(visible: Boolean, windowCensus: String)

    /**
     * A visibility command was applied (or reconciled) by the overlay:
     * carries the command name and the machine's resulting snapshot,
     * which also lands as custom keys for later events to inherit.
     */
    fun recordVisibilityCommand(command: String, snapshot: BubbleVisibilitySnapshot)

    /**
     * A keyboard watchdog arm expired without the signals converging —
     * the diagnosable no-show moment. Recorded as a non-fatal so it
     * surfaces in Crashlytics without adb. [focusState] is the watcher's
     * own last published focus state; [windowCensus] is the window-type
     * census at expiry (types only).
     */
    fun recordWatchdogExpired(
        focusState: FieldFocusState,
        keyboardVisible: Boolean,
        windowCensus: String,
        mirrored: Boolean,
        polls: Int,
    )

    /**
     * A cloud streaming session settled as unavailable: [reason] is the
     * streaming client's stable reason code (relay-slow, transport,
     * provider codes, ...). Recorded as a non-fatal so the death that
     * silently routed a dictation to the fallback chain is visible
     * off-device.
     */
    fun recordStreamUnavailable(reason: String)

    /**
     * Cloud transcription failed and the dictation fell back to the
     * on-device engine: [reason] is the cloud port's reason code and
     * [cause] the failure that produced it, when one exists.
     */
    fun recordCloudFallback(reason: String, cause: Throwable? = null)
}
