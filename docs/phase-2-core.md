# Phase 2 core interfaces

Phase 2 does not add screens, change CodexTask request formats, or migrate existing
CodexTask history. `PrismApp` is still the main-thread state owner. Its existing
Codex methods are unchanged in purpose; the new methods are opt-in.

## Engine and credential setup

- `setEngine("codex" | "media" | "llm")` persists the selected engine.
- `configureMedia(base, normalToken, studioToken)` stores the two independent
  credentials. Default media base is `https://wangye.xin/services/media`.
  A null token preserves its existing value **only if the base is unchanged**;
  an empty token clears that slot. On a base change both values must be supplied
  (empty is permitted for an unused slot). Tokens are encrypted in the Keystore
  and bound to the configured endpoint, including across interrupted preference
  writes.
- `configureLlm(base, token, reuseMedia)`: true uses the current media base and
  media credential, otherwise a separate HTTPS base and LLM credential. A job
  remembers its engine, kind, endpoint and credential slot; changing the active
  engine does not change its credentials.
- `refreshMediaCatalog(force)` / `refreshLlmModels(force)` fetch the live catalog;
  cached copies are scoped to service endpoints. Listen for `mediaCatalog` /
  `llmCatalog` events and use `refreshingMedia` / `refreshingLlm`.
- Catalog task members are retained as JSON (including backend-only metadata).
  Use capability/profile to select routes; present localized labels rather than
  raw task catalog strings. `MediaProtocol.stageLabel` and
  `MediaProtocol.describeError` are safe display helpers.

## Submission and history

Construct the task-specific `JSONObject` using the live contract and validate
dimensions/frames with `MediaProtocol`. For example:

```java
JSONObject job = new JSONObject()
    .put("capability", "reference_video").put("profile", "h3")
    .put("prompt", "A quiet scene").put("width", 512).put("height", 320)
    .put("frames", 39);
Map<String, MediaPayload.Slot> slots = Map.of(
    "ref0", new MediaPayload.Slot(preparedJpeg, "image/jpeg"));
app.submitMediaJob(job, slots, false, null);
```

Director uses `director/h3md_ref`, ordered `ref0..ref7` and explicit
`characters`/ `shots` arrays. Studio uses `task=video.studio`,
`consent=true`, and its mode-specific files; for swap/refine use up to five
references, while `wan_refine` also requires `actor` and its frame/prompt
parameters. The upscale-only mode requires `upscale=true`.

`submitStudioJob(job, slots)`, `submitLlmJob(profile, prompt, maxTokens,
systemPrompt, thinking)`, and `extractDouyinVideo(shareText, callback)` all use
the same asynchronous job lifecycle as existing CodexTask (one active tracked
job at a time). Extraction callback fires on the main thread after artifact
download or failure/cancellation; the job remains in history. `resume`,
`stopTracking`, `cancel`, `download`, and `deleteJob` work on the selected
job, not the current UI engine. An unknown submission outcome is never retried
automatically. The `job` event is emitted for changes.

`Job.result.artifacts` for a gateway job contains the backend `index`, `mime`,
`size`, `url` and normalized `kind` / `mimeType`. Use
`Job.artifactMime(file)` and `Job.artifactKind(file)` to choose image, audio,
or video UI. `mediaMeta` preserves structured result metadata, including
multi-model upscale information; don't expose raw internal errors. Artifacts
are saved atomically in `artifactDir()`. `setKeepAllJobs(true)` disables the
default 30-record retention policy. `storageUsedBytes()` counts persisted
private files (artifacts, model, characters, history), not transient cache.

Gateway requests never follow redirects and never include raw HTTP error
bodies in user notices. The service limits the **encoded JSON** request to
64 MiB: Base64 leaves less than 48 MiB for all binary inputs combined, even
if a video import itself can be larger. Use a conservative total video budget
(e.g. 32–44 MiB, accounting for references) and prepare files before submission;
the payload writer enforces the actual encoded limit. LLM envelopes omit files
entirely. Each artifact download is capped at 64 MiB.

## Media and sharing

- Request runtime microphone permission before calling
  `AudioRecorder.start(listener)`. It writes mono PCM16/16 kHz WAV to cache,
  with a 120-second cap. `stop()` / `cancel()` are nonblocking; the worker
  callback is the finalized file signal. Marshal callbacks to the UI thread.
- `MediaProcessor` is a blocking worker-thread utility. Prepare JPEG/PNG
  (destination extension selects encoding), normally with 3,000,000 pixels and
  3072 max edge; Studio can use 8,000,000 pixels. EXIF orientation is applied.
  JPEG/PNG output is capped at 20 MiB. Normalize the MIME based on the prepared
  file, not the original provider MIME. WebM is ambiguous: retain the provider's
  audio/video MIME if known.
