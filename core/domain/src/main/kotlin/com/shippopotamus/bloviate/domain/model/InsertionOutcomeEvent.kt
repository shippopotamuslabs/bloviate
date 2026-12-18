package com.shippopotamus.bloviate.domain.model

/**
 * One settled insertion attempt, as telemetry records it (BLO-239).
 * A single event value — not a primitive list — so the invariants
 * travel with the type (the [WatchdogExpired] precedent): [census]
 * is meaningful only when no stage located a field, and a password
 * refusal's [hostPackageName] is suppressed at the telemetry
 * boundary, never here.
 *
 * Carries no field content and no transcript text: outcome, stage,
 * package, and structural flags only.
 */
data class InsertionOutcomeEvent(
    val result: InsertionResult,
    val locatedBy: FieldLocationStage,
    val hostPackageName: String?,
    val census: WindowNodeCensus?,
)
