package com.shippopotamus.bloviate.data

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.shippopotamus.bloviate.application.port.BubbleVisibilityTelemetryPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionTelemetryPort
import com.shippopotamus.bloviate.domain.model.BubbleVisibilityCommand
import com.shippopotamus.bloviate.domain.model.BubbleVisibilitySnapshot
import com.shippopotamus.bloviate.domain.model.FieldFocusState
import com.shippopotamus.bloviate.domain.model.WatchdogExpired
import javax.inject.Inject
import javax.inject.Singleton

/** A cloud streaming session settled as unavailable for an unexpected reason (BLO-236). */
class CloudStreamUnavailableException(val reason: String) :
    Exception("cloud stream unavailable: $reason")

/**
 * The BLO-236 telemetry ports over Firebase Crashlytics, in the
 * [CrashlyticsStyleTelemetry] pattern (BLO-167): transitions land as
 * log lines plus custom keys, and an unexpected cloud-stream death is
 * reported as a non-fatal so it is visible in Crashlytics without adb.
 * Expected, recovered conditions — watchdog expiry, a stream death the
 * fallback chain absorbs, the fallback itself — are keys and log lines
 * only, so they cannot flood Crashlytics and mask real failures.
 *
 * Privacy: enum states, package names, and reason codes only — never
 * field content, transcripts, or audio — and a **password field's
 * package is suppressed**: which app a password was typed into never
 * leaves the device.
 *
 * Everything is fail-safe: [failSafe] catches [Throwable], so a
 * telemetry failure (including an [Error] from the Crashlytics
 * surface) degrades to the local [Log] line and can never strand the
 * behavior the event was riding along with. There is no JVM seam for
 * the Crashlytics static surface.
 */