- `prepareVideo` accepts a file or content URI; start/end are milliseconds,
  nonpositive end means full tail. It first tries a sync-aligned H.264/HEVC +
  AAC MP4 remux via MediaExtractor/MediaMuxer. Non-sync cuts, other codecs or
  oversized clips go through [Jetpack Media3 Transformer](https://developer.android.com/media/media3/transformer)
  (platform MediaCodec, GL scaling/frame dropping, H.264/AAC).
  Output dimensions, actual video sample count and byte length are checked;
  bitrate/size/frame rate are reduced on over-budget exports. Codec support
  is device-dependent. A failing export is not published. URI staging is
  limited to 1 GiB. Run off the main thread and offer a shorter trim on failure.
- MainActivity is singleTop with SEND/SEND_MULTIPLE filters. On initial launch
  read `getIntent()`; the existing `onNewIntent` updates it without changing
  the Codex draft. Phase 3 should consume and clear incoming share extras once,
  copy content URIs to private cache while temporary URI access is valid, and
  handle unsupported types. Camera output can use FileProvider under
  `cache/camera/`; `shared/` and `artifacts/` remain available.

## On-device SenseVoice and reproducible AAR installation

The Maven Central/Google Maven coordinate
`com.k2fsa.sherpa.onnx:sherpa-onnx:1.12.20@aar` and JitPack coordinate
`com.github.k2-fsa:sherpa-onnx:v1.12.20@aar` did not resolve in Gradle.
The upstream [v1.12.20 release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.12.20)
does publish a standalone CPU AAR. It was downloaded, its published SHA-256
verified, its Kotlin/JNI interface inspected, and both ARM ABIs built
successfully. No large binary is committed to source control and no model
weights are in the APK.

Place exactly the verified AAR at
`app/libs/sherpa-onnx-1.12.20.aar`:

```powershell
New-Item -ItemType Directory -Force app/libs | Out-Null
curl.exe -fL https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.20/sherpa-onnx-1.12.20.aar -o app/libs/sherpa-onnx-1.12.20.aar
Get-FileHash app/libs/sherpa-onnx-1.12.20.aar -Algorithm SHA256
```

Expected SHA-256:
`e3905b1258b577d8d374db798618602ceaaff5805cbf9b356ab25267cd98144d`.
Gradle also verifies it and applies `arm64-v8a`, `armeabi-v7a` ABI filters
only when the AAR is present. Absent the AAR (or with
`-PprismWithoutSherpa`), source-only CI builds normally using fallback.

`LocalAsrEngine.nativeAvailable()` checks for the JNI recognizer. A native
build uses the verified Kotlin OfflineRecognizer interface via reflection,
SenseVoice CPU INT8, language auto-detection and inverse text normalization.
Call `downloadModel(progress)` on a worker; `cancelDownload()` can be invoked
from the UI; `deleteModel()` and `transcribeWav()` also belong on a worker.
`isModelDownloaded()` is a quick size/verification-marker check; both hashes
are checked again before native inference.

Files are stored under `filesDir/asr/sensevoice-small-int8/`. The
[ModelScope mirror](https://modelscope.cn/models/WEAAEW/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17)
publishes the matching official sherpa export. The client pins sizes and hashes:

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| model.int8.onnx | 239233841 | c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51 |
| tokens.txt | 315894 | f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc |

These unauthenticated model downloads permit only bounded HTTPS CDN redirects
and publish only after verification. They never use a service bearer token.
The files are not downloaded until requested.

System ASR is live microphone recognition, not an arbitrary WAV decoder:
on Android 12+ use `startSystemRecognition(language, listener)` on the
main thread if on-device recognition is available. The UI owns the returned
SpeechRecognizer and must stop/cancel/destroy it. Older devices or devices
without an offline provider can use an explicitly approved gateway ASR fallback:
call `setRemoteAllowed(true)` before `transcribeWav(file)` to enable
Paraformer via the normal media credential. No audio is silently sent remotely.
Native WAV input supports PCM16 mono 16 kHz, at most 120 seconds (the recorder's
format). For other shared audio formats, Phase 3 may offer remote ASR directly
via `submitMediaJob` with the `asr/paraformer` capability/profile and
`audio` slot, or convert it to WAV before using the local recognizer.

## Character library

Use `app.characterLibrary` on a worker (or instantiate
`new CharacterLibrary(baseDirectory)` in JVM tests). An empty named group is
persisted; add/edit/rename/replaceImage/delete and group operations write a
new atomic JSON index. Image files are copied into the private character
directory and old images are deleted after commit. Deleting a nonempty group
is rejected; move/delete its entries first. Use `image(character)` to
retrieve a file. If loading the library failed, the app leaves the existing
data untouched; show an error rather than replacing the index.

## Verification

Run `./gradlew testDebugUnitTest lintDebug assembleDebug` (Windows:
`.\gradlew.bat testDebugUnitTest lintDebug assembleDebug`). The local optional
native AAR and the fallback-only variant can be checked independently.
Actual microphone, device codec/rotation/trim behavior, offline JNI inference
and the live authenticated service still require a physical-device smoke test.
