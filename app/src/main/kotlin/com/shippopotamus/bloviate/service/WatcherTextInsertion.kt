package com.shippopotamus.bloviate.service

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.util.Log
import com.shippopotamus.bloviate.domain.model.FieldLocationStage
import com.shippopotamus.bloviate.domain.model.InsertionOutcomeEvent
import com.shippopotamus.bloviate.domain.model.InsertionResult
import com.shippopotamus.bloviate.application.port.InsertionTelemetryPort
import com.shippopotamus.bloviate.application.port.TextInsertionPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * [TextInsertionPort] via the accessibility watcher, splice-first
 * (clipboard copy is the no-focus fallback per ENC-168):
 *
 * 1. Try the watcher's `ACTION_SET_TEXT` splice into the focused field
 *    FIRST, without touching the clipboard at all. A completed splice is
 *    the deliverable — the host never reads the clipboard, so it stays
 *    byte-identical. A password outcome refuses without ever leaving a
 *    transcript; a no-editable-field outcome copies the transcript now
 *    (see below) and refuses.
 * 2. Paste fallback, reached only when a focused field exists but the
 *    splice could not deliver (`ACTION_UNSUPPORTED`, `FAILED`, or a
 *    throwing splice — some editors cannot `ACTION_SET_TEXT`):
 *    snapshot the user's clipboard (best effort — Android restricts
 *    clipboard reads for apps without input focus, in which case the
 *    snapshot is absent and restoration clears the clip instead), put
 *    the transcript on the clipboard — sensitive-flagged from the
 *    moment it is set, so system previews and clipboard history redact
 *    it — and let the watcher perform `ACTION_PASTE` on the focused
 *    node.
 * 3. Restore-on-deliver: after a short delay — the host app reads the
 *    clipboard while handling the paste, so restoring must not race it —
 *    put the snapshot back (or an empty clip when there was no snapshot).
 *
 * Leave-on-undeliverable: when the text could not land in the field
 * (splice-path `NO_EDITABLE_FIELD`; paste-path `NO_EDITABLE_FIELD`,
 * `FAILED`, or `ACTION_UNSUPPORTED` after a failed splice), the
 * sensitive-flagged transcript clip is left in place so the user can
 * still retrieve it via the clipboard overlay — the clip itself is the
 * deliverable. The restored snapshot clip is always the user's own clip
 * back byte-identical; the transcript clip is never restored over it.
 *
 * Never-leave-on-password: a `PASSWORD_FIELD` outcome restores immediately
 * on every path that touched the clipboard, and touches nothing on the
 * splice path — the transcript never lands in a password field and never
 * lingers on the clipboard (belt-and-braces). Cancellation and unexpected
 * exceptions also restore. Early returns before any clip is set
 * (watcher unavailable, splice success, splice password refusal) leave
 * the clipboard untouched.
 *
 * Every settled attempt records one insertion-telemetry event
 * (BLO-239) carrying the outcome and the field-location report of the
 * operation that settled it — the record a failed insertion
 * previously never left.
 *
 * Transcript text is never logged here.
 */
