package dev.notune.transcribe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.SystemClock;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Arrays;

/** Isolated physical-device smoke and latency benchmark; only synthetic text, no ASR. */
final class CleanupPreviewDeviceTest {
    private static final String CANARY = "We can, uh, ship today.";
    private static final String CANARY_EXPECTED = "We can ship today.";
    private static final String UNCHANGED = "Keep useState and --no-verify unchanged.";
    private static final String MEANINGFUL = "We should put the blue folder on the top shelf.";
    private static final String CRITICAL = "Do not send $17.90 to the old address.";
    private static final String MEDIUM = "I wanted to ask you, um, about the missing receipt. "
            + "We should leave the original copy at the front desk and bring the blue folder home. "
            + "Please check with the manager before making any change to the delivery schedule.";

    private CleanupPreviewDeviceTest() { }

    static void run(Instrumentation test) {
        Bundle result = new Bundle();
        JSONObject report = new JSONObject();
        JSONArray failures = new JSONArray();
        int code = Activity.RESULT_OK;
        try {
            Context context = test.getTargetContext();
            require(context.getPackageName().equals("app.offlinespeechtotext.validation"),
                    "isolated validation package required");
            installPackForTest(test, context);
            report.put("device", Build.MODEL);
            report.put("android_sdk", Build.VERSION.SDK_INT);
            report.put("abis", new JSONArray(Arrays.asList(Build.SUPPORTED_ABIS)));
            report.put("legacy_cache_existed", new File(context.getCacheDir(), "cleanup-preview-v3").isDirectory());
            CleanupPreviewModel.release();
            report.put("pss_before_kib", Debug.getPss());
            report.put("quality_failures", failures);

            // First call after native release includes loading; initial extraction/hash
            // is never included because the pack is unpacked before this point.
            long started = SystemClock.elapsedRealtimeNanos();
            String cold = CleanupPreviewModel.clean(context, CANARY, false);
            report.put("cold_ms", elapsedMs(started));
            report.put("cold_output", cold);
            require(cold != null && !cold.trim().isEmpty(), "empty cold result");
            report.put("pss_cold_kib", Debug.getPss());
            report.put("meaningful_output", CleanupPreviewModel.clean(context, MEANINGFUL, false));
            check(failures, MEANINGFUL.equals(report.getString("meaningful_output")),
                    "meaningful complete sentence was changed");
            check(failures, CANARY_EXPECTED.equals(cold), "filler canary did not produce the exact edit");

            String longText = repeatedParagraph();
            String[] inputs = { CANARY, UNCHANGED, CRITICAL, MEDIUM, longText };
            double[] times = new double[20];
            double[][] byFixture = new double[inputs.length][times.length / inputs.length];
            JSONArray warm = new JSONArray();
            report.put("warm", warm);
            for (int i = 0; i < times.length; i++) {
                int fixture = i % inputs.length;
                String original = inputs[fixture];
                boolean parakeet = (i % 2 != 0);
                started = SystemClock.elapsedRealtimeNanos();
                String cleaned = CleanupPreviewModel.clean(context, original, parakeet);
                times[i] = elapsedMs(started);
                byFixture[fixture][i / inputs.length] = times[i];
                JSONObject sample = new JSONObject();
                sample.put("fixture", fixture);
                sample.put("asr", parakeet ? "parakeet" : "qwen3");
                sample.put("characters", original.length());
                sample.put("latency_ms", times[i]);
                sample.put("changed", !original.equals(cleaned));
                // Only the short synthetic outputs are returned, avoiding large
                // instrumentation bundles for long-text tests.
                if (fixture < 3) sample.put("output", cleaned);
                warm.put(sample);

                require(cleaned != null && !cleaned.trim().isEmpty(), "empty preview at fixture " + fixture);
                if (fixture == 0) {
                    check(failures, CANARY_EXPECTED.equals(cleaned), "warm canary differs at sample " + i);
                    check(failures, "We can, uh, ship today.".equals(original), "original transcript changed");
                }
                if (fixture == 1) check(failures, UNCHANGED.equals(cleaned), "structured canary modified at sample " + i);
                if (fixture == 2) check(failures, cleaned.contains("Do not") && cleaned.contains("$17.90"),
                        "critical literal changed at sample " + i);
                if (fixture == 4) {
                    for (int box = 1; box < 50; box++) {
                        check(failures, cleaned.contains(String.format(java.util.Locale.ROOT,
                                "box %03d", box)), "long-text box missing at sample " + i + ": " + box);
                    }
                }
            }
            report.put("warm_p50_ms", percentile(times, 0.50));
            report.put("warm_p95_ms", percentile(times, 0.95));
            JSONArray lengths = new JSONArray();
            for (int i = 0; i < inputs.length; i++) {
                JSONObject length = new JSONObject();
                length.put("fixture", i);
                length.put("characters", inputs[i].length());
                length.put("p50_ms", percentile(byFixture[i], 0.50));
                length.put("p95_ms", percentile(byFixture[i], 0.95));
                lengths.put(length);
            }
            report.put("warm_by_fixture", lengths);
            report.put("pss_warm_kib", Debug.getPss());
            exercisePreview(test, report, failures);
            if (failures.length() > 0) code = Activity.RESULT_CANCELED;
            report.put("status", failures.length() == 0 ? "PASS" : "FAIL");
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            try {
                report.put("status", "FAIL");
                report.put("failure", error.toString());
            } catch (Exception ignored) { }
        } finally {
            try {
                CleanupPreviewModel.release();
                report.put("pss_released_kib", Debug.getPss());
            } catch (Throwable error) {
                code = Activity.RESULT_CANCELED;
                try {
                    report.put("status", "FAIL");
                    report.put("release_failure", error.toString());
                } catch (Exception ignored) { }
            }
        }
        result.putString("cleanup_preview", report.toString());
        test.finish(code, result);
    }


