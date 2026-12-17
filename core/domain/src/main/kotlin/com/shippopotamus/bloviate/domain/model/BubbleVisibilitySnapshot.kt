package com.shippopotamus.bloviate.domain.model

/**
 * Structured snapshot of the bubble visibility machine's inputs and
 * belief (BLO-236): the same facts [com.shippopotamus.bloviate.domain.evaluator.BubbleVisibilityReducer.describeStateForLog]
 * renders as one log line, in field form so telemetry can carry them
 * as discrete keys. The focus signal rides as the [FieldFocusState]
 * itself — kind and package are derived from the type at the boundary,
 * never re-spelled as string literals. Never field content.
 */
data class BubbleVisibilitySnapshot(
    val focusState: FieldFocusState,
    val keyboardVisible: Boolean,
    val barActive: Boolean,
    val dismissedThisFieldSession: Boolean,
    val bubbleVisible: Boolean,
)