@Singleton
class CrashlyticsBubbleTelemetry @Inject constructor() :
    BubbleVisibilityTelemetryPort,
    CloudTranscriptionTelemetryPort {

    override fun recordFocusTransition(state: FieldFocusState) {
        failSafe("focus") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FOCUS_KIND, state.kindName)
            crashlytics.setCustomKey(KEY_FOCUS_PACKAGE, state.telemetryPackage())
            crashlytics.log("bubble focus -> ${state.telemetryDescribe()}")
        }
    }

    override fun recordKeyboardTransition(visible: Boolean, windowCensus: String) {
        failSafe("keyboard") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_KEYBOARD_VISIBLE, visible)
            crashlytics.log("bubble keyboard visible -> $visible (window types: $windowCensus)")
        }
    }

    override fun recordVisibilityCommand(
        command: BubbleVisibilityCommand,
        snapshot: BubbleVisibilitySnapshot,
        windowVisible: Boolean,
    ) {
        failSafe("command") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FOCUS_KIND, snapshot.focusState.kindName)
            crashlytics.setCustomKey(KEY_FOCUS_PACKAGE, snapshot.focusState.telemetryPackage())
            crashlytics.setCustomKey(KEY_KEYBOARD_VISIBLE, snapshot.keyboardVisible)
            crashlytics.setCustomKey(KEY_BAR_ACTIVE, snapshot.barActive)
            crashlytics.setCustomKey(KEY_DISMISSED, snapshot.dismissedThisFieldSession)
            crashlytics.setCustomKey(KEY_BUBBLE_VISIBLE, snapshot.bubbleVisible)
            crashlytics.setCustomKey(KEY_WINDOW_VISIBLE, windowVisible)
            crashlytics.log(
                "bubble command=$command focus=${snapshot.focusState.kindName}" +
                    " keyboardVisible=${snapshot.keyboardVisible} barActive=${snapshot.barActive}" +
                    " dismissed=${snapshot.dismissedThisFieldSession} bubbleVisible=${snapshot.bubbleVisible}" +
                    " windowVisible=$windowVisible",
            )
        }
    }

    override fun recordWatchdogExpired(event: WatchdogExpired) {
        failSafe("watchdog-expired") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FOCUS_KIND, event.focusState.kindName)
            crashlytics.setCustomKey(KEY_FOCUS_PACKAGE, event.focusState.telemetryPackage())
            crashlytics.setCustomKey(KEY_KEYBOARD_VISIBLE, event.keyboardVisible)
            crashlytics.setCustomKey(KEY_WATCHDOG_MIRRORED, event.mirrored)
            crashlytics.log(
                "bubble watchdog expired focus=${event.focusState.telemetryDescribe()}" +
                    " keyboardVisible=${event.keyboardVisible} mirrored=${event.mirrored}" +
                    " polls=${event.polls} (window types: ${event.windowCensus})",
            )
        }
    }

    override fun recordStreamUnavailable(reason: String) {
        failSafe("stream") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_STREAM_REASON, reason)
            crashlytics.log("cloud stream unavailable reason=$reason")
            // Only an unexpected death is a non-fatal: the expected
            // codes are the ones the fallback chain recovers from by
            // design, and recording every recovered dictation would
            // flood Crashlytics and mask real failures.
            if (reason !in EXPECTED_STREAM_REASONS) {
                crashlytics.recordException(CloudStreamUnavailableException(reason))
            }
        }
    }

    override fun recordCloudFallback(reason: String, cause: Throwable?) {
        failSafe("cloud-fallback") {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey(KEY_FALLBACK_REASON, reason)
            crashlytics.log(
                "cloud transcription fell back to on-device reason=$reason" +
                    (cause?.let { " cause=${it.javaClass.simpleName}" } ?: ""),
            )
        }
    }

    /**
     * The package as telemetry may carry it: empty when no field is
     * focused (which also clears a stale key from an earlier field
     * session), and empty for a password field — kind only, so which
     * app a password was typed into never leaves the device.
     */
    private fun FieldFocusState.telemetryPackage(): String =
        if (this is FieldFocusState.PasswordFocus) "" else packageNameOrNull ?: ""

    /** [describeForLog] with the password package suppressed, per [telemetryPackage]. */
    private fun FieldFocusState.telemetryDescribe(): String =
        if (this is FieldFocusState.PasswordFocus) kindName else describeForLog()

    /** Telemetry never throws into behavior: a failure degrades to a local log line. */
    private inline fun failSafe(event: String, block: () -> Unit) {
        try {
            block()
        } catch (throwable: Throwable) {
            Log.d(TAG, "bubble telemetry dropped event=$event", throwable)
        }
    }

    private companion object {
        const val TAG: String = "BubbleTelemetry"
        const val KEY_FOCUS_KIND: String = "bubble_focus_kind"
        const val KEY_FOCUS_PACKAGE: String = "bubble_focus_package"
        const val KEY_KEYBOARD_VISIBLE: String = "bubble_keyboard_visible"
        const val KEY_BAR_ACTIVE: String = "bubble_bar_active"
        const val KEY_DISMISSED: String = "bubble_dismissed"
        const val KEY_BUBBLE_VISIBLE: String = "bubble_visible"
        const val KEY_WINDOW_VISIBLE: String = "bubble_window_visible"
        const val KEY_WATCHDOG_MIRRORED: String = "bubble_watchdog_mirrored"
        const val KEY_STREAM_REASON: String = "cloud_stream_death_reason"
        const val KEY_FALLBACK_REASON: String = "cloud_fallback_reason"

        /**
         * Stream-death reasons the fallback chain recovers from by
         * design: no signed-in user, cloud not configured for this
         * build, the relay too slow to go live (BLO-237's cold-start
         * budget), and a stream replaced by a newer one (internal
         * bookkeeping, not a failure). Keys and a log line carry them;
         * a non-fatal is reserved for reasons outside this set.
         */
        val EXPECTED_STREAM_REASONS: Set<String> =
            setOf("no-auth", "cloud-unconfigured", "relay-slow", "stream-replaced")
    }
}
