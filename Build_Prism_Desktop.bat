@echo off
cd /d "%~dp0"
python desktop-web\build_desktop.py
if errorlevel 1 (
    echo Build failed. See the messages above.
    pause
    exit /b 1
)
echo Launch: "%~dp0outputs\windows-apps\PrismTask\PrismTask.exe"
pause
