#!/usr/bin/env python3
"""Prove the Gradle voice boundary rejects pure Android imports and permits platform adapters."""
from pathlib import Path
import subprocess
import tempfile

repo = Path(__file__).resolve().parents[2]
android = repo / "Android"
command = [str(android / "gradlew"), ":voice:checkNoAndroidImports", "--console=plain"]

def run():
    return subprocess.run(command, cwd=android, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)

baseline = run()
if baseline.returncode:
    raise SystemExit(baseline.stdout)
pure = android / "voice/src/main/java/com/beprajwal/entercom/voice"
with tempfile.NamedTemporaryFile(mode="w", prefix="ImportGuardProbe", suffix=".kt", dir=pure, delete=False) as probe:
    probe.write("package com.beprajwal.entercom.voice\nimport android.media.MediaCodec\n")
    path = Path(probe.name)
try:
    rejected = run()
    if rejected.returncode == 0 or path.name not in rejected.stdout or "outside an android/ package" not in rejected.stdout:
        raise SystemExit("Pure Android import was not rejected as expected:\n" + rejected.stdout)
finally:
    path.unlink()
clean = run()
if clean.returncode:
    raise SystemExit(clean.stdout)
print("Voice import boundary passed: platform allowed; pure import rejected; probe removed.")
