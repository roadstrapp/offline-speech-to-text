package dev.notune.transcribe;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.security.SecureRandom;

/** Content-free session correlation and low-rate resource snapshots. Never owns recognition. */
final class TroubleshootingSession {
    private static final long SAMPLE_INTERVAL_MS = 15_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Context context;
    private final File filesDir;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // Zero tells the native worker there is no troubleshooting session.
    private final long id = 1L + Math.floorMod(RANDOM.nextLong(), 999_999_999_999L);
    private final String process;
    private final String route;
    private final long started = SystemClock.elapsedRealtime();
    private final long startedCpu = Process.getElapsedCpuTime();
    private volatile boolean ended;
    private final Runnable sample = new Runnable() {
        @Override public void run() {
            if (ended || !DiagnosticLog.isTroubleshootingEnabled(filesDir)) return;
            resourceSnapshot();
            handler.postDelayed(this, SAMPLE_INTERVAL_MS);
        }
    };

    private TroubleshootingSession(Context context, String process, String route) {
        this.context = context.getApplicationContext();
        this.filesDir = context.getFilesDir();
        this.process = process;
        this.route = route;
        event("capture", "start");
        sample.run();
    }

    static TroubleshootingSession start(Context context, String process, String route) {
        return DiagnosticLog.isTroubleshootingEnabled(context.getFilesDir())
                ? new TroubleshootingSession(context, process, route) : null;
    }

    long id() { return ended ? 0L : id; }

    void event(String phase, String reason) {
        if (ended) return;
        DiagnosticLog.troubleshootingEvent(filesDir, "session", prefix()
                + ",phase=" + phase + ",reason=" + reason
                + ",elapsed_ms=" + Math.max(0, SystemClock.elapsedRealtime() - started));
    }

    void pipeline(long prepareMs, long decodeMs, long postprocessMs, long stopWaitMs, int windows, int family, int warm) {
        if (ended) return;
        String[] families = {"unknown", "whisper", "parakeet", "moonshine", "gigaam", "medasr", "granite", "cohere", "tinyasr"};
        DiagnosticLog.troubleshootingEvent(filesDir, "pipeline", prefix()
                + ",prepare_ms=" + Math.max(0, prepareMs)
                + ",decode_ms=" + Math.max(0, decodeMs)
                + ",postprocess_ms=" + Math.max(0, postprocessMs)
                + ",stop_wait_ms=" + Math.max(0, stopWaitMs)
                + ",prepared_windows=" + Math.max(0, windows)
                + ",model_family=" + (family >= 0 && family < families.length ? families[family] : "unknown")
                + ",model_warm=" + (warm == 1 ? 1 : 0));
    }

    void finish(String reason) {
        if (ended) return;
        event("delivery", reason);
        resourceSnapshot();
        ended = true;
        handler.removeCallbacks(sample);
    }

    void windowPlan(long rawLimitMs, int plannedWindows) {
        if (ended) return;
        DiagnosticLog.troubleshootingEvent(filesDir, "window_plan", prefix()
                + ",raw_window_limit_ms=" + Math.max(0, rawLimitMs)
                + ",planned_windows=" + Math.max(0, plannedWindows));
    }

    private String prefix() {
        return "process=" + process + ",session_id=" + id + ",route=" + route
                + ",version_code=" + BuildConfig.VERSION_CODE;
    }

    private void resourceSnapshot() {
        // CPU belongs to this entire process, not necessarily this session.
        // Battery/thermal state is context, never an app-attributed energy reading.
        String percent = "unknown";
        String power = "unknown";
        String thermal = "unknown";
        try {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int level = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level >= 0 && scale > 0) percent = Long.toString(Math.min(100, level * 100L / scale));
            int plugged = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
            if (plugged >= 0) power = plugged == 0 ? "battery" : "external";
        } catch (RuntimeException ignored) {
            // Restricted battery access must not discard the CPU or thermal reading.
        }
        try {
            PowerManager manager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (Build.VERSION.SDK_INT >= 29 && manager != null) {
                int status = manager.getCurrentThermalStatus();
                if (status >= 0 && status <= 6) thermal = Integer.toString(status);
            }
        } catch (RuntimeException ignored) {
            // The device may not expose thermal status.
        }
        DiagnosticLog.troubleshootingEvent(filesDir, "resource", prefix()
                + ",elapsed_ms=" + Math.max(0, SystemClock.elapsedRealtime() - started)
                + ",cpu_ms=" + Math.max(0, Process.getElapsedCpuTime() - startedCpu)
                + ",battery_pct=" + percent + ",power=" + power + ",thermal=" + thermal);
    }
}
