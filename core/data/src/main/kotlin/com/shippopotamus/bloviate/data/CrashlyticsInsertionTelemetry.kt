package com.shippopotamus.bloviate.data

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.shippopotamus.bloviate.application.port.InsertionTelemetryPort
import com.shippopotamus.bloviate.domain.model.InsertionOutcomeEvent
import com.shippopotamus.bloviate.domain.model.InsertionResult
import javax.inject.Inject
import javax.inject.Singleton

/** An insertion attempt ended without the text landing in a field (BLO-239). */
class InsertionFailedException(val outcome: String, val locatedBy: String) :
    Exception("insertion failed: outcome=$outcome locatedBy=$locatedBy")

/**
 * The [InsertionTelemetryPort] over Firebase Crashlytics (BLO-239),
 * its own class in the [CrashlyticsStyleTelemetry] pattern (BLO-167):
 * every settled attempt lands as custom keys plus a log line, and an
 * undelivered attempt is also recorded as a non-fatal — keys and log
 * lines alone only leave the device attached to a crash or non-fatal,
 * and a failed insertion produces neither on its own, so without the
 * non-fatal it would leave no record at all (the gap this ticket
 * closes). Volume stays bounded by construction: one event per
 * user-initiated dictation, grouped by Crashlytics into a single
 * issue per outcome/stage pair. Delivered insertions and password
 * refusals — the gate working as designed — stay keys-and-log only.
 *
 * Privacy: outcome kinds, stage names, package names, and a node
 * census of class names and structural flags only — never field
 * content or transcript text — and a **password refusal suppresses
 * the package**: which app a password was typed into never leaves
 * the device.
 *
 * Everything is fail-safe: a telemetry failure degrades to the local
 * [Log] line and can never strand the behavior the event was riding
 * along with. There is no JVM seam for the Crashlytics static surface.
 */
@Singleton
class CrashlyticsInsertionTelemetry @Inject constructor() : InsertionTelemetryPort {

    override fun recordInsertionOutcome(event: InsertionOutcomeEvent) {
        failSafe {
            val crashlytics = FirebaseCrashlytics.getInstance()
            val result = event.result
            val outcome = result.telemetryOutcome()
            crashlytics.setCustomKey(KEY_INSERTION_OUTCOME, outcome)
            crashlytics.setCustomKey(KEY_INSERTION_LOCATED_BY, event.locatedBy.name)
            // A password refusal suppresses the package, exactly as a
            // password focus state does on the bubble ports.
            val isPasswordRefusal = result is InsertionResult.Refused &&
                result.reason == InsertionResult.Refused.Reason.PASSWORD_FIELD
            crashlytics.setCustomKey(
                KEY_INSERTION_PACKAGE,
                if (isPasswordRefusal) "" else event.hostPackageName ?: "",
            )
            // Always written (empty when this attempt has no census):
            // custom keys are global, so a census left over from an
            // earlier attempt would otherwise attach itself to
            // unrelated later events.
            crashlytics.setCustomKey(
                KEY_INSERTION_CENSUS,
                event.census?.describeForLog() ?: "",
            )
            crashlytics.log(
                "insertion outcome=$outcome locatedBy=${event.locatedBy.name}" +
                    (event.census?.let { " census=${it.describeForLog()}" } ?: ""),
            )
            if (result is InsertionResult.Failed ||
                (result is InsertionResult.Refused && !isPasswordRefusal)
            ) {
                crashlytics.recordException(
                    InsertionFailedException(outcome, event.locatedBy.name),
                )
            }
        }
    }

    /** Stable outcome name for telemetry keys: the variant, plus the method or reason. */
    private fun InsertionResult.telemetryOutcome(): String = when (this) {
        is InsertionResult.Inserted -> "INSERTED_${method.name}"
        is InsertionResult.Refused -> "REFUSED_${reason.name}"
        is InsertionResult.Failed -> "FAILED"
    }

    /** Telemetry never throws into behavior: a failure degrades to a local log line. */
    private inline fun failSafe(block: () -> Unit) {
        try {
            block()
        } catch (throwable: Throwable) {
            Log.d(TAG, "insertion telemetry dropped event", throwable)
        }
    }

    private companion object {
        const val TAG: String = "InsertionTelemetry"
        const val KEY_INSERTION_OUTCOME: String = "insertion_outcome"
        const val KEY_INSERTION_LOCATED_BY: String = "insertion_located_by"
        const val KEY_INSERTION_PACKAGE: String = "insertion_host_package"
        const val KEY_INSERTION_CENSUS: String = "insertion_window_census"
    }
}
