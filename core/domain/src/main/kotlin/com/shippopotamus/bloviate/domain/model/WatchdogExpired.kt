package com.shippopotamus.bloviate.domain.model

/**
 * A keyboard watchdog arm expired without the signals converging
 * (BLO-236): the watcher's last published [focusState], the keyboard
 * reading it was stuck on, the window-type census at expiry (types
 * only), which arm it was ([mirrored]: the ENC-186 focus mirror vs the
 * classic keyboard arm), and how many polls the arm ran. One event
 * value across the telemetry boundary instead of a primitive list.
 */
data class WatchdogExpired(
    val focusState: FieldFocusState,
    val keyboardVisible: Boolean,
    val windowCensus: String,
    val mirrored: Boolean,
    val polls: Int,
)
