"""Build a lightweight, host-native Prism Task distribution."""
import os
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import urllib.request
import venv
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LLAMA_RELEASE = "b13578"
LLAMA_ZIP_BYTES = 27746143
LLAMA_ZIP_SHA256 = "cb3f0d08267719b49f8f66b7eb79c85886638e7ab6e3e906e62375af426974ba"


def ensure_llama_runtime():
    """A fresh Windows checkout can recreate the ignored, pinned CPU runtime."""
    destination = HERE / "runtime" / "llama"
    if (destination / "llama-server.exe").is_file():
        return destination
    archive = f"llama-{LLAMA_RELEASE}-bin-win-cpu-x64.zip"
    url = f"https://github.com/ggml-org/llama.cpp/releases/download/{LLAMA_RELEASE}/{archive}"
    with tempfile.TemporaryDirectory(prefix="prism-llama-") as temporary:
        path = Path(temporary) / archive
        urllib.request.urlretrieve(url, path)
        if path.stat().st_size != LLAMA_ZIP_BYTES or hashlib.sha256(path.read_bytes()).hexdigest() != LLAMA_ZIP_SHA256:
            raise RuntimeError("CPU runtime archive integrity check failed")
        destination.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path) as bundle:
            for item in bundle.infolist():
                name = Path(item.filename).name
                if name == "llama-server.exe" or (name.endswith(".dll") and
                        (not name.endswith("-impl.dll") or name == "llama-server-impl.dll")):
                    (destination / name).write_bytes(bundle.read(item))
    return destination


def run(args, **kwargs):
    print(">", subprocess.list2cmdline([str(a) for a in args]), flush=True)
    env = dict(kwargs.pop("env", os.environ), PYTHONUTF8="1")
    subprocess.run([str(a) for a in args], check=True, cwd=ROOT, env=env, **kwargs)


def apply_windows_proxy(env, server):
    # WinINET's "https=host:port" denotes an HTTP CONNECT proxy.
    proxies = ({"http": server, "https": server} if "=" not in server else
               dict(entry.split("=", 1) for entry in server.split(";") if "=" in entry))
    for protocol, address in proxies.items():
        protocol, address = protocol.strip().lower(), address.strip()
        if protocol in ("http", "https") and address:
            env[protocol.upper()+"_PROXY"] = address if "://" in address else "http://"+address
    return env


def pip_environment():
    env = dict(os.environ)
    if sys.platform != "win32" or any(k.upper() in
            ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "PIP_PROXY") for k in env):
        return env
    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r"Software\Microsoft\Windows\CurrentVersion\Internet Settings") as key:
            enabled = winreg.QueryValueEx(key, "ProxyEnable")[0]
            server = winreg.QueryValueEx(key, "ProxyServer")[0] if enabled else ""
    except OSError:
        return env
    return apply_windows_proxy(env, server) if server else env


