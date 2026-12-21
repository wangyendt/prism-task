# Phase 3 native UI

Phase 3 preserves the CodexTask request, model-selection, preview, and image-viewer
paths. The other engines use the Phase 2 gateway methods and have independent
in-memory drafts. The creation tab has a three-engine selector; the workflows tab
is an overview for Phase 4, not a simulation of those workflows.

## Components

- `UiKit` and `UiRules`: Prism controls, localized display labels, share URL
  recognition and trim bounds.
- `MediaStudioSection`: category and route selectors, task-aware inputs and
  parameter validation, optional generation upscale, and explicit authorization
  for advanced video operations. Registered fallback profiles follow the media
  gateway route table; a capability with only one registered profile does not
  invent unsupported models.
- `LocalLlmSection`: ready-model selection, language-model generation settings
  and prompt draft.
- `InputController`: activity results, camera, bounded private-cache imports,
  share dispatch, microphone recording, extraction, artifact relay and export.
- `VoiceInputDialog`: on-device SenseVoice, system live recognition, and
  explicitly requested cloud transcription.
- `VideoTrimDialog`: preview and bounded background MP4 preparation.
- `MediaPlayerViews`: opt-in native audio/video playback and lifecycle cleanup.
- `EngineSettingsSection`: separate media and language-model connection forms,
  offline model management, and retention settings.

Job records now retain the submitted capability in a backward-compatible
`task` field. Existing records without that field are still accepted.
Prepared upload files are removed when submission finishes. Original draft
material remains in private cache; only persisted artifacts/models/history count
towards the displayed storage total.

## Verification (Windows)

Both verified builds use the existing Gradle wrapper with `--no-daemon`:

| Command | JVM tests | Lint | APK |
| --- | --- | --- | --- |
| `.\gradlew.bat --no-daemon testDebugUnitTest lintDebug assembleDebug` | 59 passed, 0 failures/errors | 0 errors, 12 warnings | Build successful |
| `.\gradlew.bat --no-daemon -PprismWithoutSherpa testDebugUnitTest lintDebug assembleDebug` | 59 passed, 0 failures/errors | 0 errors, 12 warnings | Build successful |

All 54 Phase 2 tests remain passing. The five additional tests cover share
links, trim bounds, input slots, fallback profiles, and prohibited user-facing
backend-name leaks.

Local build copies (not committed):
- `build/phase3/prism-debug-sherpa.apk` (verified ARM native libraries)
- `build/phase3/prism-debug-without-sherpa.apk` (no Sherpa native libraries)

No Android device was connected during verification. Device-dependent checks
remain: camera and share providers, microphone permission/recording, offline JNI
recognition, system ASR provider, Media3 codec compatibility and audio retention,
native playback, and authenticated gateway submissions.
