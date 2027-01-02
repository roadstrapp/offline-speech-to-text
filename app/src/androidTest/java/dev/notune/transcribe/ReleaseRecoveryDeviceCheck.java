package dev.notune.transcribe;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;

import org.json.JSONObject;

/** Explicit selectors and receipts for the signed 0.43 validation fixture. */
final class ReleaseRecoveryDeviceCheck {
    static final String ARGUMENT = "ostt_0430";
    private static final String PACKAGE = "app.offlinespeechtotext.validation";

    private ReleaseRecoveryDeviceCheck() {}

    static void run(Instrumentation test, String phase) {
        Bundle result = new Bundle();
        int code = Activity.RESULT_OK;
        try {
            if (!PACKAGE.equals(test.getTargetContext().getPackageName())) {
                throw new AssertionError("Recovery fixtures require the isolated validation package");
            }
            JSONObject evidence;
            switch (phase) {
                case "import-arm":
                    ImportRecoveryDeviceCheck.arm(test);
                    throw new AssertionError("Import arm returned before the host stopped its process");
                case "import-check":
                    evidence = ImportRecoveryDeviceCheck.checkAfterRestart(test.getTargetContext());
                    break;
                case "pack-arm":
                case "pack-check":
                case "pack-retry":
                case "pack-persist":
                    evidence = PackRecoveryDeviceCheck.run(test, phase);
                    break;
                case "tinyasr-en-de":
                case "tinyasr-en-de-resume":
                case "tinyasr-en-de-restart":
                case "tinyasr-en-de-readiness":
                case "tinyasr-en-de-auto":
                case "tinyasr-en-de-acoustic":
                    evidence = TinyAsrBatchDeviceCheck.run(test, phase);
                    break;
                case "download-arm":
                case "download-resume":
                    evidence = ModelDownloadRecoveryDeviceCheck.run(test.getTargetContext(), phase);
                    break;
                default:
                    throw new IllegalArgumentException("Unknown recovery phase");
            }
            result.putString(ARGUMENT, receipt(phase, evidence).toString());
        } catch (Throwable failure) {
            code = Activity.RESULT_CANCELED;
            result.putString("failure", phase + ": " + failure);
        }
        test.finish(code, result);
    }

    static JSONObject receipt(String phase, JSONObject evidence) throws org.json.JSONException {
        return evidence.put("version", 1).put("phase", phase).put("status", "PASS");
    }
}
