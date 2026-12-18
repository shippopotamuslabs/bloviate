package com.shippopotamus.bloviate.presentation

import com.shippopotamus.bloviate.application.port.AuthState
import com.shippopotamus.bloviate.application.port.CloudTranscriptionStatus
import com.shippopotamus.bloviate.domain.model.BubbleAppearance
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import com.shippopotamus.bloviate.domain.model.BubbleShape
import com.shippopotamus.bloviate.domain.model.BubbleSize
import com.shippopotamus.bloviate.domain.model.BubbleTint

/**
 * Presentation-only mapping of the account state (ENC-197; gate
 * relaxed by BLO-178): [Loading] waits, [SignedOut] and [SignedIn]
 * both reach the app shell — signed-out users keep on-device dictation
 * and mechanical styles, with cloud styles locked. Carries display
 * strings only — never the domain [AuthState] or Firebase types.
 */
sealed interface AuthUi {

    /** The cached session has not been read yet; the shell waits. */
    data object Loading : AuthUi

    /** No Google session: the shell shows, with the signed-out account card. */
    data object SignedOut : AuthUi

    /** A Google-signed-in user: the launcher shows the app shell. */
    data class SignedIn(
        val displayName: String?,
        val email: String?,
    ) : AuthUi
}

internal fun AuthState.toUi(): AuthUi =
    when (this) {
        AuthState.Loading -> AuthUi.Loading
        AuthState.Unauthenticated -> AuthUi.SignedOut
        is AuthState.Authenticated ->
            AuthUi.SignedIn(displayName = user.displayName, email = user.email)
    }

/** Presentation-only mapping of the user's selected dictation engine. */
enum class DictationEngineUi {
    WHISPER,
    PARAKEET,
}

/** Presentation-only mapping of where dictation audio is processed (BLO-234). */
enum class ProcessingModeUi {
    ON_DEVICE,
    CLOUD,
}

/** The UI form of a domain [ProcessingMode] (BLO-234). */
fun ProcessingMode.toUi(): ProcessingModeUi =
    when (this) {
        ProcessingMode.ON_DEVICE -> ProcessingModeUi.ON_DEVICE
        ProcessingMode.CLOUD -> ProcessingModeUi.CLOUD
    }

/** The domain form of this UI mode, for the select use case (BLO-234). */
fun ProcessingModeUi.toDomain(): ProcessingMode =
    when (this) {
        ProcessingModeUi.ON_DEVICE -> ProcessingMode.ON_DEVICE
        ProcessingModeUi.CLOUD -> ProcessingMode.CLOUD
    }

/** Presentation-only mapping of the cloud transcription service's state (BLO-234). */
enum class CloudStatusUi {

    /** No check has completed yet this session. */
    CHECKING,

    /** The service is configured and reachable. */
    READY,

    /** The service has no provider key yet; cloud dictation cannot run. */
    NOT_SET_UP,

    /** The last check or call failed (offline, service down, signed out). */
    NO_CONNECTION,
}

/** The UI form of a [CloudTranscriptionStatus] (BLO-234). */
fun CloudTranscriptionStatus.toUi(): CloudStatusUi =
    when (this) {
        CloudTranscriptionStatus.UNKNOWN -> CloudStatusUi.CHECKING
        CloudTranscriptionStatus.AVAILABLE -> CloudStatusUi.READY
        CloudTranscriptionStatus.UNCONFIGURED -> CloudStatusUi.NOT_SET_UP
        CloudTranscriptionStatus.UNREACHABLE -> CloudStatusUi.NO_CONNECTION
    }

/**
 * The fallback in effect on the status screen: the user [selected] one
 * engine, but its model is not Ready yet, so dictation is currently
 * running on the [effective] engine (ENC-54 default flip). Null in the UI
 * state whenever the selected engine is the one in use — or when neither
 * model is Ready and there is no fallback to report.
 */
data class EngineFallbackUi(
    val selected: DictationEngineUi,
    val effective: DictationEngineUi,
)

/** Presentation-only mapping of a transcription model's lifecycle state. */
sealed interface ModelUiStatus {

    /** No model file on the device yet. */
    data object Absent : ModelUiStatus

    /** Download in flight; [percent] is 0..100. */
    data class Downloading(val percent: Int) : ModelUiStatus