    private static void exercisePreview(Instrumentation test, JSONObject report, JSONArray failures)
            throws Exception {
        Activity activity = test.startActivitySync(new Intent(test.getTargetContext(),
                CleanupPreviewActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            final String[] output = {""};
            final boolean[] complete = {false};
            final boolean[] originalRetained = {false};
            final boolean[] copyEnabled = {false};
            final boolean[] secure = {false};
            test.runOnMainSync(() -> {
                EditText original = activity.findViewById(R.id.cleanup_input);
                original.setText(CANARY);
                ((android.widget.CompoundButton) activity.findViewById(R.id.cleanup_parakeet))
                        .setChecked(false);
                secure[0] = (activity.getWindow().getAttributes().flags
                        & WindowManager.LayoutParams.FLAG_SECURE) != 0;
                activity.findViewById(R.id.cleanup_run).performClick();
            });
            long deadline = SystemClock.elapsedRealtime() + 20_000;
            while (SystemClock.elapsedRealtime() < deadline && !complete[0]) {
                test.runOnMainSync(() -> {
                    complete[0] = activity.findViewById(R.id.cleanup_run).isEnabled();
                    output[0] = ((TextView) activity.findViewById(R.id.cleanup_result)).getText().toString();
                    originalRetained[0] = CANARY.contentEquals(
                            ((EditText) activity.findViewById(R.id.cleanup_input)).getText());
                    copyEnabled[0] = activity.findViewById(R.id.cleanup_copy).isEnabled();
                });
                if (!complete[0]) SystemClock.sleep(100);
            }
            report.put("screen_output", output[0]);
            report.put("screen_original_retained", originalRetained[0]);
            report.put("screen_copy_enabled", copyEnabled[0]);
            report.put("screen_secure", secure[0]);
            check(failures, complete[0], "preview screen did not complete");
            check(failures, originalRetained[0], "preview screen overwrote original");
            check(failures, copyEnabled[0], "preview result not copyable");
            check(failures, CANARY_EXPECTED.equals(output[0]), "preview screen canary differs");
            check(failures, secure[0], "preview screen not secure");
            final boolean[] cleared = {false};
            test.runOnMainSync(() -> {
                ((EditText) activity.findViewById(R.id.cleanup_input)).setText("A new synthetic sentence.");
                cleared[0] = ((TextView) activity.findViewById(R.id.cleanup_result)).getText().length() == 0
                        && !activity.findViewById(R.id.cleanup_copy).isEnabled();
            });
            report.put("screen_edit_invalidated_result", cleared[0]);
            check(failures, cleared[0], "editing original did not invalidate suggestion");
            File termsFile = new File(test.getTargetContext().getFilesDir(), CustomTerms.FILE_NAME);
            byte[] savedTerms = termsFile.isFile()
                    ? java.nio.file.Files.readAllBytes(termsFile.toPath()) : null;
            try {
                CustomTerms.write(test.getTargetContext().getFilesDir(), "uh");
                String protectedOut = CleanupPreviewModel.clean(test.getTargetContext(), CANARY, false);
                report.put("protected_term_output", protectedOut);
                check(failures, protectedOut != null && protectedOut.contains("uh"),
                        "saved preferred word was deleted by cleanup preview");
            } finally {
                if (savedTerms == null) java.nio.file.Files.deleteIfExists(termsFile.toPath());
                else java.nio.file.Files.write(termsFile.toPath(), savedTerms);
            }
        } finally {
            test.runOnMainSync(activity::finish);
            test.waitForIdleSync();
        }
    }

    private static void check(JSONArray failures, boolean condition, String failure) {
        if (!condition) failures.put(failure);
    }

    private static String repeatedParagraph() {
        StringBuilder text = new StringBuilder();
        for (int i = 1; i < 50; i++) {
            if (i > 1) text.append(' ');
            text.append(String.format(java.util.Locale.ROOT,
                    "The label on box %03d matches the inventory.", i));
        }
        return text.toString();
    }

    private static double elapsedMs(long start) {
        return (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0;
    }

    private static double percentile(double[] values, double percentile) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[(int) Math.ceil(sorted.length * percentile) - 1];
    }

    /**
     * Installs the cleanup pack through the same verified install and unpack steps as the
     * in-app download. The test APK carries the pack only when built with
     * -PcleanupPackForTest=DIR; the app APK never does.
     */
    private static void installPackForTest(Instrumentation test, Context context) throws Exception {
        File filesDir = context.getFilesDir();
        if (CleanupPack.isInstalled(filesDir)) return;
        File staged = new File(context.getCacheDir(), "cleanup-pack-test.zip");
        try (java.io.InputStream in = test.getContext().getAssets().open(CleanupPack.FILE_NAME);
             java.io.OutputStream out = new java.io.FileOutputStream(staged)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
        } catch (java.io.IOException missing) {
            throw new IllegalStateException("cleanup pack not installed; build the test APK with -PcleanupPackForTest");
        }
        ModelInstaller.installVerified(filesDir, staged, CleanupPack.DESCRIPTOR);
        CleanupPack.installDownloaded(filesDir);
        require(CleanupPack.isInstalled(filesDir), "cleanup pack did not install");
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