class WatcherTextInsertion(
    private val bridge: FieldWatcherBridge,
    private val context: Context,
    private val insertionTelemetry: InsertionTelemetryPort,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val restoreDelayMs: Long = CLIPBOARD_RESTORE_DELAY_MS,
) : TextInsertionPort {

    override suspend fun insert(text: String): InsertionResult = withContext(mainDispatcher) {
        val operator = bridge.currentOperator()
        if (operator == null) {
            val refused = InsertionResult.Refused(InsertionResult.Refused.Reason.WATCHER_UNAVAILABLE)
            recordOutcome(SettledAttempt(result = refused, operation = null))
            return@withContext refused
        }
        val attempt = insertViaOperator(operator, text)
        recordOutcome(attempt)
        attempt.result
    }

    /** The BLO-239 telemetry event for one attempt, from the operation that settled it. */
    private fun recordOutcome(attempt: SettledAttempt) {
        insertionTelemetry.recordInsertionOutcome(
            InsertionOutcomeEvent(
                result = attempt.result,
                locatedBy = attempt.operation?.locatedBy ?: FieldLocationStage.NONE,
                hostPackageName = attempt.operation?.hostPackageName,
                census = attempt.operation?.census,
            ),
        )
    }

    /**
     * A settled insertion attempt: the [InsertionResult] the caller
     * sees, plus the field-location report of the operation that
     * settled it. [operation] is null when no operation produced a
     * report — the clipboard was unavailable, or the settling
     * operation threw before reporting — and telemetry then records
     * the attempt with stage NONE and no census.
     */
    private data class SettledAttempt(
        val result: InsertionResult,
        val operation: FieldOperationResult?,
    )

    private suspend fun insertViaOperator(
        operator: FocusedFieldOperator,
        text: String,
    ): SettledAttempt {
        val splice = try {
            operator.spliceIntoFocusedField(text)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.w(TAG, "Splice threw ${exception.javaClass.simpleName}; trying paste fallback", exception)
            return pasteFallback(operator, text)
        }
        return when (splice.outcome) {
            FocusedFieldOutcome.COMPLETED -> SettledAttempt(
                result = InsertionResult.Inserted(InsertionResult.Inserted.Method.SET_TEXT_SPLICE),
                operation = splice,
            )
            FocusedFieldOutcome.PASSWORD_FIELD -> SettledAttempt(
                result = InsertionResult.Refused(InsertionResult.Refused.Reason.PASSWORD_FIELD),
                operation = splice,
            )
            FocusedFieldOutcome.NO_EDITABLE_FIELD -> SettledAttempt(
                result = leaveTranscriptForLostFocus(text),
                operation = splice,
            )
            FocusedFieldOutcome.ACTION_UNSUPPORTED,
            FocusedFieldOutcome.FAILED,
            -> pasteFallback(operator, text)
        }
    }

    /**
     * No editable field holds focus: the splice had nowhere to land, so the
     * sensitive-flagged transcript clip is set and left in place — the clip
     * itself is the deliverable. The clipboard is touched only on this
     * path.
     */
    private fun leaveTranscriptForLostFocus(text: String): InsertionResult {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
            ?: return InsertionResult.Failed("ClipboardManager unavailable")
        try {
            clipboard.setPrimaryClip(sensitiveTranscriptClip(text))
        } catch (exception: Exception) {
            return InsertionResult.Failed("Insertion threw ${exception.javaClass.simpleName}")
        }
        leaveTranscript("splice found no editable field")
        return InsertionResult.Refused(InsertionResult.Refused.Reason.NO_EDITABLE_FIELD)
    }

    /**
     * The splice-could-not-deliver path: `ACTION_PASTE` via the watcher.
     * A completed paste restores the clipboard after [restoreDelayMs],
     * since the host reads it; a password outcome restores at once, never
     * leaving the transcript behind. Any other outcome leaves the
     * sensitive-flagged transcript clip in place — the field vanished or
     * failed, so the clip itself is the deliverable.
     */
    private suspend fun pasteFallback(
        operator: FocusedFieldOperator,
        text: String,
    ): SettledAttempt {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
            ?: return SettledAttempt(
                result = InsertionResult.Failed("ClipboardManager unavailable"),
                operation = null,
            )
        val snapshot = readSnapshot(clipboard)
        return try {
            clipboard.setPrimaryClip(sensitiveTranscriptClip(text))
            val paste = operator.pasteIntoFocusedField()
            when (paste.outcome) {
                FocusedFieldOutcome.COMPLETED -> {
                    delay(restoreDelayMs)
                    restoreClipboard(clipboard, snapshot)
                    SettledAttempt(
                        result = InsertionResult.Inserted(InsertionResult.Inserted.Method.PASTE),
                        operation = paste,
                    )
                }
                FocusedFieldOutcome.PASSWORD_FIELD -> {
                    restoreClipboard(clipboard, snapshot)
                    SettledAttempt(
                        result = InsertionResult.Refused(InsertionResult.Refused.Reason.PASSWORD_FIELD),
                        operation = paste,
                    )
                }
                FocusedFieldOutcome.NO_EDITABLE_FIELD -> {
                    leaveTranscript("paste found no editable field")
                    SettledAttempt(
                        result = InsertionResult.Refused(InsertionResult.Refused.Reason.NO_EDITABLE_FIELD),
                        operation = paste,
                    )
                }
                FocusedFieldOutcome.ACTION_UNSUPPORTED,
                FocusedFieldOutcome.FAILED,
                -> {
                    leaveTranscript("ACTION_PASTE reported ${paste.outcome}")
                    SettledAttempt(
                        result = InsertionResult.Failed("ACTION_PASTE reported ${paste.outcome}"),
                        operation = paste,
                    )
                }
            }
        } catch (exception: CancellationException) {
            restoreClipboard(clipboard, snapshot)
            throw exception
        } catch (exception: Exception) {
            restoreClipboard(clipboard, snapshot)
            SettledAttempt(
                result = InsertionResult.Failed("Insertion threw ${exception.javaClass.simpleName}"),
                operation = null,
            )
        }
    }

    /**
     * Builds the transcript clip with [ClipDescription.EXTRA_IS_SENSITIVE]
     * set from the moment it is placed, so system previews and clipboard
     * history redact it. Applies to the transcript clip only — the user's
     * snapshot clip is always restored byte-identical, never re-flagged.
     */
    private fun sensitiveTranscriptClip(text: String): ClipData {
        val clip = ClipData.newPlainText(CLIP_LABEL, text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        return clip
    }

    /**
     * Best-effort read of the user's current clip. Platforms that deny the
     * read (no input focus) yield null, which restoration treats as
     * "restore to empty" rather than leaving the transcript behind.
     */
    private fun readSnapshot(clipboard: ClipboardManager): ClipData? =
        try {
            clipboard.primaryClip
        } catch (exception: Exception) {
            Log.w(TAG, "Could not read the current clipboard; restore will clear it", exception)
            null
        }

    /**
     * Undeliverable outcome: the sensitive-flagged transcript clip stays on
     * the clipboard so the user can retrieve it via the clipboard overlay.
     * Logs the decision only — never the transcript text.
     */
    private fun leaveTranscript(reason: String) {
        Log.i(TAG, "Transcript undeliverable ($reason); leaving it on the clipboard")
    }

    /** Puts [snapshot] back, or an empty clip when there was nothing to snapshot. Never throws. */
    private fun restoreClipboard(clipboard: ClipboardManager, snapshot: ClipData?) {
        try {
            clipboard.setPrimaryClip(snapshot ?: ClipData.newPlainText(CLIP_LABEL, ""))
        } catch (exception: Exception) {
            Log.w(TAG, "Could not restore the previous clipboard", exception)
        }
    }

    private companion object {
        const val TAG: String = "BubbleOverlay"
        const val CLIP_LABEL: String = "Bloviate dictation"

        /**
         * How long the transcript stays on the clipboard after
         * `ACTION_PASTE` before the user's previous clip is restored: long
         * enough for the host app to read it while handling the paste,
         * short enough to feel instant.
         */
        const val CLIPBOARD_RESTORE_DELAY_MS: Long = 400L
    }
}