    /** Model downloaded and verified; dictation is available. */
    data object Ready : ModelUiStatus

    /** The last download attempt failed; [reason] is shown verbatim. */
    data class Failed(val reason: String) : ModelUiStatus
}

/** The first thing standing between the user and dictation, in gate order (ENC-75). */
enum class SetupBlocker {
    WATCHER,

    /** The watcher is enabled in settings but its service is not connected (ENC-129 supervision). */
    WATCHER_DISCONNECTED,
    OVERLAY,
    MICROPHONE,
    MODEL,
    BUBBLE,

    /** The bubble is wanted but not running — a tap away, not a settings errand (BLO-189). */
    BUBBLE_NOT_RUNNING,
}

/**
 * The Setup header pill's verdict (ENC-75): either everything dictation
 * needs is in place, or the first blocker in gate order. Derived from
 * [MainUiState] by [setupStatus] — a pure function of view state, so
 * the pill can never disagree with the rows below it.
 */
sealed interface SetupStatusUi {

    /** Watcher, overlay, microphone, a ready model, and the bubble are all in place. */
    data object Ready : SetupStatusUi

    /** Dictation is blocked; [blocker] is the first gate that fails. */
    data class Blocked(val blocker: SetupBlocker) : SetupStatusUi
}

/**
 * Derives the header-pill verdict from this state. Gate order is the
 * order a user must fix things in: the watcher (without it no field is
 * ever spotted), its connection (an enabled-but-disconnected watcher
 * spots nothing either, ENC-129), the overlay permission (without it
 * the bubble cannot draw), the microphone, a downloaded model (either
 * engine counts — dictation works on whichever is ready), and finally
 * the bubble itself, a projection of [bubbleServiceStatus]: wanted
 * but down reads [SetupBlocker.BUBBLE_NOT_RUNNING], switched off reads
 * [SetupBlocker.BUBBLE], running reads [SetupStatusUi.Ready] (BLO-189).
 * The model gate is really a transcription-path gate (BLO-234): a
 * downloaded model satisfies it, and so does cloud mode once the cloud
 * service has answered Ready — but cloud mode alone does not. A
 * cloud-only user whose service is unconfigured or unreachable has no
 * working path, and the pill says so instead of claiming Ready.
 */
fun MainUiState.setupStatus(): SetupStatusUi =
    when {
        !watcherEnabled -> SetupStatusUi.Blocked(SetupBlocker.WATCHER)
        !watcherConnected -> SetupStatusUi.Blocked(SetupBlocker.WATCHER_DISCONNECTED)
        !overlayPermissionGranted -> SetupStatusUi.Blocked(SetupBlocker.OVERLAY)
        !micPermissionGranted -> SetupStatusUi.Blocked(SetupBlocker.MICROPHONE)
        !transcriptionPathReady() -> SetupStatusUi.Blocked(SetupBlocker.MODEL)
        else ->
            when (bubbleServiceStatus()) {
                BubbleStatusUi.RUNNING -> SetupStatusUi.Ready
                BubbleStatusUi.NOT_RUNNING -> SetupStatusUi.Blocked(SetupBlocker.BUBBLE_NOT_RUNNING)
                BubbleStatusUi.OFF -> SetupStatusUi.Blocked(SetupBlocker.BUBBLE)
            }
    }

/** Whether any transcription path can take a dictation right now (BLO-234). */
private fun MainUiState.transcriptionPathReady(): Boolean =
    whisperModelStatus is ModelUiStatus.Ready ||
        parakeetModelStatus is ModelUiStatus.Ready ||
        (selectedMode == ProcessingModeUi.CLOUD && cloudStatus == CloudStatusUi.READY)

/**
 * The bubble's steady states for the Setup rows (BLO-189): running,
 * wanted but down, or switched off by the user.
 */
enum class BubbleStatusUi {
    RUNNING,
    NOT_RUNNING,
    OFF,
}

/**
 * The bubble row's status: [BubbleStatusUi.RUNNING] while the service
 * runs — even while a stop is in flight — else
 * [BubbleStatusUi.NOT_RUNNING] while the bubble is wanted, else
 * [BubbleStatusUi.OFF].
 */
