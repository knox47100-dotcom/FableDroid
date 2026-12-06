# POCO C71 target profile

This is the known target profile for the optimization branch. Values come from
the user's earlier device diagnostics, not from a fresh run of this branch.

| Item | Recorded value |
|---|---|
| Device | POCO C71 |
| SoC | Unisoc Tiger T615 |
| GPU | ARM Mali-G57 |
| Vulkan | 1.3.278 |
| Vulkan driver identifier | 205524992 |
| OpenGL ES | 3.2 |
| GLSL ES | 3.20 |
| ABI | arm64-v8a |
| Android | 15 / API 35 |
| Physical RAM reported | 2788 MiB |
| Available RAM during that earlier test | 940 MiB |
| User-reported memory configuration | 3 GB physical + 3 GB virtual |

Virtual/extended memory is not equivalent to physical RAM or GPU memory. The
940 MiB free figure is a point-in-time measurement and must not be treated as
the amount available when Fable II starts.

## Profile decisions

- Use Android's system Vulkan driver. Mesa Turnip is a Freedreno driver for
  Qualcomm Adreno GPUs and must not be selected for Mali.
- Do not force the renderer switches or CPU wait timings measured only on Adreno
  740 + Turnip v27.
- Keep 1x internal resolution, MSAA off and two frames in flight as the initial
  low-end baseline.
- Default FXAA off outside the validated Adreno 7xx profile; it remains a
  user-selectable option.
- Skip copying the bundled Turnip library to private storage on Mali and remove
  an existing unused bundled copy.
- Record process PSS and native heap allocation in the launcher diagnostics.

## Validation still required

The recorded Vulkan version does not identify the exact Vulkan driver/device
properties or supported extensions. A native Vulkan physical-device probe is
still required before enabling Mali-specific extensions or renderer paths.

No Fable II benchmark has yet been run on this POCO C71. The upstream project's
8 GB minimum remains unverified and must not be represented as solved by this
profile. First build and launch, then capture repeatable frame-time and memory
measurements before attempting deeper renderer changes.

## Low-memory profile (updated 2026-12-06)

The launcher detects devices with 4 GiB or less of physical RAM and limits
`vulkan_max_frames_in_flight` to 1. This reduces the number of queued frames
and may reduce transient render-resource pressure, but can affect frame pacing.
There is no POCO C71 measurement proving a total-RAM reduction yet.

When Play starts, the launcher Activity now finishes after opening the SDL game
Activity. This releases the launcher's diagnostics/settings view tree instead
of keeping it alive underneath gameplay. The expected saving is limited to
Android-side UI memory; it does not reduce the game's native guest RAM or GPU
allocations and has not yet been measured on the POCO C71.

The launcher does **not** force texture-morphing patches. The earlier experiment
that wrote `realtime_texture_morphing = false` and
`disable_texture_morphing = true` was removed because it could suppress
character aging, morality and scar appearance without a measured RAM benefit.
The native Android default remains in control of those features.

Next optimization work should be driven by on-device PSS/native-heap and
frame-time captures. Do not enable Adreno/Turnip-specific renderer flags on the
Mali-G57 without device-specific validation.


## Gameplay measurement build (2026-12-06)

The launcher now exposes **Record performance diagnostics** (enabled by default).
When enabled, the game config asks the native guest FPS logger to report every
5 seconds. The Android activity also writes a low-overhead CSV session report
every 5 seconds while gameplay is in the foreground:

- available and total Android RAM, plus Android's low-memory flag;
- process PSS and native heap allocation;
- Java heap use and maximum;
- Android thermal status (when available);
- battery temperature and charge level (battery temperature is only a rough
  heat indicator, not a direct SoC temperature measurement).

Reports are written to
`Android/data/org.fable2.recomp/files/performance/`. Sampling pauses when the
game activity is backgrounded and resumes when it returns. This is measurement
instrumentation, not an FPS optimization; it helps distinguish memory pressure
and thermal throttling from rendering/CPU bottlenecks. The logger is opt-in via
the launcher setting and does not change clocks, GPU driver selection, or
rendering quality.

### Important optimization boundary

The Android package currently stages the official prebuilt ARM64 native runtime.
The Android Java launcher/configuration and the app-side recompiled code can be
changed in this repository, but changes to renderer internals only help the APK
if the corresponding native library is rebuilt and packaged. Do not claim that
a native renderer optimization has shipped merely because a C++ source file or
configuration experiment exists. Mali-G57-specific renderer work must be
measured on the POCO C71 before being enabled by default.
