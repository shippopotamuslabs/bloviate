package com.shippopotamus.bloviate.testing

import com.shippopotamus.bloviate.application.port.InsertionTelemetryPort
import com.shippopotamus.bloviate.domain.model.FieldLocationStage
import com.shippopotamus.bloviate.domain.model.InsertionResult
import com.shippopotamus.bloviate.domain.model.WindowNodeCensus

/** Recording fake of the insertion-telemetry port (BLO-239): every event, in order. */
class FakeInsertionTelemetryPort : InsertionTelemetryPort {

    data class Event(
        val result: InsertionResult,
        val locatedBy: FieldLocationStage,
        val hostPackageName: String?,
        val census: WindowNodeCensus?,
    )

    val events: MutableList<Event> = mutableListOf()

    override fun recordInsertionOutcome(
        result: InsertionResult,
        locatedBy: FieldLocationStage,
        hostPackageName: String?,
        census: WindowNodeCensus?,
    ) {
        events += Event(
            result = result,
            locatedBy = locatedBy,
            hostPackageName = hostPackageName,
            census = census,
        )
    }
}