fun MainUiState.bubbleServiceStatus(): BubbleStatusUi =
    when {
        bubbleServiceRunning -> BubbleStatusUi.RUNNING
        bubbleEnabled -> BubbleStatusUi.NOT_RUNNING
        else -> BubbleStatusUi.OFF
    }

/** Presentation-only mapping of the bubble size steps (ENC-68). */
enum class BubbleSizeUi {
    SMALL,
    MEDIUM,
    LARGE,
}

/** Presentation-only mapping of the bubble silhouettes (ENC-68; circle merged into pill in ENC-122). */
enum class BubbleShapeUi {
    PILL,
    SQUIRCLE,
    COOKIE,
    CLOVER,
    ARCH,
}

/** Presentation-only mapping of the bubble tints, under their user-facing names (ENC-68). */
enum class BubbleTintUi {
    INDIGO,
    NEUTRAL,
    GREEN,
    AMBER,
    ROSE,
    SKY,
}

/**
 * The Setup screen's bubble-look state (ENC-68): the user's opacity,
 * size, silhouette, and tint, mapped from the domain [BubbleAppearance]
 * by the ViewModel so no domain type reaches a composable.
 */
data class BubbleAppearanceUi(
    val opacity: Float = 1f,
    val size: BubbleSizeUi = BubbleSizeUi.MEDIUM,
    val shape: BubbleShapeUi = BubbleShapeUi.PILL,
    val tint: BubbleTintUi = BubbleTintUi.INDIGO,
)

internal fun BubbleSizeUi.toDomain(): BubbleSize =
    when (this) {
        BubbleSizeUi.SMALL -> BubbleSize.SMALL
        BubbleSizeUi.MEDIUM -> BubbleSize.MEDIUM
        BubbleSizeUi.LARGE -> BubbleSize.LARGE
    }

internal fun BubbleSize.toUi(): BubbleSizeUi =
    when (this) {
        BubbleSize.SMALL -> BubbleSizeUi.SMALL
        BubbleSize.MEDIUM -> BubbleSizeUi.MEDIUM
        BubbleSize.LARGE -> BubbleSizeUi.LARGE
    }

internal fun BubbleShapeUi.toDomain(): BubbleShape =
    when (this) {
        BubbleShapeUi.PILL -> BubbleShape.PILL
        BubbleShapeUi.SQUIRCLE -> BubbleShape.SQUIRCLE
        BubbleShapeUi.COOKIE -> BubbleShape.COOKIE
        BubbleShapeUi.CLOVER -> BubbleShape.CLOVER
        BubbleShapeUi.ARCH -> BubbleShape.ARCH
    }

internal fun BubbleShape.toUi(): BubbleShapeUi =
    when (this) {
        BubbleShape.PILL -> BubbleShapeUi.PILL
        BubbleShape.SQUIRCLE -> BubbleShapeUi.SQUIRCLE
        BubbleShape.COOKIE -> BubbleShapeUi.COOKIE
        BubbleShape.CLOVER -> BubbleShapeUi.CLOVER
        BubbleShape.ARCH -> BubbleShapeUi.ARCH
    }

internal fun BubbleTintUi.toDomain(): BubbleTint =
    when (this) {
        BubbleTintUi.INDIGO -> BubbleTint.INDIGO
        BubbleTintUi.NEUTRAL -> BubbleTint.NEUTRAL
        BubbleTintUi.GREEN -> BubbleTint.SUCCESS
        BubbleTintUi.AMBER -> BubbleTint.WARNING
        BubbleTintUi.ROSE -> BubbleTint.DANGER
        BubbleTintUi.SKY -> BubbleTint.INFO
    }

internal fun BubbleTint.toUi(): BubbleTintUi =
    when (this) {
        BubbleTint.INDIGO -> BubbleTintUi.INDIGO
        BubbleTint.NEUTRAL -> BubbleTintUi.NEUTRAL
        BubbleTint.SUCCESS -> BubbleTintUi.GREEN
        BubbleTint.WARNING -> BubbleTintUi.AMBER
        BubbleTint.DANGER -> BubbleTintUi.ROSE
        BubbleTint.INFO -> BubbleTintUi.SKY
    }

internal fun BubbleAppearance.toUi(): BubbleAppearanceUi =
    BubbleAppearanceUi(
        opacity = opacity,
        size = size.toUi(),
        shape = shape.toUi(),
        tint = tint.toUi(),
    )

