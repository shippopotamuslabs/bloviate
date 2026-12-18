# ARCHITECTURE_RULES.md
**Bloviate – Structural Architecture Contract v1.0**
(Adapted from Enclave `ARCHITECTURE_RULES.md` v2.4 for a single-module app.)

Non-negotiable architectural rules. Always enforce together with relevant companion contracts.

> **Gospel routing (v2):** the routed paths live here once — Principles: `contracts/gospel/engineering/principles.md`; Architecture: `contracts/gospel/android/architecture.md`; Presentation: `contracts/gospel/android/presentation.md`; Compose: `contracts/gospel/android/compose.md`. Subsection notes below name the topic only; `AGENTS.md` §1 carries the same map.

---

## 0. Platform Compliance Anchors

- **Foreground service rules (Android 14+):** the bubble service runs as a foreground service of type `microphone`. It must be started from a state the platform allows; the accessibility-triggered start path is a known platform risk and any change to it needs on-device verification (Pixel + Motorola at minimum).
- **Background work:** model downloads run through `WorkManager`. `dataSync` foreground services have a 6-hour cumulative timeout — downloads must be resumable from byte offsets and must survive process death.
- **State integrity:** `WorkManager` progress/state is the sole bridge for background-to-UI state. No singleton callbacks or static listeners for background progress.
- **API 36 UX:** `ProgressStyle` notifications are the primary interface for active journeys (model downloads); see `CODE_STYLE_RULES.md` §10.2.

**Clean Architecture Supremacy Rule (ZERO TOLERANCE – HIGHEST PRIORITY)**

The supremacy rule text lives in the gospels (topics: Principles + Architecture) — Clean Architecture /
ports-and-adapters, dependencies pointing inward toward the domain layer,
the agent MUST NEVER list (no dependency-rule violations; no Android,
Compose, Hilt, accessibility-framework, or `whisper-android`
implementation types through `domain/` public APIs; no bypassing layer
boundaries, forbidden imports, or layer responsibilities; no other
architectural pattern), and the violation response: reply with exactly
"Contract violation detected in [file]. Request explicit 'Contract Waiver'
from user." and stop. It binds here unchanged; it is no longer embedded in
this contract (GLO-13).

All rules below are non-negotiable implementations of Clean Architecture.

---

## Strict Boundaries Expansion

The shared strict-boundaries rules live in the gospels (topics: Architecture + Presentation) — the
WorkManager progress/policy/resumption rows, navigation callbacks,
single `StateFlow<UiState>`, per-screen `Scaffold`, `Channel` one-shot
events, stable Lazy keys, and the no-imports-into-`domain/` row.

**Bloviate local rows** (from the former local table; they stay binding here):

| Always | Never |
|--------|-------|
| Recycle every `AccessibilityNodeInfo` obtained from the accessibility framework. | Hold node references across events. |
| Keep the overlay window `FLAG_NOT_FOCUSABLE` (see §5.2). | Let the bubble window take focus — it steals the host field's caret and the bubble hides itself. |

## 1. Layer Boundaries

Bloviate layers are **Gradle modules plus packages** (ENC-158/ENC-159 split;
`:core:data` added by ENC-169):

```text
:core:domain       domain.model, domain.evaluator, domain.port (domain
                   services/policies only — today just TextPostProcessor; a
                   domain interface implemented inside Domain is a domain
                   service, never a port), domain.diagnostics
                   — pure Kotlin/JVM, framework-free, depends on nothing in the app
:core:application  application.usecase, application.port, application.evaluator
                   (port-chaining processors) — pure Kotlin/JVM, -> :core:domain
:core:data         data — Android library; application-port implementations:
                   persistence, downloads, platform adapters
                   -> :core:domain + :core:application
:app
 ├─ service/       FieldWatcherService, BubbleOverlayService, insertion
 ├─ presentation/  Compose UI, ViewModels, presentation models
 └─ di/            Hilt wiring (the only place ports meet implementations)
```

Outbound ports live in `:core:application`, full stop
(canon topic: Architecture): use-case- and
service-consumed ports live there. An interface
implemented inside Domain and consumed only by a domain service/evaluator
is a domain service/policy, not a port. See
`docs/architecture/application-layer-inventory.md` for the per-file ruling.

### 1.1 Dependency Direction (Strict)

The dependency-direction principles live in the gospels (topics: Principles + Architecture). Bloviate's exact module
graph — binding verbatim (see `AGENTS.md` §3.1):

