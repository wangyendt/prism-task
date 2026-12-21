#!/bin/sh
set -eu
cd "$(dirname "$0")"
python3 desktop-web/build_desktop.py
printf '\nLaunch: %s/outputs/mac-apps/PrismTask.app\n' "$PWD"
