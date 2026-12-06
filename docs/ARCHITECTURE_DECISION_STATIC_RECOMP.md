# Architecture decision: keep static recompilation

Status: accepted for the POCO C71 optimization branch.

## Decision

Keep the existing PowerPC-to-native-C++ static recompilation and Vulkan renderer.
Do not replace it with instruction-by-instruction Xbox 360 emulation and do not
attempt a second full recompilation pipeline.

FableDroid already translates the guest game code to native ARM64 C++ and
translates Xbox 360 GPU commands to Vulkan. Replacing that architecture would
add substantial CPU overhead and engineering risk without a demonstrated
performance benefit on the Unisoc T615.

## Why this is the right direction

- The existing static recompilation avoids per-instruction CPU emulation.
- The renderer already has measured optimizations and a persistent shader cache.
- The main remaining challenge for this target is GPU/driver compatibility and
  the device's limited physical RAM, not the choice between static recompilation
  and conventional emulation.
- The current project is tuned and primarily tested on Adreno 7xx. Its own
  Android documentation directs non-Adreno devices to the Android system Vulkan
  driver; bundled Mesa Turnip is not a Mali driver.

## Work order

1. Establish the exact target hardware facts on the POCO C71: ABI, Android API,
   Vulkan device and driver strings, Vulkan API level/extensions, memory heap
   sizes/budgets, Android memory class and available physical RAM.
2. Build the existing arm64 Android target unchanged and verify startup.
3. Audit renderer assumptions that are Adreno-specific. Add capability checks
   and conservative fallbacks only where the Vulkan specification and testing
   support them.
4. Instrument CPU time, GPU time, frame pacing, RSS/PSS, allocation failures,
   shader compile stalls and texture residency.
5. Only then add an opt-in low-memory profile. Evaluate internal resolution,
   optional MSAA, cache bounds and texture residency one change at a time.
6. Benchmark identical scenes and compare visual correctness, frame-time
   percentiles, peak memory and stability.

## Explicit non-goals

- Do not promise a fixed FPS or claim the 8 GB RAM requirement is removed.
- Do not force-install an Adreno-only Turnip driver on Mali.
- Do not lower arbitrary memory limits without measuring allocation lifetimes.
- Do not change game assets or include copyrighted game content in this repo.
- Do not replace static recompilation with a full Xbox 360 emulator.

## Acceptance criteria

A change is retained only if it builds for arm64, runs on a supported test
device, has repeatable measurements, and does not introduce rendering or
stability regressions. POCO C71 compatibility is unconfirmed until measured
on the actual handset.
