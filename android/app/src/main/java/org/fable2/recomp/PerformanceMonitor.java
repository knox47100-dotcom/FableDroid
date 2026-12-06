package org.fable2.recomp;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Low-overhead session telemetry for diagnosing memory pressure and thermal
 * throttling on Android. This deliberately observes only: it never changes
 * clocks, CPU scheduling, GPU settings, or game rendering.
 */
final class PerformanceMonitor {
    private static final String TAG = "FablePerf";
    private static final long INTERVAL_MS = 5000L;

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final File report;
    private final ActivityManager activityManager;
    private final PowerManager powerManager;
    private boolean running;

    private final Runnable sampleTask = new Runnable() {
        @Override public void run() {
            if (!running) return;
            sample();
            handler.postDelayed(this, INTERVAL_MS);
        }
    };

    PerformanceMonitor(Context context) {
        this.context = context.getApplicationContext();
        activityManager = (ActivityManager) this.context.getSystemService(Context.ACTIVITY_SERVICE);
        powerManager = (PowerManager) this.context.getSystemService(Context.POWER_SERVICE);
        File dir = this.context.getExternalFilesDir(null);
        if (dir == null) dir = this.context.getFilesDir();
        File telemetry = new File(dir, "performance");
        if (!telemetry.isDirectory() && !telemetry.mkdirs()) telemetry = dir;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        report = new File(telemetry, "fable2-session-" + stamp + ".csv");
        createHeader();
    }

    void start() {
        if (running) return;
        running = true;
        sample();
        handler.postDelayed(sampleTask, INTERVAL_MS);
    }

    void stop() {
        running = false;
        handler.removeCallbacks(sampleTask);
        sample();
    }

    private void createHeader() {
        append("timestamp,elapsed_ms,available_ram_mib,total_ram_mib,low_memory,process_pss_mib,native_heap_mib,java_heap_used_mib,java_heap_max_mib,thermal_status,battery_temp_c,battery_level_pct\n");
        Log.i(TAG, "Session report: " + report.getAbsolutePath());
    }

    private void sample() {
        if (activityManager == null) return;
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memory);
        Runtime runtime = Runtime.getRuntime();
        long javaUsed = runtime.totalMemory() - runtime.freeMemory();
        int thermal = -1;
        if (Build.VERSION.SDK_INT >= 29 && powerManager != null) {
            try { thermal = powerManager.getCurrentThermalStatus(); }
            catch (RuntimeException ignored) { }
        }
        int batteryTemp = -1;
        int batteryLevel = -1;
        try {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                batteryTemp = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) batteryLevel = Math.round(level * 100f / scale);
            }
        } catch (RuntimeException ignored) { }

        long now = System.currentTimeMillis();
        String line = String.format(Locale.ROOT,
            "%d,%d,%d,%d,%s,%d,%d,%d,%d,%d,%.1f,%d\n",
            now, android.os.SystemClock.elapsedRealtime(),
            memory.availMem / (1024L * 1024L), memory.totalMem / (1024L * 1024L),
            memory.lowMemory, Debug.getPss() / 1024,
            Debug.getNativeHeapAllocatedSize() / (1024L * 1024L),
            javaUsed / (1024L * 1024L), runtime.maxMemory() / (1024L * 1024L),
            thermal, batteryTemp < 0 ? -1f : batteryTemp / 10f, batteryLevel);
        append(line);
        Log.i(TAG, line.trim());
    }

    private synchronized void append(String value) {
        try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(report, true), StandardCharsets.UTF_8)) {
            writer.write(value);
        } catch (Exception error) {
            Log.w(TAG, "Could not write performance report", error);
        }
    }
}
