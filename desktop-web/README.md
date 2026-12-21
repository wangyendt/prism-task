# Prism Task Desktop

Prism's three-engine creation studio, director/story workflows, local character library and task history, in a standalone native desktop window. The native app uses pywebview and PyInstaller; the existing loopback service and frontend are bundled with it. No browser tabs, terminal or manual server startup are needed.

## Build and launch the native app

Build on your target OS using Python **3.10+** with matching native wheels (Python 3.14 verified on Windows x64). From the repository root:

| Platform | Build | Double-click / launch |
| --- | --- | --- |
| Windows | `Build_Prism_Desktop.bat` | `outputs\windows-apps\PrismTask\PrismTask.exe` |
| macOS | `Build_Prism_Desktop.command` | `outputs/mac-apps/PrismTask.app` |
| Linux | `python3 desktop-web/build_desktop.py` | `outputs/linux-apps/PrismTask/PrismTask` |

Alternatively run `python desktop-web/build_desktop.py` (or `python3` on macOS/Linux). On macOS, if the launcher is not executable after copying from Windows, run `chmod +x Build_Prism_Desktop.command` once. The build creates the isolated `.venv-prism-desktop/`, installs minimal pinned desktop dependencies, runs the Python tests, generates icons, bundles the app and performs a headless smoke check. The build outputs are ignored by Git.

- Windows uses the Microsoft Edge WebView2 Runtime (normally preinstalled on Windows 11; install the Evergreen runtime if absent). Keep the **whole** PrismTask folder, including `_internal/`, together when moving or sharing it.
- macOS uses WKWebView and creates an ad-hoc signed Finder application. Build separately on each target architecture; Developer ID signing/notarization is needed for frictionless public distribution.
- Linux uses GTK/WebKitGTK. Use the distro Python with GTK 3, WebKitGTK introspection bindings and Python venv installed (for Debian/Ubuntu, e.g. `python3-gi`, `gir1.2-gtk-3.0`, `gir1.2-webkit2-4.1`, `python3-venv`). System GUI libraries are required on the destination machine.

The native app automatically starts its own loopback-only server on a free port and stops it on window close. Static FFmpeg and the sherpa-onnx CPU engine ship in the app bundle; no separate FFmpeg or Python installation is required. The larger language model is intentionally downloaded only on demand. Download a saved image, audio or video using the native Save dialog; **连接 → 作品保留策略 → 打开本机数据目录** opens its existing data directory. Do not run the browser version and native app at the same time against the same data directory.

## Optional browser development mode

For development only, the browser version still works with the standard-library server and requires no Python packages for cloud tasks. To use bundled FFmpeg and native ASR in this mode, install `desktop-web/requirements.txt` in your Python environment:

| Platform | Command (from repository root) |
| --- | --- |
| Windows | `desktop-web\start-desktop.bat` |
| macOS / Linux | `sh desktop-web/start-desktop.sh` |
| Any platform | `python desktop-web/server.py --port 8787` (use `python3` on macOS/Linux) |

The launcher opens **http://127.0.0.1:8787**. Keep the terminal running while using the app. Stop with Ctrl+C. Use `--no-open` to suppress browser launch, or `--port 8790` if the default port is busy. The listener is always restricted to 127.0.0.1.

The app shell has no remote scripts or fonts. Prefer the native build instead of installing the browser version as a PWA.

## Connect and create

1. Open **连接**. Enter your service URLs and keys for CodexTask and 媒体工坊. The advanced video studio uses its own key. 本地模型 can reuse the media connection or use a separate service.
2. Save to refresh the model/task catalogs. An existing key is preserved when the field is blank; explicitly check the clear option to remove it. When changing a service URL, provide the corresponding key.
3. Open **创作** or **工作流**, choose the model and options, then submit. **任务** shows progress and the saved results. Keep the app open for automatic polling and workflow continuations; pending jobs can be polled again after restarting.
4. Camera/microphone require permission from the system webview (or browser). In any prompt's **语音输入**, choose **离线极速识别（SenseVoice-Small）**, download the roughly 228 MiB model once, record, and stop to transcribe. The media ASR task also accepts WAV, MP3, FLAC, M4A, AAC, OGG, AMR and WebM up to 120 seconds. Recognition stays on the CPU and supports automatic language detection and ITN. Browser/system dictation and cloud Paraformer remain explicit alternatives. To download, cancel or remove the model, use **连接 → 离线语音识别**.
5. Video trimming and non-WAV audio conversion use the bundled static FFmpeg. A valid `FFMPEG_BIN` executable or system `ffmpeg` on PATH can override it; neither is required in native builds.

6. In **创作 → 媒体工坊 → 语音合成 (TTS)**, choose 默认音色 or 参考音色克隆. The latter uses the advanced studio key and requires explicit authorization. Import MP3, WAV, FLAC, M4A, AAC, OGG, AMR or WebM in batches (up to 48 MiB per audio), optionally with same-stem UTF-8 TXT transcripts, or record directly. The voice library stores reusable names, audio and optional transcripts, independent of history. Choose a saved voice or use a temporary reference.
7. 导演模式, 剧本生成 and 小朋友模式 support up to 10 minutes at 24 fps (120 shots, 14,400 frames total); script generation supports local model output lengths up to 16,384 tokens. Media downloads stream to disk, with an artifact limit of 512 MiB.

## Local data and privacy

Default home: `~/.prism-task-desktop/` (Windows: `%USERPROFILE%\.prism-task-desktop`). Override with the environment variable `PRISM_DESKTOP_HOME`.

- `config.json`: service URLs, credentials, preferences (mode 0600 on POSIX).
- `catalogs.json`: cached upstream directories.
- `jobs.json`, `artifacts/`, `references/`: history, downloaded media and original inputs.
- `characters.json`, `characters/`: IP groups and independent role images.
- `voices.json`, `voices/`: reusable reference audio and speaker metadata.
- `webview/`: native webview profile storage (separate from Chrome and Edge browser profiles).
- `asr/sensevoice-small-int8/`: downloaded model and vocabulary, with a verification marker. Downloads use the pinned Android ModelScope mirror, bounded HTTPS redirects, exact sizes and SHA-256 verification; no service credentials are sent. Weights are not included in the app or repository.

Credentials never enter browser storage or appear in state responses. The local server does HTTPS gateway requests without redirects; API requests are checked for local Host/Origin, and job links must stay within the configured service prefix. Media URLs accept byte ranges and are not cached. History retains 30 jobs by default; change the retention setting to keep all. Clearing task history does not remove the character or voice libraries.

Back up the data directory privately if needed; it contains credentials and creative materials. Do not run multiple server instances against the same data directory or expose the loopback port through a tunnel.

## Verify

```sh
python -m unittest discover -s desktop-web -p "test_*.py" -v
node --test desktop-web/test_frontend.js
python scripts/check-public-source.py
```

The tests use simulated gateways and temporary local homes, never real credentials or external requests.
To check the frozen app without opening a window (PowerShell on Windows):

```powershell
$p = Start-Process -FilePath ".\outputs\windows-apps\PrismTask\PrismTask.exe" -ArgumentList "--smoke-check" -Wait -PassThru
$p.ExitCode
```

On macOS run `outputs/mac-apps/PrismTask.app/Contents/MacOS/PrismTask --smoke-check`; on Linux run `outputs/linux-apps/PrismTask/PrismTask --smoke-check`. The check uses a temporary data directory, verifies static assets and JSON state over loopback, tests FFmpeg without PATH or executable overrides, requires both bundled FFmpeg and native ASR, and returns zero on success. It does not download model weights. Node.js is optional and not required to build or run the app.