def main():
    if sys.version_info < (3, 10):
        raise RuntimeError("Python 3.10 or newer is required.")
    windows = sys.platform == "win32"
    mac = sys.platform == "darwin"
    linux = sys.platform.startswith("linux")
    if not (windows or mac or linux):
        raise RuntimeError("Build on Windows, macOS or Linux; cross-compiling is not supported.")
    environment = ROOT / ".venv-prism-desktop"
    python = environment / ("Scripts/python.exe" if windows else "bin/python")
    if not python.exists():
        # On Linux use the distro Python and its system GTK/WebKit introspection
        # bindings, rather than downloading a large Qt runtime.
        venv.create(environment, with_pip=True, system_site_packages=linux)
    run([python, "-m", "pip", "install", "--disable-pip-version-check",
         "-r", HERE/"requirements.txt"], env=pip_environment())
    run([python, "-m", "unittest", "discover", "-s", HERE, "-p", "test_*.py", "-v"])
    run([python, HERE/"generate_icons.py"])
    if linux:
        run([python, "-c", "import gi; gi.require_version('Gtk','3.0'); "
             "from gi.repository import Gtk; import webview.platforms.gtk"])
    # An alternate output directory allows rebuilding while the installed
    # Windows application's files are in use, without killing the process
    # or letting PyInstaller partially remove its existing distribution.
    default_output = ROOT/"outputs"/("windows-apps" if windows else "mac-apps" if mac else "linux-apps")
    output = ROOT / os.environ["PRISM_DESKTOP_OUTPUT"] if os.environ.get("PRISM_DESKTOP_OUTPUT") else default_output
    if not output.resolve().is_relative_to((ROOT/"outputs").resolve()) or output.resolve() == (ROOT/"outputs").resolve():
        raise RuntimeError("Build output must be a subdirectory of outputs")
    product = output/("PrismTask.app" if mac else "PrismTask")
    for path in (ROOT/"outputs", output, output/"PrismTask", product):
        if path.is_symlink() or not path.resolve().is_relative_to(ROOT.resolve()):
            raise RuntimeError("Unsafe build output path")
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="prism-desktop-build-") as temporary:
        work = Path(temporary)
        options = ["--onedir", "--windowed", "--name", "PrismTask",
                   "--specpath", work, "--python-option", "X utf8",
                   "--add-data", str(HERE/"static")+os.pathsep+"static",
                   # Keep the exact backend source alongside the compiled module
                   # so a distribution can be verified against its checkout.
                   "--add-data", str(HERE/"server.py")+os.pathsep+"desktop-web",
                   "--collect-all", "webview",
                   "--collect-all", "imageio_ffmpeg",
                   "--collect-all", "sherpa_onnx"]
        llama = ensure_llama_runtime() if windows else HERE / "runtime" / "llama"
        if (llama / ("llama-server.exe" if windows else "llama-server")).is_file():
            options += ["--add-data", str(llama)+os.pathsep+"llama"]
        elif windows:
            raise RuntimeError("Missing bundled CPU llama-server in desktop-web/runtime/llama")
        if windows or mac:
            options += ["--icon", HERE/"assets"/("prism-task.ico" if windows else "prism-task.icns")]
        if mac:
            options += ["--osx-bundle-identifier", "com.prismtask.desktop"]
        for module in ("scipy", "onnxruntime", "torch", "PIL", "tkinter",
                       "PyQt5", "PyQt6", "PySide2", "PySide6", "cefpython3"):
            options += ["--exclude-module", module]
        options.append(HERE/"desktop_app.py")
        common = ["--noconfirm", "--clean", "--distpath", output, "--workpath", work/"build"]
        if mac:
            run([python, "-m", "PyInstaller.utils.cliutils.makespec", *options])
            spec = work/"PrismTask.spec"
            info = dict(CFBundleName="Prism Task", CFBundleDisplayName="Prism Task",
                        CFBundleVersion="1", NSHighResolutionCapable=True,
                        NSCameraUsageDescription="Capture images or video when requested.",
                        NSMicrophoneUsageDescription="Record audio when requested.")
            source = spec.read_text(encoding="utf-8")
            start = source.index("app = BUNDLE(")
            spec.write_text(source[:start] + "app = BUNDLE(coll, name='PrismTask.app', "
                            "bundle_identifier='com.prismtask.desktop', "
                            f"icon={str(HERE/'assets/prism-task.icns')!r}, info_plist={info!r})\n",
                            encoding="utf-8")
            run([python, "-m", "PyInstaller", *common, spec])
            run(["/usr/bin/codesign", "--verify", "--deep", "--strict", product])
            executable = product/"Contents/MacOS/PrismTask"
        else:
            run([python, "-m", "PyInstaller", *common, *options])
            executable = product/("PrismTask.exe" if windows else "PrismTask")
        if not executable.is_file():
            raise RuntimeError("Build executable missing.")
        run([executable, "--smoke-check"])
        print("Frozen smoke check passed: ffmpegAvailable=true, ffmpegSource=bundled, asr.nativeAvailable=true, asr.streamingNativeAvailable=true"
              + (", polish.nativeAvailable=true" if windows else ""), flush=True)
    print(f"\nBuild succeeded: {executable if not mac else product}", flush=True)
    print("Keep the entire application folder when sharing. No Python installation is needed to run it.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
