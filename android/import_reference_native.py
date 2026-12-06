#!/usr/bin/env python3
"""Import the official FableDroid ARM64 runtime libraries into the Android app.

This is a packaging fallback for CI: the official release contains the already
built native runtime, while rebuilding it from source requires the game's XEX
and the full ReXGlue/codegen toolchain. No game data is extracted or packaged.
"""
from __future__ import annotations

import hashlib
import io
import shutil
import urllib.request
import zipfile
from pathlib import Path

RELEASE_APK = (
    "https://github.com/hardsilinder/FableDroid/releases/download/"
    "v0.9.0/FableDroid-0.9.0.apk"
)
EXPECTED_SHA256 = "fed486bae071f47457a5f9f6fb32fd6859d25cb2528bc3a69daa85e4a72770bd"
REQUIRED = {
    "libmain.so",
    "librexruntime.so",
    "librexgpu-xenos.so",
    "libSDL3.so",
    "libmain_hook.so",
    "libhook_impl.so",
    "libfile_redirect_hook.so",
    "libgsl_alloc_hook.so",
    "libc++_shared.so",
}
ROOT = Path(__file__).resolve().parents[1]
DEST = ROOT / "android/app/src/main/jniLibs/arm64-v8a"


def main() -> None:
    request = urllib.request.Request(
        RELEASE_APK, headers={"User-Agent": "FableDroid-Android-CI"}
    )
    with urllib.request.urlopen(request, timeout=180) as response:
        apk_bytes = response.read()

    digest = hashlib.sha256(apk_bytes).hexdigest()
    if digest != EXPECTED_SHA256:
        raise SystemExit(
            f"Official APK SHA-256 mismatch: expected {EXPECTED_SHA256}, got {digest}"
        )

    with zipfile.ZipFile(io.BytesIO(apk_bytes)) as apk:
        members = {
            Path(name).name: name
            for name in apk.namelist()
            if name.startswith("lib/arm64-v8a/") and name.endswith(".so")
        }
        missing = sorted(REQUIRED - members.keys())
        if missing:
            raise SystemExit("Official APK is missing required ARM64 libraries: " + ", ".join(missing))

        staged: list[Path] = []
        DEST.mkdir(parents=True, exist_ok=True)
        for name, member in members.items():
            data = apk.read(member)
            if len(data) < 20 or data[:4] != bytes((127, 69, 76, 70)):
                raise SystemExit(
                    f"Invalid ELF shared library in reference APK: {name}; "
                    f"size={len(data)}, header={data[:20].hex()}"
                )
            if data[4] != 2:
                raise SystemExit(
                    f"Non-ELF64 library in ARM64 directory: {name}; "
                    f"EI_CLASS={data[4]}, header={data[:20].hex()}"
                )
            machine = int.from_bytes(data[18:20], "little")
            if machine != 183:  # EM_AARCH64
                raise SystemExit(f"Non-ARM64 library in reference APK: {name} (e_machine={machine})")
            target = DEST / name
            target.write_bytes(data)
            staged.append(target)

    # Remove stale .so files so Gradle cannot accidentally package old binaries.
    for old in DEST.glob("*.so"):
        if old not in staged:
            old.unlink()

    total = sum(p.stat().st_size for p in staged)
    print(f"Imported {len(staged)} verified ARM64 native libraries ({total / 1048576:.1f} MiB).")
    for item in sorted(staged):
        print(f"  {item.name}: {item.stat().st_size / 1048576:.1f} MiB")


if __name__ == "__main__":
    main()
