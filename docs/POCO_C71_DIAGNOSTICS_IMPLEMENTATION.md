# First implementation: Android device diagnostics

This branch now adds a read-only compatibility panel to the launcher.

## Files changed

- `android/app/src/main/java/org/fable2/recomp/DeviceDiagnostics.java`
  - Reads Android release/API and primary ABI.
  - Reads total and currently available physical RAM from ActivityManager.
  - Reads the app memory class and current Java heap use.
  - Reads the Vulkan feature version reported by Android's package manager.
  - Includes the system OpenGL renderer string from the existing isolated EGL probe.
- `android/app/src/main/java/org/fable2/recomp/LauncherActivity.java`
  - Displays the diagnostics in a new card above graphics settings.
  - Explicitly labels the renderer string as OpenGL, not as a Vulkan physical-device query.

## Why this is first

The project is primarily tested on Adreno 740, while this target is a Unisoc
T615-based POCO C71. We should not guess the precise GPU, Vulkan driver, memory
budget or ABI. These values determine whether a Mali-specific renderer path is
needed and which optimizations are safe.

## Important limitation

The displayed Vulkan version is the Android feature declaration, not the Vulkan
physical-device properties or extension list. The GPU name is the system GLES
renderer string, which can differ from the Vulkan driver/device name.

A native Vulkan probe using `vkEnumeratePhysicalDevices`,
`vkGetPhysicalDeviceProperties`, memory properties and extension enumeration
is still required before making driver-specific renderer changes.

## Device test procedure

1. Build and install this branch on the target phone.
2. Open the launcher and copy the complete diagnostics card text.
3. Record the same data after a reboot, before launching other heavy apps.
4. Compare reported total/available RAM and renderer details with Android's
   device information.
5. Only then implement a low-memory profile and native Vulkan capability probe.

## Validation status

Source changes committed. A full Android Gradle/NDK build and on-device test
have not yet been run from this environment. This is instrumentation, not a
claim that the game now runs on the POCO C71.
