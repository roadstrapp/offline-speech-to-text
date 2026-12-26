package dev.notune.transcribe;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** One in-memory report for a single user-confirmed export. */
final class DiagnosticReport {
    private DiagnosticReport() {}

    /** Only a hint for the consent dialog. Never read a transcript to decide whether to offer it. */
    static boolean hasTranscripts(File filesDir) {
        File trace = new File(filesDir, TranscriptDiagnostics.LOG_FILE);
        return trace.isFile() && trace.length() > 0;
    }

    /** Call on the worker before launching the destination picker. Keep only the returned bytes. */
    static byte[] snapshot(File filesDir, String versionName, int versionCode, int androidApi,
                           boolean packagedModelAvailable, boolean includeTranscripts) throws IOException {
        Instant created = Instant.now();
        byte[] transcripts = includeTranscripts ? TranscriptDiagnostics.snapshot(filesDir) : new byte[0];
        byte[] events = DiagnosticLog.snapshot(filesDir);
        String header = "Offline Speech to Text diagnostic report\n"
                + "Created (UTC) = " + created + "\n"
                + "App version = " + versionName + " (" + versionCode + ")\n"
                + "Android API = " + androidApi + "\n"
                + "Audio = excluded\n"
                + "Transcript text = " + (transcripts.length > 0 ? "included (sensitive)"
                        : includeTranscripts ? "no retained transcripts" : "excluded") + "\n"
                + "\nCurrent settings\n"
                + "Activity logging = " + state(DiagnosticLog.isEnabled(filesDir)) + "\n"
                + "Performance details = " + state(DiagnosticLog.isTroubleshootingEnabled(filesDir)) + "\n"
                + "Text capture = " + state(TranscriptDiagnostics.captureToken(filesDir) != null) + "\n"
                + "Selected model = " + selectedModel(filesDir, packagedModelAvailable) + "\n"
                + "CPU threads = " + configuredThreads(filesDir) + "\n"
                + "Language mode = " + languageMode(filesDir) + "\n"
                + "Translation = " + setting(filesDir, "model_translate") + "\n"
                + "Background predecode = " + setting(filesDir, "background_predecode") + "\n"
                + "Bluetooth microphone = " + setting(filesDir, "bluetooth_mic") + "\n"
                + "Pause other audio = " + setting(filesDir, "pause_audio") + "\n"
                + "Keyboard auto-record = " + setting(filesDir, "auto_record") + "\n"
                + "Stop on keyboard close = " + setting(filesDir, "stop_on_hide") + "\n"
                + "Silence threshold (ms) = " + AutoStopDelay.get(filesDir) + "\n"
                + "Automatic stop = " + setting(filesDir, "auto_stop") + "\n"
                + "Keep filler words = " + setting(filesDir, "exact_words") + "\n"
                + "\nActivity and performance events (Unix time in milliseconds)\n"
                + (events.length == 0 ? "No retained events.\n" : "");

        ByteArrayOutputStream report = new ByteArrayOutputStream(events.length + transcripts.length + 1024);
        report.write(header.getBytes(StandardCharsets.UTF_8));
        report.write(events);
        if (transcripts.length > 0) {
            report.write("\nSensitive transcript diagnostics (JSONL)\n".getBytes(StandardCharsets.UTF_8));
            report.write(transcripts);
        }
        return report.toByteArray();
    }

    private static String state(boolean enabled) {
        return enabled ? "on" : "off";
    }

    private static String setting(File filesDir, String name) {
        return state(new File(filesDir, name).isFile());
    }

    private static String selectedModel(File filesDir, boolean packagedModelAvailable) {
        String selection = marker(filesDir, "active_model");
        if (selection == null) return "unknown";
        if (selection.isEmpty()) {
            if (!packagedModelAvailable && !SpeechModelInventory.hasRetainedBuiltInModel(filesDir)) {
                return "none selected";
            }
            return ModelCatalog.verifiedDefault().displayName;
        }
        ModelDescriptor entry = ModelCatalog.findByFileName(selection);
        if (entry == null || !VerifiedModelProvenance.isVerified(filesDir,
                new File(new File(filesDir, "models"), entry.fileName), entry)) {
            return "custom or unknown";
        }
        return entry.displayName;
    }

    private static String languageMode(File filesDir) {
        String list = marker(filesDir, "model_languages");
        String hint = marker(filesDir, "model_language");
        if (list == null || hint == null) return "unknown";
        if (!list.isEmpty() && SpokenLanguages.read(filesDir).size() > 1) return "multilingual";
        return hint.isEmpty() || "auto".equalsIgnoreCase(hint) ? "automatic" : "fixed";
    }

    private static String configuredThreads(File filesDir) {
        String value = marker(filesDir, "model_threads");
        if (value == null) return "unknown";
        if (value.isEmpty()) return "automatic";
        // Only the choices offered in model preferences.
        return value.matches("[1-6]|8") ? value : "other";
    }

    /** Only for comparison against fixed choices. Never copy arbitrary marker contents into a report. */
    private static String marker(File filesDir, String name) {
        File file = new File(filesDir, name);
        if (!file.isFile()) return "";
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[129];
            int length = 0;
            while (length < buffer.length) {
                int count = in.read(buffer, length, buffer.length - length);
                if (count < 0) return new String(buffer, 0, length, StandardCharsets.UTF_8).trim();
                length += count;
            }
        } catch (IOException ignored) {
            // Missing configuration should never prevent exporting the retained events.
        }
        return null;
    }
}
