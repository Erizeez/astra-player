#!/usr/bin/env python3
"""Build and install both :app (Spatial Hall) and :astv-xr-player (OpenXR Player) via adb install -r."""

import argparse
import pathlib
import subprocess
import sys


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default=None, help="ADB serial")
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()

    root = pathlib.Path(__file__).resolve().parent.parent
    if not args.skip_build:
        cmd = ["gradlew.bat" if sys.platform == "win32" else "./gradlew", ":astv-xr-player:assembleDebug", ":app:assembleDebug"]
        subprocess.run(cmd, cwd=root, check=True)

    apks = [
        root / "astv-xr-player" / "build" / "outputs" / "apk" / "debug" / "astv-xr-player-debug.apk",
        root / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk",
    ]
    for apk in apks:
        adb = ["adb"] + (["-s", args.serial] if args.serial else []) + ["install", "-r", str(apk)]
        print("Running:", " ".join(adb))
        subprocess.run(adb, check=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