```text
:core:application → :core:domain
:core:data     → application, domain   (implements application ports)
presentation/  → application, domain   (ViewModels call use cases; UI renders UiState)
service/       → application, domain   (services drive use cases only)
di/            → domain, application, data, service   (composition root)
domain/        → nothing else in the app; no Android framework types in public APIs
whisper-android (library) → consumed behind an application port; its types do not leak
                            into domain/, application/, or presentation/ APIs
```

The module graph is enforced by Gradle: `:core:domain` cannot import
`:core:application`, `:core:data`, or `:app`; `:core:application` cannot
import `:core:data` or `:app`; and `:core:data` cannot import `:app`.
**Growth path:** `:core:ui` → `:core:domain`, `:core:testing` → `:core:domain`
may be split out of `:app` later with exactly Enclave's graph; package names
map to modules one-to-one.

No reverse dependencies into `domain/` are allowed.

### 1.2 Forbidden Imports

The forbidden-imports principles live in the gospels (topic: Architecture). Bloviate's concrete
forbidden-import map:

| Package | Must NOT import |
|--------|-----------------|
| `domain/` (`:core:domain`) | `application/`, `data/`, `service/`, `presentation/`, Compose, Hilt annotations on domain types, Android framework types in public APIs, `com.shippopotamus.whisper` implementation classes |
| `application/` (`:core:application`) | `data/`, `service/`, `presentation/`, Compose, Android framework types, `com.shippopotamus.whisper` implementation classes |
| `data/` (`:core:data`) | Compose UI, `service/`, `presentation/`, `di/` (anything in `:app`) |
| `presentation/` | `data/` classes, `com.shippopotamus.whisper` types (go through use cases) |

Reusable UI code lives with the presentation layer; screens are wired by the app shell.

---

## 2. Layer Responsibilities

The general layer-responsibility rules (and the domain model policy:
rich aggregates, honest projections) live in the gospels (topics: Principles + Architecture). Bloviate's own layers:

- **`domain/` (`:core:domain`)** — Domain models, evaluators/policies, diagnostics, and domain services (never ports). Keep domain APIs free of Android/UI/storage/native implementation types. Owns the `TextPostProcessor` seam and `ProcessingMode` (see `TRANSCRIPTION_RULES.md`); `TranscriptionEngine` is an application port.
- **`application/` (`:core:application`)** — Use cases, application ports (ports consumed by use cases or services), and port-chaining processors (`StylingTextPostProcessor`, `StyleAwareTextPostProcessor`, `DictionaryAwareTextPostProcessor`). Depends only on `:core:domain`.
- **`data/` (`:core:data`)** — The infrastructure layer in this repo: `:core:data` is the legacy name for it (canon: `:core:infrastructure` — topic: Architecture; persistence is a package inside infrastructure). Implements persistence (DataStore, files), model downloads (WorkManager), and platform adapters behind application ports — translation only. Android library module; the vendored sherpa-onnx AAR lives in its `libs/`. No Compose UI.
- **`service/`** — The two long-lived platform services (accessibility watcher, bubble overlay) and text insertion. Services are thin: they translate platform events into use-case calls and render bubble state.
- **`presentation/`** — Compose UI and presentation logic (settings, onboarding, model manager). ViewModels map domain → presentation models.
- **`:app` shell / `di/`** — Application class, navigation wiring, DI composition, app resources, platform entrypoints.

---

## 3. Presentation State Contract

### 3.1 UI State
The UI state rules (immutable `data class`, updates via `copy()`, no
mutable fields, no Android types, one `StateFlow<UiState>` per ViewModel)
live in the gospels (topic: Presentation).

### 3.2 One-Shot Events
The one-shot event rules (`Channel<Event>(Channel.BUFFERED)` exposed via
`receiveAsFlow()`, consumed in `LaunchedEffect(Unit)` at the screen level)
live in the gospels (topic: Presentation).

### 3.3 Model Mapping
The model mapping rules (domain models never passed directly to
composables; presentation models never embed domain types; no repository
calls inside composables) live in the gospels (topic: Presentation).

### 3.4 ViewModel Dependencies & Flow Composition
The ViewModel dependency and Flow composition rules (ViewModels depend on
use cases only; mappers take no use-case parameters; use cases own
multi-source `Flow` composition; only transient/presentation state lives
in the ViewModel; write paths go through use cases) live in the
gospels (topic: Presentation).

