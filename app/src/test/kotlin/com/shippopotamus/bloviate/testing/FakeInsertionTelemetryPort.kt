package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.InsertionTelemetryPort
import com.shippopotamus.bloviate.domain.model.InsertionOutcomeEvent

/** Recording fake of the insertion-telemetry port (BLO-239): every event, in order. */
class FakeInsertionTelemetryPort : InsertionTelemetryPort {

    val events: MutableList<InsertionOutcomeEvent> = mutableListOf()

    override fun recordInsertionOutcome(event: InsertionOutcomeEvent) {
        events += event
    }
}
