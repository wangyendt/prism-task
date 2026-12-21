# Phase 4 dedicated workflows

The Workflows tab contains three native Prism composers, independent of the
CodexTask, Media Studio and Local LLM creation-tab drafts.

- **Director**: up to eight reference characters, editable/reorderable shots,
  a live 500-frame budget, dimensions, optional seed and automatic enhancement.
  With no references the route is `director/h3md`; with references it is
  `director/h3md_ref`. The character array maps IDs to ordered `ref0..ref7`
  upload slots; each shot's `images` array contains character IDs. Imported
  reference images are prepared off the UI thread.
- **Kids IP Studio**: persistent IP groups and character images, CodexTask or
  local image generation, optional image enhancement, cross-IP cast selection,
  editable story expansion and automatic director-video chaining.
- **Script Writer**: both text engines, live model/effort or ready LLM selection,
  temporary or library characters, JSON parsing with fenced/plain-text fallback,
  and direct transfer to the other two composers.

## Core integration

`WorkflowProtocol` is JVM-testable. Frame counts are multiples of the H3
lattice (39–243 inclusive, step 17); the duration planner selects the nearest
valid total for the requested shot count, or the nearest valid total across
one to six shots in automatic mode. Generated scripts are capped to six shots
and shortened on the same lattice if they exceed 500 frames.

`WorkflowDrafts` is owned by `PrismApp` and intentionally in memory. Screen
switching and activity recreation preserve the drafts; process death does not.
The library's existing atomic `characters.json` schema is unchanged.

The four `submitWorkflow*` methods are main-thread entry points. They reuse
the same request/credential validation, polling and download paths as the
single-engine composers. Their completion callback runs on main after local
results are available; null indicates failure or cancellation. CodexTask image
enhancement explicitly chains the media `image_upscale/{mode}` route and
retains the original image if enhancement fails or cannot be submitted.

Workflow records persist `engine=workflow` and a user-facing `task` label,
while `kind` identifies the original transport (`codex`, `media`, or `llm`).
The original endpoint and credential slot are retained. Legacy jobs and
character entries remain readable. The workflow filter in History includes
these records; no existing creation-tab drafts are used as scratch state.

## Verification (Windows)

Both commands were executed with the local Android SDK and Android Studio JBR:

| Command | JVM tests | Lint | APK |
| --- | --- | --- | --- |
| `.\gradlew.bat --no-daemon testDebugUnitTest lintDebug assembleDebug` | 69 passed, 0 failures/errors/skipped | 0 errors, 12 warnings | Build successful |
| `.\gradlew.bat --no-daemon -PprismWithoutSherpa testDebugUnitTest lintDebug assembleDebug` | 69 passed, 0 failures/errors/skipped | 0 errors, 12 warnings | Build successful |

All 59 existing tests passed. Ten new tests cover frame planning and snapping,
prompt generation, structured/fenced/plain-text parsing, caps, director wire
validation, source-label checks, cast-reference remapping and job-history
transport round trips. Lint retains the Phase 3 warning count.

Local build copies (not committed):

- `build/phase4/prism-debug-sherpa.apk` (48,112,206 bytes; eight native
  libraries across ARM64 and ARMv7)
- `build/phase4/prism-debug-without-sherpa.apk` (5,774,394 bytes; no native
  libraries)
- `build/phase4/lint-sherpa.txt` and `build/phase4/lint-without-sherpa.txt`

Both APKs passed Android SDK 36.0.0 `apksigner verify` (v2 debug signing).

## Phase 5 device / deployment checklist

No Android device was attached during this build verification. Before release:

1. Smoke-test every workflow with actual credentials and live catalogs,
   including a zero-reference director job, an eight-character cross-IP job,
   individual shot reference mapping, local LLM expansion, and the CodexTask
   image-to-enhancement chain. Confirm the server's long-clip streaming
   behavior and resulting playable video/audio.
2. Exercise camera/document providers, fullscreen character viewing, sharing,
   ASR in both APK variants, switching pages while tasks run, and activity
   recreation during imports and dictation.
3. Verify automatic library save and regeneration, cancel/stop-tracking,
   download failure recovery, empty group deletion, history retention,
   and restored workflow records. In-flight callbacks and scratch drafts
   are not persisted across process death; completed results remain in History.
4. Capture final screenshots on narrow phones and tablets, prepare release
   signing/versioning and deployment instructions, and document the optional
   verified Sherpa AAR and on-demand model installation from Phase 2.
