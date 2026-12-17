package com.shippopotamus.bloviate.domain.model

/**
 * Classification of the currently focused input field, system-wide.
 *
 * Published by the accessibility watcher and consumed by the bubble overlay
 * (ENC-59). Carries only the host app's package name and the classification —
 * never field content.
 *
 * The decomposition members ([kindName], [packageNameOrNull],
 * [describeForLog]) live here, on the type, so every consumer — the
 * watcher log, the visibility reducer, the telemetry boundary — renders
 * a focus state the same way (BLO-236: one canonical decomposition,
 * not a copy per call site).
 */
sealed interface FieldFocusState {

    /** Stable kind name for logs and telemetry keys: the variant name. */
    val kindName: String

    /** Host package holding focus; null when no field is focused. */
    val packageNameOrNull: String?

    /** One-line rendering for logs: `EditableFocus(package=...)` and kin. */
    fun describeForLog(): String

    /** No editable field currently holds input focus. The bubble stays hidden. */
    data object NoEditableFocus : FieldFocusState {
        override val kindName: String = "NoEditableFocus"
        override val packageNameOrNull: String? = null
        override fun describeForLog(): String = "NoEditableFocus"
    }

    /** An editable, non-password field in [packageName] holds input focus. */
    data class EditableFocus(val packageName: String) : FieldFocusState {
        override val kindName: String = "EditableFocus"
        override val packageNameOrNull: String = packageName
        override fun describeForLog(): String = "EditableFocus(package=$packageName)"
    }

    /** A password field in [packageName] holds input focus. The bubble must stay hidden. */
    data class PasswordFocus(val packageName: String) : FieldFocusState {
        override val kindName: String = "PasswordFocus"
        override val packageNameOrNull: String = packageName
        override fun describeForLog(): String = "PasswordFocus(package=$packageName)"
    }
}
