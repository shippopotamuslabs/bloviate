package com.shippopotamus.bloviate.data

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.shippopotamus.bloviate.application.port.BubbleTelemetryPort
import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState
import javax.inject.Inject
import javax.inject.Singleton

/** A keyboard watchdog arm expired with the signals still unconverged (BLO-236). */
class BubbleWatchdogExpiredException(message: String) : Exception(message)

/** A cloud streaming session settled as unavailable (BLO-236). */
class CloudStreamUnavailableException(val reason: String) :
    Exception("cloud stream unavailable: $reason")

/**
 * [BubbleTelemetryPort] over Firebase Crashlytics (BLO-236), in the
 * [CrashlyticsStyleTelemetry] pattern (BLO-167): transitions land as
 * log lines plus custom keys, and the two diagnosable failure moments —
 * a watchdog arm expiring unconverged and a cloud stream dying — are
 * reported as non-fatals so they are visible in Crashlytics without
 * adb. Enum states, package names, and reason codes only: never field
 * content, transcripts, or audio. Everything is fail-safe: a missing
 * FirebaseApp in odd runtimes degrades to the local [Log] line only.
 * There is no JVM seam for the Crashlytics static surface.
 */
@Singleton
class CrashlyticsBubbleTelemetry @Inject constructor() : BubbleTelemetryPort {

    override fun recordFocusTransition(state: FieldFocusState) {
        failSafe("focus") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FOCUS_KIND, state.kindName())
            state.packageNameOrNull()?.let { crashlytics.setCustomKey(KEY_FOCUS_PACKAGE, it) }
            crashlytics.log("bubble focus -> ${state.describe()}")
        }
    }

    override fun recordKeyboardTransition(visible: Boolean, windowCensus: String) {
        failSafe("keyboard") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_KEYBOARD_VISIBLE, visible)
            crashlytics.log("bubble keyboard visible -> $visible (window types: $windowCensus)")
        }
    }

    override fun recordVisibilityCommand(command: String, snapshot: BubbleVisibilitySnapshot) {
        failSafe("command") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FOCUS_KIND, snapshot.focusKind)
            snapshot.focusPackage?.let { crashlytics.setCustomKey(KEY_FOCUS_PACKAGE, it) }
            crashlytics.setCustomKey(KEY_KEYBOARD_VISIBLE, snapshot.keyboardVisible)
            crashlytics.setCustomKey(KEY_BAR_ACTIVE, snapshot.barActive)
            crashlytics.setCustomKey(KEY_DISMISSED, snapshot.dismissedThisFieldSession)
            crashlytics.setCustomKey(KEY_BUBBLE_VISIBLE, snapshot.bubbleVisible)
            crashlytics.log(
                "bubble command=$command focus=${snapshot.focusKind}" +
                    " keyboardVisible=${snapshot.keyboardVisible} barActive=${snapshot.barActive}" +
                    " dismissed=${snapshot.dismissedThisFieldSession} bubbleVisible=${snapshot.bubbleVisible}",
            )
        }
    }

    override fun recordWatchdogExpired(
        focusState: FieldFocusState,
        keyboardVisible: Boolean,
        windowCensus: String,
        mirrored: Boolean,
        polls: Int,
    ) {
        failSafe("watchdog-expired") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FOCUS_KIND, focusState.kindName())
            focusState.packageNameOrNull()?.let { crashlytics.setCustomKey(KEY_FOCUS_PACKAGE, it) }
            crashlytics.setCustomKey(KEY_KEYBOARD_VISIBLE, keyboardVisible)
            crashlytics.setCustomKey(KEY_WATCHDOG_MIRRORED, mirrored)
            crashlytics.log(
                "bubble watchdog expired focus=${focusState.describe()} keyboardVisible=$keyboardVisible" +
                    " mirrored=$mirrored polls=$polls (window types: $windowCensus)",
            )
            crashlytics.recordException(
                BubbleWatchdogExpiredException(
                    "focus=${focusState.describe()} keyboardVisible=$keyboardVisible" +
                        " mirrored=$mirrored polls=$polls windowTypes=$windowCensus",
                ),
            )
        }
    }

    override fun recordStreamUnavailable(reason: String) {
        failSafe("stream") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_STREAM_REASON, reason)
            crashlytics.log("cloud stream unavailable reason=$reason")
            crashlytics.recordException(CloudStreamUnavailableException(reason))
        }
    }

    override fun recordCloudFallback(reason: String, cause: Throwable?) {
        failSafe("cloud-fallback") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FALLBACK_REASON, reason)
            crashlytics.log("cloud transcription fell back to on-device reason=$reason")
            if (cause != null) crashlytics.recordException(cause)
        }
    }

    /** Telemetry never throws into behavior: a failure degrades to a local log line. */
    private inline fun failSafe(event: String, block: () -> Unit) {
        try {
            block()
        } catch (exception: Exception) {
            Log.d(TAG, "bubble telemetry dropped event=$event", exception)
        }
    }

    private fun FieldFocusState.kindName(): String = when (this) {
        FieldFocusState.NoEditableFocus -> "NoEditableFocus"
        is FieldFocusState.EditableFocus -> "EditableFocus"
        is FieldFocusState.PasswordFocus -> "PasswordFocus"
    }

    private fun FieldFocusState.packageNameOrNull(): String? = when (this) {
        is FieldFocusState.EditableFocus -> packageName
        is FieldFocusState.PasswordFocus -> packageName
        FieldFocusState.NoEditableFocus -> null
    }

    private fun FieldFocusState.describe(): String = when (this) {
        FieldFocusState.NoEditableFocus -> "NoEditableFocus"
        is FieldFocusState.EditableFocus -> "EditableFocus(package=$packageName)"
        is FieldFocusState.PasswordFocus -> "PasswordFocus(package=$packageName)"
    }

    private companion object {
        const val TAG: String = "BubbleTelemetry"
        const val KEY_FOCUS_KIND: String = "bubble_focus_kind"
        const val KEY_FOCUS_PACKAGE: String = "bubble_focus_package"
        const val KEY_KEYBOARD_VISIBLE: String = "bubble_keyboard_visible"
        const val KEY_BAR_ACTIVE: String = "bubble_bar_active"
        const val KEY_DISMISSED: String = "bubble_dismissed"
        const val KEY_BUBBLE_VISIBLE: String = "bubble_visible"
        const val KEY_WATCHDOG_MIRRORED: String = "bubble_watchdog_mirrored"
        const val KEY_STREAM_REASON: String = "cloud_stream_death_reason"
        const val KEY_FALLBACK_REASON: String = "cloud_fallback_reason"
    }
}
