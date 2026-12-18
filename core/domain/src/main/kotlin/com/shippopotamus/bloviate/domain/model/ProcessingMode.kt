package com.shippopotamus.bloviate.domain.model

/**
 * Where dictation audio is processed. [ON_DEVICE] is the default and the
 * fallback: audio never leaves the phone. [CLOUD] is opt-in (BLO-234):
 * the user picks it in Setup, audio goes to the cloud transcription
 * service, and any cloud failure falls back to the on-device engine so a
 * dictation is never lost. The persisted user choice lives behind
 * `ProcessingModePreferencePort`; each engine also tags itself with the
 * mode it serves.
 */
enum class ProcessingMode {
    ON_DEVICE,
    CLOUD,
}
