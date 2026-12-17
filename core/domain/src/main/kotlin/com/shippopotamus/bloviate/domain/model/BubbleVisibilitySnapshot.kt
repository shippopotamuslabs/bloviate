package com.shippopotamus.bloviate.domain.model

/**
 * Structured snapshot of the bubble visibility machine's inputs and
 * belief (BLO-236): the same facts [com.shippopotamus.bloviate.domain.evaluator.BubbleVisibilityReducer.describeStateForLog]
 * renders as one log line, in field form so telemetry can carry them
 * as discrete keys. Enum-state names and the host package name only —
 * never field content.
 */
data class BubbleVisibilitySnapshot(
    /** "NoEditableFocus", "EditableFocus", or "PasswordFocus". */
    val focusKind: String,
    /** Host package holding focus; null when no field is focused. */
    val focusPackage: String?,
    val keyboardVisible: Boolean,
    val barActive: Boolean,
    val dismissedThisFieldSession: Boolean,
    val bubbleVisible: Boolean,
)