**Bloviate local enforcement note:**
- These rules are now **compiler-backed at the module boundary** (ENC-159): `:core:domain`/`:core:application` cannot import `:app` code, so a use case can never reach a `data/` class and domain can never reach application. Inside the single `:app` module, ViewModel → use-case-only remains agent-enforced (Enclave enforces the twin rule there with a custom Detekt rule set; if Bloviate grows one, this section is its spec). Do not add suppressions to hide layering debt — file a BLO sub-issue instead.

### 3.5 Linear Ticketing
All implementation work follows `AGENTS.md` §3.7 (Linear team `BLO`, project Bloviate, chunk-based trunk workflow, one PR per sub-issue, `Fixes BLO-xx` in the PR description). Architecture changes without a ticket are out of contract.

---

## 4. Navigation & Scaffold Architecture

The navigation and Scaffold pattern (each screen owns its own `Scaffold`,
`TopAppBar`, and `ViewModel`; no global/root `Scaffold`; no
`DynamicTopBar`; no `paddingValues` threading; route composables wire the
ViewModel to the screen) lives in the gospels
(topic: Presentation).

## 5. Platform Services Architecture (Bloviate-specific)

### 5.1 FieldWatcherService (AccessibilityService)

Android offers exactly one API that can tell whether an editable field in *another* app currently holds the caret: an AccessibilityService.

- Subscribes to view-focused, window-state, window-content, and text-changed events with `notificationTimeout ≈ 80 ms`.
- On each event: `findFocus(FOCUS_INPUT)`; treat the field as editable if `isEditable` **or** the class name contains `EditText` (WebView/legacy inputs lie about `isEditable`).
- Show the bubble when **(a)** a field is focused and it is not a password field, **or (b)** the keyboard is up and no field can be detected (BLO-237, superseding the ENC-125 keyboard-AND-focus gate; see the Contract Waiver below). Dismissing the keyboard hides the bubble even if the field keeps focus. A **detected** password/secure field is a hard veto: never show for it, never inspect its content. A field that cannot be detected cannot receive an insertion either: insertion locates its field by `findFocus` first and then by a traversal of the active window's tree for a node reporting itself focused and editable (BLO-239, §5.3); a field neither stage can detect returns `NO_EDITABLE_FIELD` and the transcript goes to the clipboard (§5.3). The traversal runs only inside the insertion path, at the user's send tap, under the same password gate — a traversal-found node flagged password is refused before any text is read — so the case-(b) show state itself still has no read path: visibility derivation remains `findFocus`-only, and nothing is read from a field the traversal has not located and the gate has not cleared.
- **Contract Waiver (BLO-237, granted by Sean, the user and contract owner, 2026-12-18):** Sean explicitly directed this amendment in his own words — "field is focused and not a password OR keyboard is up and field can't be detected" — and commissioned BLO-237 to implement it, superseding the ENC-125 AND gate above for this section. The two-case rule: show when (a) a field is focused and not a password field, **or** (b) the keyboard is up and no field can be detected. Host apps whose text input never surfaces as editable through accessibility `findFocus` (the Muse app is the known case) previously gated the keyboard signal out forever. A **detected** password field remains a hard veto, including the mid-recording cancel. Bloviate never reads field content, it only pastes, so keyboard-primary display is safe. The ENC-186 mirrored focus watchdog is deleted under this rule: its starved state (keyboard up, focus reads none) is now a show state, not a no-show to heal. An in-progress recording/processing bar is exempt from keyboard-driven hide — a keyboard dismissal while the bar is up defers and lands when the bar settles to Idle; a password-field hide is never deferred and cancels the recording immediately. Keyboard visibility is derived from the input-method window's presence in the same accessibility window stream (window type only — no content is ever read, and no new permissions are involved).
- **Contract Waiver (BLO-239, granted by Sean, the user and contract owner, 2026-12-18):** Sean commissioned BLO-239 to implement exactly this amendment, after reproducing the failure himself on v1.2.1 (Muse app: bubble shows under the BLO-237 rule, dictation streams cleanly, insertion returns `NO_EDITABLE_FIELD` and the transcript goes to the clipboard because `findFocus` never surfaces the focused field). This waiver supersedes the pre-BLO-239 rule in this section that a field `findFocus` cannot detect cannot receive an insertion. Insertion field location is now two-stage (§5.3): `findFocus` first — a hit, editable or password, is final — then a bounded traversal of the active window's tree for a node reporting itself focused and editable. The security properties the base rule protected are preserved, not loosened: the traversal runs only inside the insertion path at the user's send tap; it reads structural flags only; a node flagged password is refused before any text is read, on the traversal path exactly as on the `findFocus` path; a password focus claim anywhere in the tree wins over an editable claim elsewhere; and visibility derivation remains `findFocus`-only, so the case-(b) show state gains no read path. The same commission covers the §5.3 insertion telemetry event: outcomes leave the device (outcome, locating stage, host package, node census of class names and flags only — never field content or transcript text) because BLO-236's breadcrumb telemetry demonstrably left no record of this failure; a password refusal suppresses the host package, as password focus states already do.
- Recycle every `AccessibilityNodeInfo`. No node state survives an event.
- The service reports field focus through an application port; it contains no transcription or insertion logic of its own.

