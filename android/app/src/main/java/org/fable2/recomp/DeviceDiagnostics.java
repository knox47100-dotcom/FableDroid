package org.fable2.recomp;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Debug;
import java.util.Locale;

/** Read-only device diagnostics used to establish real low-end compatibility limits. */
final class DeviceDiagnostics {
    private DeviceDiagnostics() {}

    static String snapshot(Context context) {
        String gpu = GpuDetector.renderer();
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);

        long totalRamMiB = memory.totalMem / (1024L * 1024L);
        long availableRamMiB = memory.availMem / (1024L * 1024L);
        long appMaxMiB = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        long appUsedMiB = (Runtime.getRuntime().totalMemory()
            - Runtime.getRuntime().freeMemory()) / (1024L * 1024L);

        int vulkanVersion = 0;
        try {
            PackageManager pm = context.getPackageManager();
            if (Build.VERSION.SDK_INT >= 24 && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)) {
                android.content.pm.FeatureInfo feature =
                    pm.getSystemAvailableFeatures() == null ? null : findVulkan(pm.getSystemAvailableFeatures());
                if (feature != null) vulkanVersion = feature.version;
            }
        } catch (RuntimeException ignored) { }

        String version = vulkanVersion == 0 ? "not reported by Android" :
            String.format(Locale.ROOT, "%d.%d", (vulkanVersion >>> 22) & 0x7f, (vulkanVersion >>> 12) & 0x3ff);

        String family = DriverPolicy.family(gpu);
        String profile = family.equals("Adreno 7xx")
            ? "Adreno 7xx benchmark profile"
            : "Conservative cross-vendor profile";
        String driver = new Settings(context).driver();
        return "GPU (OpenGL system renderer): " + (gpu.isEmpty() ? "unknown" : gpu)
            + "\nGPU family: " + family
            + "\nRenderer profile: " + profile
            + "\nSelected Vulkan driver: " + (driver.isEmpty() ? "Android system driver" : driver)
            + "\nAndroid: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
            + "\nABI: " + (Build.SUPPORTED_ABIS.length == 0 ? "unknown" : Build.SUPPORTED_ABIS[0])
            + "\nPhysical RAM: " + totalRamMiB + " MiB"
            + "\nAvailable RAM now: " + availableRamMiB + " MiB"
            + "\nApp memory class: " + manager.getMemoryClass() + " MiB"
            + "\nApp large memory class: " + manager.getLargeMemoryClass() + " MiB"
            + "\nCurrent Java heap: " + appUsedMiB + " / " + appMaxMiB + " MiB"
            + "\nProcess PSS: " + (Debug.getPss() / 1024) + " MiB"
            + "\nNative heap allocated: " + (Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)) + " MiB"
            + "\nAndroid Vulkan feature version: " + version
            + (memory.lowMemory ? "\nAndroid reports LOW MEMORY right now." : "");
    }

    private static android.content.pm.FeatureInfo findVulkan(android.content.pm.FeatureInfo[] features) {
        for (android.content.pm.FeatureInfo feature : features) {
            if ("android.hardware.vulkan.version".equals(feature.name)) return feature;
        }
        return null;
    }
}
