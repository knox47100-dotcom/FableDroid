# POCO C71 optimization investigation

This branch investigates whether FableDroid can be made more compatible with
low-memory Android devices using the Unisoc T615 class of hardware.

## Known target data

The earlier POCO C71 diagnostics recorded an ARM Mali-G57, Vulkan 1.3.278,
OpenGL ES 3.2, Android 15 / API 35, arm64-v8a and 2788 MiB reported physical
RAM. See [POCO_C71_PROFILE.md](POCO_C71_PROFILE.md) for the complete recorded
profile and limitations. These are prior measurements, not a fresh benchmark
of the current branch.

## Hardware constraints to verify

Do not assume the exact GPU model or Vulkan feature set from the SoC name alone.
Before selecting a rendering path, collect from the target device:

- Android version and ABI (must be arm64-v8a for the current app).
- Vulkan physical-device name, driver name/version, API version and extensions.
- Device-local and shared memory budget reported by Vulkan.
- Available physical RAM and Android memory class.
- Baseline frame time, GPU time (if available), peak RSS/PSS and load-time memory.

## Compatibility gates

The upstream README currently lists Android 12+, Vulkan 1.1+, 8 GB RAM minimum,
and strongly recommends Adreno 7xx. It says non-Adreno GPUs should use the
Android system driver; Mesa Turnip is Adreno-specific. These are hard constraints
to investigate, not requirements this branch can simply bypass.

## Investigation phases

1. **Build and launch audit**
   - Confirm the Android arm64 build works without changing upstream behavior.
   - Record all required SDK/NDK, submodule and game-data inputs.
   - Keep game data out of source control and distribute no copyrighted game data.

2. **GPU capability audit**
   - Trace physical-device selection and driver selection.
   - Identify Adreno-only assumptions in extensions, formats, synchronization,
     shader compilation and memory allocation.
   - Prefer Vulkan core features or tested fallbacks where correctness permits.

3. **Memory audit**
   - Measure renderer allocations, staging buffers, render targets, texture
     residency, pipeline cache and game-side allocations.
   - Add diagnostics before changing allocation sizes or eviction behavior.
   - Avoid arbitrary memory caps that could cause crashes or corrupted rendering.

4. **Low-end profile (only after measurements)**
   - Evaluate a lower internal resolution and conservative render-target formats.
   - Evaluate disabling optional MSAA and other expensive effects.
   - Consider bounded texture and pipeline caches with safe eviction.
   - Preserve frame pacing and correctness; do not claim FPS gains without repeatable
     on-device measurements.

5. **Validation**
   - Compare the same save and repeatable route before/after.
   - Record average and percentile frame times, crashes, peak memory and visual
     regressions.
   - Keep an upstream-compatible default profile.

## Initial success criteria

A change is accepted only when it builds, launches, and passes repeatable tests.
A lower RAM requirement or playable performance on the POCO C71 must not be
claimed until it has been measured on that exact device.