### 5.2 BubbleOverlayService (Foreground Service + WindowManager)

- `TYPE_APPLICATION_OVERLAY` window with `FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_NO_LIMITS`. **`FLAG_NOT_FOCUSABLE` is non-negotiable:** if the overlay takes focus, the text field loses its caret, `findFocus(FOCUS_INPUT)` returns null, and the bubble hides itself.
- Foreground service type `microphone` (Android 14+ requirement for mic capture from a service). Every start *begins* as `specialUse` (a start cannot know its origin, and `specialUse` is the only type legal from a boot receiver on Android 15); it then promotes per origin once `RECORD_AUDIO` is granted — user and restart starts promote to `microphone`, boot starts never promote at start time and promote at the first eligible moment instead. Android 14+ refuses a microphone-type start without the grant. Resident presence (ENC-129): a boot receiver starts the service when setup is complete, the auto-start setting is on, and the user has not stopped the bubble; the service runs `START_STICKY` while auto-start is on, and a user-pressed Stop is final until the next in-app start.
- Keeps the transcription engine loaded/warm while enabled (see `TRANSCRIPTION_RULES.md`).
- Bubble states: **Idle** (mic bubble), **Listening** (the recording bar: [X] [live waveform] [✓] + elapsed — no pulsing ring; the waveform is the amplitude affordance), **Transcribing** (shimmering status text in the waveform slot — "Transcribing" while ASR runs, "Polishing" while the AI style pass runs; local-only sends skip Polishing), **Done** (brief check), **Error** (red flash).
- Gestures (**tap-only — there is deliberately NO hold-to-talk / push-to-talk**): tap bubble = start recording and morph into the recording bar; ✓ on the bar = stop + transcribe + insert; X on the bar = cancel (discard, insert nothing); drag = reposition (position persisted); drag to bottom = dismiss for this field session (during recording: cancel + dismiss).
- Default anchor: just above the keyboard, screen-bottom offset; user-draggable (keyboard heights vary too much to compute reliably). Must survive rotation and fold/unfold without leaking windows or landing off-screen.

### 5.3 Text Insertion — Splice First, Clipboard Is the Lost-Focus Fallback (ENC-168)

Via the accessibility service on the focused node (`WatcherTextInsertion.insert()`; outcome → result mapping: completed splice → `Inserted SET_TEXT_SPLICE`, completed paste → `Inserted PASTE`, `WATCHER_UNAVAILABLE` refusal never touches the clipboard):

