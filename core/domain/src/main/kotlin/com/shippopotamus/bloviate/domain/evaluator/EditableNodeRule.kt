package com.shippopotamus.bloviate.domain.evaluator

/**
 * The §5.1 editable rule, owned once here
 * (`contracts/ARCHITECTURE_RULES.md` §5.1): a node counts as editable
 * when the framework flag says so **or** its class name contains
 * `EditText` — WebView and legacy inputs lie about the flag, and
 * editable WebView nodes must still classify editable. Every
 * classifier (focus evaluation, traversal location, the watcher's
 * live-node check) delegates to this rule so the copies cannot drift:
 * the rule gates password/editable classification, so it gets one
 * owner.
 */
object EditableNodeRule {

    fun isEditable(frameworkEditable: Boolean, className: String?): Boolean =
        frameworkEditable || className?.contains(EDIT_TEXT_MARKER) == true

    private const val EDIT_TEXT_MARKER: String = "EditText"
}
