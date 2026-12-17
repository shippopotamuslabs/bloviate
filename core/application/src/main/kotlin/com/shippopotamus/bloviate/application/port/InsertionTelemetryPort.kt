package com.shippopotamus.bloviate.application.port

import com.shippopotamus.bloviate.domain.model.InsertionOutcomeEvent

/**
 * Records insertion outcomes for off-device diagnosis (BLO-239).
 * BLO-236's bubble telemetry rides breadcrumbs and custom keys, which
 * only leave the device attached to a crash or non-fatal — so a
 * successful bubble show followed by a failed insertion (the Muse
 * app repro: stream fine, insertion `NO_EDITABLE_FIELD`, transcript
 * to the clipboard) left no record at all. This port makes every
 * insertion attempt an uploadable event.
 *
 * Privacy: the event carries outcome kinds, stage names, package
 * names, and a node census of class names and structural flags only —
 * never field content or transcript text. A password field's package
 * is suppressed at the boundary, as on the BLO-236 ports.
 *
 * Every method must never throw: behavior outranks telemetry, always.
 */
interface InsertionTelemetryPort {

    /** One insertion attempt settled; see [InsertionOutcomeEvent] for what rides along. */
    fun recordInsertionOutcome(event: InsertionOutcomeEvent)
}