/** Which step of the account-deletion flow is showing (BLO-178). */
enum class DeletionStepUi {
    NONE,
    CONFIRM,
    FINAL,
}

/**
 * Transient account-deletion surface state (BLO-178): the dialog step,
 * the in-flight flag, the last failure's user-facing message, and the
 * deleted confirmation note. Never persisted.
 */
data class AccountDeletionUi(
    val step: DeletionStepUi = DeletionStepUi.NONE,
    val isDeleting: Boolean = false,
    val error: String? = null,
    val accountDeleted: Boolean = false,
)

/** The report reasons as presentation values (BLO-148); the ViewModel maps them to the port enum. */
enum class ReportReasonUi {
    OFFENSIVE,
    SEXUAL,
    HATEFUL,
    WRONG,
    OTHER,
}

/**
 * Transient output-report surface state (BLO-148): whether the reason
 * picker is open, whether a submission is in flight, the last failure's
 * message, the key of the result already reported (that result's button
 * stays disabled), and the sent confirmation. Never persisted.
 * [reportedKey] matches [LastDictationUi.reportKey].
 */
data class ReportUi(
    val pickerOpen: Boolean = false,
    val isSubmitting: Boolean = false,
    val error: String? = null,
    val reportedKey: String? = null,
    val reportSent: Boolean = false,
)

/**
 * The Setup card for this session's last styled dictation (BLO-148):
 * presentation strings only — the style id, the styled output preview,
 * and [reportKey], the identity the report state is keyed by.
 * [isReported] is true once that exact result has been reported.
 */
data class LastDictationUi(
    val styleId: String,
    val styledOutput: String,
    val reportKey: String,
    val isReported: Boolean = false,
)

/**
 * Home/status screen state: watcher enablement + connection, bubble
 * overlay permission + service state, microphone permission, and both
 * engines' model lifecycles + the engine selection. Carries no domain
 * types and never any field content. (The live field-focus state is
 * deliberately absent, ENC-142: the bubble pipeline consumes it
 * directly; Setup has no honest use for it.)
 */
data class MainUiState(
    val watcherEnabled: Boolean = false,

    /** Whether the watcher service is connected right now (ENC-129 supervision). */
    val watcherConnected: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val bubbleServiceRunning: Boolean = false,

    /**
     * Whether the user wants the bubble (BLO-189): mirrors
     * `!ResidentPresenceState.userStopped`. The switch in Permissions
     * writes it; the Dictation row only reports it.
     */
    val bubbleEnabled: Boolean = true,

    /** Whether battery optimization leaves Bloviate alone (ENC-129). */
    val batteryExempt: Boolean = false,

    /** Whether the bubble service may start itself at boot and restart after a kill (ENC-129). */
    val autoStartEnabled: Boolean = true,
    val micPermissionGranted: Boolean = false,
    val whisperModelStatus: ModelUiStatus = ModelUiStatus.Absent,
    val parakeetModelStatus: ModelUiStatus = ModelUiStatus.Absent,
    val selectedEngine: DictationEngineUi = DictationEngineUi.PARAKEET,
    val engineFallback: EngineFallbackUi? = null,

    /** Where dictation runs (BLO-234): on this device until the user opts into cloud. */
    val selectedMode: ProcessingModeUi = ProcessingModeUi.ON_DEVICE,

    /** The cloud service's last known state, for the mode card's status line (BLO-234). */
    val cloudStatus: CloudStatusUi = CloudStatusUi.CHECKING,
    val bubbleAppearance: BubbleAppearanceUi = BubbleAppearanceUi(),

    /** The account state (ENC-197, BLO-178): the shell shows for SignedOut and SignedIn alike. */
    val auth: AuthUi = AuthUi.Loading,

    /** A sign-in attempt is in flight from the Setup account card. */
    val isSigningIn: Boolean = false,

    /** The last sign-in failure's user-facing message, until dismissed or retried. */
    val signInError: String? = null,

    /** The account-deletion flow's transient state (BLO-178). */
    val deletion: AccountDeletionUi = AccountDeletionUi(),

    /** This session's last styled dictation, for the report card (BLO-148); null when none. */
    val lastDictation: LastDictationUi? = null,

    /** The output-report flow's transient state (BLO-148). */
    val report: ReportUi = ReportUi(),
)
