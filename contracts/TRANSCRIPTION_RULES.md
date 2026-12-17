# TRANSCRIPTION_RULES.md
**Bloviate – Transcription Layer Contract v1.0**
(Adapted from the transferable core of Enclave `INFERENCE_RULES.md` v2.6 — lifecycle, integrity, thermal/memory discipline — plus Bloviate's plan decisions. Enclave's LLM-specific rules do not apply here: Bloviate runs no LLM on device.)

Non-negotiable rules for everything that turns audio into inserted text: the whisper engine, audio capture, the cleanup pipeline, and any future transcription engine. Always enforce together with `ARCHITECTURE_RULES.md`.

> **BLO-234 amendment (2026-12-17, under the user's explicit direction — his Contract Waiver for these edits):** §1, §2 and §6 are amended to bring opt-in cloud transcription inside the rules. The user approved the ticket (BLO-234) whose scope names this amendment, and commissioned the build with it; the broker key-distribution design in §6 (provider key in the broker Function's secret config, never in the APK) is the design that approval covers. Phase 1's on-device-only wording is superseded by §6 as amended: on-device stays the default and the fallback, cloud is opt-in only.

---

## Strict Boundaries

| Always | Never |
| :--- | :--- |
| Transcribe **on-device** by default; cloud only on the user's explicit opt-in (§6). | Send audio or transcripts off-device without the user's explicit opt-in to cloud mode. |
| Access transcription through the domain seams (`TranscriptionEngine`, `TextPostProcessor`). | Call `WhisperEngine`, JNI, or any engine implementation directly from `presentation/` or `service/`. |
| Keep the engine context **warm** in `BubbleOverlayService` while dictation is enabled. | Init/close the whisper context per utterance (Enclave's chat pattern — wrong for a 30×/day bubble). |
| Serialize engine calls behind a `Mutex`. | Call the native engine concurrently. |
| Verify the model file's SHA-256 after download and before first load. | Load an unverified or partially-downloaded model file. |
| Watch thermal state via `PowerManager` and memory via `onTrimMemory`. | Rely on `BatteryManager` or JVM heap metrics for pressure decisions. |
| Degrade visibly but safely: any pipeline failure leaves the user's existing text untouched. | Fail silently in a way that loses the user's audio without a retry path. |

## 1. Core Constraints

- **On-device priority:** default operations proceed entirely on-device. No network use except (a) model downloads and (b) opt-in cloud mode (§6).
- **Runtime:** whisper.cpp via the shared `whisper-android` library (`WhisperEngine` API). The library is a separate repo — changes to it get their own tickets there, never drive-by edits through the submodule.
- **No on-device LLM cleanup — ever** (user decision, 2026-10-17). Cleanup is deterministic (§5). Do not propose llama.cpp/LLM post-processing on the phone.
- **Target:** Android 14+ (minSdk 34), arm64-v8a.

## 2. Pipeline (Phase 1)

1. Press → audio capture starts immediately: 16 kHz mono PCM16 normalized to `FloatArray` (the library's `AudioRecorder`, same lineage as Enclave's capture).
2. **No auto-stop on pauses.** Stop is user-driven (tap / hold-release). Thinking pauses never cut a dictation: short silences are speech cadence, and the session rides through them. (Do **not** port Enclave's 10-second silence finalization — it is right for chat, wrong for dictation.)
3. **Inactivity auto-finish (ENC-160).** Thirty seconds of consecutive dead air — every 10 ms frame below `SilenceTrimmer.SILENCE_RMS_THRESHOLD`, the same definition of "speech" the trim uses — finishes the recording exactly like a stop. Thirty seconds is an order of magnitude beyond any thinking pause: it means the mic was left on or the thought is finished. The finish reason rides the stop result so Done can name it.
4. **Absolute safety backstop (10 minutes).** A recording still going after ten minutes of continuous speech finishes exactly like a stop. Almost unreachable (dead air fires first); it bounds only a truly runaway buffer (~38 MB worst case) and a pathological one-pass decode.
5. Stop → trim leading/trailing silence (energy threshold; Enclave's 0.015 amplitude / 0.02 RMS values are the starting point) → transcribe the whole buffered utterance in **one pass**. (Chunked/streaming transcription into the final text is forbidden: Whisper's 30-second-window architecture makes chunked output markedly worse. Provisional re-transcription for *display only* is a future option, never the inserted text.) In cloud mode the same whole utterance goes to the cloud engine in one request (§6): the one-pass rule binds there too — a cloud transcript is the provider's single-pass result for the full audio, never stitched partials.
6. Transcript → `TextPostProcessor` (§5) → insertion (splice-first, `ARCHITECTURE_RULES.md` §5.3).
7. Failure at any step leaves existing text untouched and keeps the audio buffer long enough for one retry tap.

## 3. Engine Lifecycle

- **Warm context:** load once when dictation is enabled; reload only on model change or memory pressure. Cold-load latency of the default model is a measured Phase metric, not a per-utterance cost.
- **Lazy, guarded load:** first load is lazy and guarded by a `Mutex` + `@Volatile` (pattern carried from Enclave's auxiliary-model lane).
- **Threads:** engine thread count follows the library default (processors/2, capped at 4) unless on-device measurement justifies a change.
- **Language/params:** pass language and translate flags through the library's `WhisperParams`; never fork the JNI layer to hardcode them.

## 4. System Watchdog (Android 14+)

### Thermal Management
- **Source:** `PowerManager.getCurrentThermalStatus()` and `PowerManager.getThermalHeadroom(30)`.
- **Behavior:** sustained `THERMAL_STATUS_SEVERE` or worse → surface a brief "device warm" state on the bubble and let the current dictation finish; never start a model reload while thermal status is severe.

### Memory Management
- **Native Monitoring:** `BubbleOverlayService` (and the Application) implement `ComponentCallbacks2.onTrimMemory()`.
- **Trimming Logic:**
  - **`TRIM_MEMORY_RUNNING_LOW`:** release cached non-essential buffers (waveform history).
  - **`TRIM_MEMORY_RUNNING_CRITICAL`:** `close()` the engine context to avoid LMK termination; reload lazily on next dictation.

## 5. Text Cleanup (Deterministic, Zero-Model)

The Phase 1 `TextPostProcessor` is pure, deterministic, and unit-tested. It may only:
- Keep Whisper's own punctuation/capitalization.
- Strip standalone filler tokens (`um`, `uh`, `er`) — only when non-grammatical.
- Resolve spoken punctuation commands: "period", "comma", "question mark", "exclamation point", "new line", "new paragraph".
- Repair sentence case, collapse whitespace, complete a trailing period.
- Apply the personal dictionary as post-replacement (e.g. "stratham" → "Stratum").

Accepted Phase 1 limits (do not "fix" them with heuristics that guess): no self-correction resolution ("Tuesday — no, Wednesday" stays literal), no context-aware reformatting.

Whisper `initial_prompt` biasing for dictionary terms is a Phase 2 candidate **only if** the library API grows support for it — it is not a reason to fork the library.

## 6. Processing Modes & Future Engines

- Settings exposes the `ProcessingMode` choice: `ON_DEVICE` (the default) or `CLOUD` (opt-in, BLO-234). The choice is a persisted preference the selecting engine resolves at call time — a model-manager decision, never a call-site branch.
- **Parakeet (ENC-54):** NVIDIA Parakeet TDT 0.6B v3 via sherpa-onnx is the planned second on-device engine behind the same `TranscriptionEngine` seam — recommended default download when it lands; whisper remains the engine for languages outside Parakeet's set. Engine choice is a model-manager decision, never a call-site branch.
- **Cloud mode (BLO-234, opt-in, off by default):** API-based, no self-hosted GPU. Provider: Meta Muse Voice Transcribe. **Never ship a provider API key in the APK** (rule carried from Stratum `AGENTS.md` §4.6): the key lives in the broker Cloud Function's secret config (`META_MODEL_API_KEY`), and the client talks only to the broker — the `transcribeAudio` and `cloudTranscriptionStatus` callables, App Check enforced, sign-in required. The broker calls Meta's one-shot endpoint in PUSH_TO_TALK mode: the client delimits the turn, the whole trimmed utterance goes in one request, and the returned transcript is the only text that enters the §5 pipeline. Capture stays on-device, and on any cloud failure — offline, broker down, key not yet configured, or an utterance over the callable payload cap (about three and a half minutes of audio) — the buffered audio transcribes with the local engine instead, while a local model is downloaded. With no local model downloaded there is nothing to fall back to: the cloud failure surfaces as the transcription failure, the audio is kept for the standard one retry (§2 point 7), and a retry once the cloud answers transcribes it. The UI states plainly that enabling cloud mode sends audio off-device, and shows an honest state while the service is not set up. Personal-dictionary terms ride along as recognition-biasing keywords; dictionary post-replacement and styles stay downstream, unchanged. **Styling input rule:** when a style is selected, the style step receives the FULL completed transcript — the same single string the local engines hand the pipeline today — and runs once on it through the existing style path. No partial, provisional, or streamed text ever reaches the style step; any future live-partial display is a display surface only and never feeds post-processing. A realtime streaming transport with live partial display remains a future option behind the same seam (partials display-only, per §2 point 5); it needs a relay host, which the Functions-only backend does not provide.

## 7. Executable Validation
1. **Compile:** Run `./gradlew :app:assembleDebug`. Must pass.
2. **Tests:** Cleanup and pipeline logic is pure/deterministic — every rule in §5 ships with unit tests (`./gradlew :app:testDebugUnitTest`).
3. **On-device check:** any change to capture, engine lifecycle, or insertion must be verified by dictating on a real device (Pixel + Razr Fold) before the ticket is called done; stop→insert latency is measured, not assumed.
