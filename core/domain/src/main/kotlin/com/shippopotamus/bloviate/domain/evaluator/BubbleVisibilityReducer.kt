package com.shippopotamus.bloviate.domain.evaluator

import com.shippopotamus.bloviate.domain.model.BubbleVisibilityCommand
import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState
import javax.inject.Inject

/**
 * Pure state machine mapping field-focus transitions, keyboard-visibility
 * transitions, and recording-bar activity to bubble window commands.
 *
 * Composition rule (BLO-237, Sean's two-case simplification, replacing
 * the ENC-125 AND gate): the bubble is visible exactly while the
 * on-screen keyboard is up **and** no password field is detected —
 *
 * - (a) A detected editable field focused with the keyboard up shows
 *   the bubble, as before (ENC-125 behavior for normal apps is
 *   unchanged).
 * - (b) The keyboard up with **no field detected at all** also shows
 *   the bubble. Host apps whose text input never surfaces as editable
 *   through accessibility `findFocus` (the Muse app is the known case)
 *   previously gated the keyboard signal out forever; under this rule
 *   an undetectable field cannot veto the keyboard. Bloviate never
 *   reads field content — it only pastes — so keyboard-primary display
 *   is safe (Sean's call, BLO-237).
 * - A **detected password field** is the one hard veto: it hides the
 *   bubble immediately, keyboard or not, and the bubble never shows
 *   for that field.
 * - The keyboard hiding hides the bubble, whatever the focus state.
 * - A focus transition (to none, or to another field) clears dismissal
 *   suppression: dismissal is per field session, so the next field
 *   shows the bubble again. When no field is detectable there is no
 *   focus transition to end the session, so the keyboard session is
 *   the session boundary instead: the keyboard hiding clears the
 *   dismissal, and the next keyboard over the undetectable field
 *   shows the bubble again. Without that, a dismissal in an
 *   undetectable-field host would stick forever.
 *
 * Recording-bar exemption: while the recording/processing bar is active
 * (fed via [onBarActivityChanged]), a keyboard hide never hides the
 * window, and neither does a non-password focus loss (e.g. a
 * notification-shade peek) — the send flow completes first, and the
 * deferred hide lands when the bar returns to idle. The ONLY
 * mid-recording instant hide is a password field taking focus (a
 * security cancel): it hides, and thereby cancels, exactly as before.
 *
 * Duplicate or equivalent inputs produce no command, keeping show/hide
 * idempotent across rapid transitions.
 *
 * Reconciliation (ENC-127, resident window since ENC-163): commands
 * are one-shot, so if a command's effect does not materialize — a
 * show swallowed because overlay permission was missing at apply
 * time, say — the belief in [bubbleVisible] would otherwise stick and
 * swallow every later show. The overlay service reports the resident
 * window's actual visibility back through [onWindowVisibilityChanged]
 * after applying each command, and the belief resyncs to reality;
 * re-driving a show is left to the next transition so a persistently
 * unshowable window cannot spin a command loop.
 *
 * Stateful but single-threaded in practice: driven from the bubble
 * service's main-thread collection. Not a singleton — each service
 * instance owns one through the use case.
 */
class BubbleVisibilityReducer @Inject constructor() {

    private var bubbleVisible: Boolean = false
    private var dismissedThisFieldSession: Boolean = false
    private var lastFocusState: FieldFocusState = FieldFocusState.NoEditableFocus
    private var keyboardVisible: Boolean = false
    private var barActive: Boolean = false

    /** Feed one focus transition; returns the window command it implies, if any. */
    fun onFocusState(state: FieldFocusState): BubbleVisibilityCommand? {
        lastFocusState = state
        return when (state) {
            is FieldFocusState.EditableFocus ->
                if (keyboardVisible) showIfNeeded() else null
            is FieldFocusState.PasswordFocus -> {
                dismissedThisFieldSession = false
                hideIfVisible()
            }
            FieldFocusState.NoEditableFocus -> {
                dismissedThisFieldSession = false
                // BLO-237 case (b): no field detected but the keyboard
                // is up — the undetectable-field host. Show, unless the
                // bar is mid-flow, where the settle in
                // onBarActivityChanged owns the landing. With the
                // keyboard down this is the plain focus-loss hide (a
                // shade peek defers the same way while the bar is up).
                if (keyboardVisible) {
                    if (barActive) null else showIfNeeded()
                } else {
                    if (barActive) null else hideIfVisible()
                }
            }
        }
    }