Field location (BLO-239) is two-stage: `findFocus(FOCUS_INPUT)` first — a hit, editable or password, is final and the second stage is never consulted — then a bounded traversal of the active window's node tree (`TraversalFieldLocator`) for a node reporting itself focused and editable, for hosts whose genuinely focused field `findFocus` never surfaces (the Muse app is the known case). `NO_EDITABLE_FIELD` is returned only when both stages miss. The password gate applies identically on both stages: a password-flagged node is refused before any text is read, and a password focus claim anywhere in the tree wins over an editable claim elsewhere. Every insertion attempt records one telemetry event (outcome, locating stage, host package, and — when no stage found a field — a census of the window's nodes: class names and structural flags only, never content), so a failed insertion leaves a diagnosable record off-device.
1. Splice first: `ACTION_SET_TEXT` splice at `textSelectionStart/End` via `TextSplicer`, **without touching the clipboard**. A completed splice is the delivery; the user's existing clipboard stays byte-identical. The splice constructs the full field text around the caret/selection, so existing text is preserved.
2. Paste fallback only when a focused editable field exists but the splice cannot deliver (`ACTION_UNSUPPORTED`, `FAILED`, or a throwing splice — some editors cannot `ACTION_SET_TEXT`): snapshot the user's clipboard, set the sensitive-flagged (`EXTRA_IS_SENSITIVE`) transcript clip, `performAction(ACTION_PASTE)`, then restore the previous clip after a short delay (the host reads the clipboard while handling the paste); restore to an empty clip when there was no snapshot.
3. Clipboard copy happens **only** when no editable field holds focus at completion (`NO_EDITABLE_FIELD`): the sensitive-flagged transcript clip is set and left in place as the deliverable, for retrieval via the clipboard overlay (ENC-165). The same leave-on-undeliverable applies when the paste fallback cannot deliver (`FAILED` / `ACTION_UNSUPPORTED` / focus lost mid-fallback).
4. Password fields: never insert, never leave the transcript on the clipboard, on any path.
- A failed transcription/insertion leaves the user's existing text untouched and keeps the audio buffer long enough for one retry tap.

### 5.4 Permissions

Onboarding gates, each with a deep link to the system setting: display over other apps (`SYSTEM_ALERT_WINDOW`), accessibility service enabled, microphone (`RECORD_AUDIO`), and battery-optimization exemption (the service must be allowed to stay running; a presence gate, not a dictation gate — dictation works without it, survival on aggressive OEMs does not). No account, no analytics.

---

## 6. IME / Keyboard Handling

Bloviate never replaces the keyboard and never hosts an IME. For its own screens (settings, onboarding test field):

```kotlin
@Composable
fun SettingsScreen(uiState: SettingsUiState, onBack: () -> Unit) {
    Scaffold(
        contentWindowInsets = WindowInsets(0) // prevent Scaffold from consuming IME
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
                .imePadding()
        ) {
            // screen content
        }
    }
}
```
- Manifest: `android:windowSoftInputMode="adjustResize"` on `MainActivity`.
- Setup: `enableEdgeToEdge()` must be called in `MainActivity.onCreate()`.

---

## 7. Accessibility

The accessibility rules (a `contentDescription` and semantic `role` for
every interactive element, `sp` text units with system font scaling
respected, TalkBack across all custom components) live in the gospels
(topics: Presentation + Compose). Bloviate adds one
local requirement: the non-bubble path must be usable through every
Bloviate screen (see also `UI_DESIGN_SPEC.md` §5).

## 8. Preview Requirements

The preview requirements live in the gospels (topic:
Presentation) — every composable file
includes previews for Light + Dark themes, empty state, populated/long
content, and loading state, and preview composables never reference Hilt
or real ViewModels (use fake presentation models).
`UI_DESIGN_SPEC.md` §4 narrows this for Bloviate's dark-only app.

## 9. Performance & Targets

- **Target:** Android 14+ (minSdk 34, targetSdk 36). Reference devices: Pixel 8 Pro, Motorola Razr Fold.
- **Stack:** Jetpack Compose (current stable per the version catalog), Material 3 only, Hilt for DI, Kotlin Coroutines + Flow for async.
- No blocking work in composables. No audio or transcription work on the main thread.
- The stop→insert path is the product's latency budget: nothing may be added to it without measuring on device (see `TRANSCRIPTION_RULES.md`).

## 10. Executable Validation (Agent MUST run before declaring a task complete)

1. **Check App Compilation:** Run `./gradlew :app:assembleDebug`.
2. **Verify Imports/Style:** Run `./gradlew ktlintCheck` and `./gradlew detekt` (required, `maxIssues: 0`).

## 11. Sequential Reasoning: Background-Work Audit
Before implementing any background or state-heavy task, the agent must perform the following internal audit:

1. **Quota Check:** Is this task likely to exceed the 6-hour `dataSync` limit? If yes, implement `Result.retry()` and byte-range resumption.
2. **Exemption Check:** Is the worker triggered by a user-initiated action to ensure foreground service eligibility?
3. **UI Bridge Check:** Am I using `WorkManager` state/progress to pipe progress? (Verify no custom callbacks are used.)
4. **API Style Check:** Does the notification utilize `ProgressStyle` for API 36+?

**Mandate:** If any of these checks fail, the agent must correct the plan before writing the first line of Kotlin code.
