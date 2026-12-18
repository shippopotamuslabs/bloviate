package com.shippopotamus.bloviate.domain.model

/**
 * Framework-free snapshot of one accessibility node and its children —
 * the window tree shape the traversal field locator walks (BLO-239).
 *
 * `AccessibilityNodeInfo` cannot be faked in unit tests and must be
 * recycled immediately, so the service layer copies the handful of
 * structural flags the locator needs into this tree and recycles every
 * node as it goes. Only structural flags are captured — never the
 * field's text, hint, or content description.
 */
data class FieldNodeSnapshot(
    val className: String?,
    val isEditable: Boolean,
    val isFocused: Boolean,
    val isPassword: Boolean,
    val children: List<FieldNodeSnapshot> = emptyList(),
)