    /** Feed one keyboard show/hide transition; returns the window command it implies, if any. */
    fun onKeyboardVisibilityChanged(visible: Boolean): BubbleVisibilityCommand? {
        if (visible == keyboardVisible) return null
        keyboardVisible = visible
        if (!visible && lastFocusState is FieldFocusState.NoEditableFocus) {
            // BLO-237: with no field detectable, the keyboard session
            // is the field session — its end clears a dismissal, or
            // the dismissal could never clear in such a host.
            dismissedThisFieldSession = false
        }
        return when {
            // Keyboard up: show unless a password field is detected —
            // case (a) editable focus and case (b) no field detected
            // both show (BLO-237).
            visible ->
                if (lastFocusState is FieldFocusState.PasswordFocus) null else showIfNeeded()
            // Keyboard gone: hide — unless the bar is mid-flow, in which
            // case the hide defers to onBarActivityChanged.
            barActive -> null
            else -> hideIfVisible()
        }
    }

    /**
     * Feed recording/processing bar activity (any non-idle bar state).
     * When activity ends, a keyboard hide or non-password focus loss
     * that was deferred while the bar was up lands here.
     */
    fun onBarActivityChanged(active: Boolean): BubbleVisibilityCommand? {
        if (active == barActive) return null
        barActive = active
        return if (!active && bubbleVisible && !shouldBeVisible()) {
            hideIfVisible()
        } else {
            null
        }
    }

    /** The user dragged the visible bubble into the dismiss zone. */
    fun onBubbleDismissed(): BubbleVisibilityCommand? {
        dismissedThisFieldSession = true
        return hideIfVisible()
    }

    /**
     * Whether the hide the overlay is about to apply comes from a
     * genuine password-field focus (ENC-156). Only that cause may
     * cancel a recording or discard an in-flight send — every other
     * host-hide must let the session finish and deliver the transcript
     * or retain it for retry. A notification-shade peek is not a
     * password field.
     */
    fun isPasswordFocus(): Boolean = lastFocusState is FieldFocusState.PasswordFocus

    /**
     * The overlay service reports the resident window's actual
     * visibility after applying a command (ENC-127 reconciliation). A
     * mismatch resyncs the visibility belief to reality:
     *
     * - Window hidden but believed visible: a show was swallowed. The
     *   belief silently forgets "visible" so the next show-worthy
     *   transition commands a fresh show; no command is returned here —
     *   re-driving immediately could loop against a window that cannot
     *   be shown at all (e.g. overlay permission still missing).
     * - Window shown but believed hidden and not desired: the one
     *   divergence worth an active correction — [BubbleVisibilityCommand.HideBubble]
     *   is returned for the service to apply.
     */
    fun onWindowVisibilityChanged(visible: Boolean): BubbleVisibilityCommand? {
        if (visible == bubbleVisible) return null
        bubbleVisible = visible
        return if (visible && !shouldBeVisible()) {
            bubbleVisible = false
            BubbleVisibilityCommand.HideBubble
        } else {
            null
        }
    }

    /**
     * One-line snapshot of the machine's inputs and belief for decision
     * logging (ENC-145): a device repro that shows the bubble never
     * appearing (or never hiding) resolves to the exact stuck signal
     * from this line alone.
     */
    fun describeStateForLog(): String =
        "focus=${lastFocusState.describeForLog()} keyboardVisible=$keyboardVisible barActive=$barActive " +
            "dismissedThisFieldSession=$dismissedThisFieldSession bubbleVisible=$bubbleVisible"

    /**
     * The machine's inputs and belief in field form (BLO-236): the
     * structured twin of [describeStateForLog], for telemetry custom
     * keys. The focus signal rides as the state itself.
     */
    fun snapshot(): BubbleVisibilitySnapshot = BubbleVisibilitySnapshot(
        focusState = lastFocusState,
        keyboardVisible = keyboardVisible,
        barActive = barActive,
        dismissedThisFieldSession = dismissedThisFieldSession,
        bubbleVisible = bubbleVisible,
    )

    /** Forget visibility, dismissal, and both signal states; called when the owning service is destroyed. */
    fun reset() {
        bubbleVisible = false
        dismissedThisFieldSession = false
        lastFocusState = FieldFocusState.NoEditableFocus
        keyboardVisible = false
        barActive = false
    }

    private fun shouldBeVisible(): Boolean =
        keyboardVisible &&
            lastFocusState !is FieldFocusState.PasswordFocus &&
            !dismissedThisFieldSession

    private fun showIfNeeded(): BubbleVisibilityCommand? =
        if (!bubbleVisible && !dismissedThisFieldSession) {
            bubbleVisible = true
            BubbleVisibilityCommand.ShowBubble
        } else {
            null
        }

    private fun hideIfVisible(): BubbleVisibilityCommand? =
        if (bubbleVisible) {
            bubbleVisible = false
            BubbleVisibilityCommand.HideBubble
        } else {
            null
        }
}
