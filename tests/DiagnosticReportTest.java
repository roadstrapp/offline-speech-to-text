package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

public final class DiagnosticReportTest {
    public static void main(String[] args) throws Exception {
        TranscriptDiagnostics.configureClock(3, () -> 1000L);
        settingsAndEmptyLogs();
        consentAndRetention();
        unavailableTranscriptStore();
        System.out.println("DiagnosticReportTest passed");
    }

    private static byte[] snapshot(File dir, boolean includeTranscripts) throws IOException {
        return DiagnosticReport.snapshot(dir, "1.2.3", 42, 33, false, includeTranscripts);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void settingsAndEmptyLogs() throws Exception {
        Path root = Files.createTempDirectory("ostt-report-settings-");
        File dir = root.toFile();
        assert !DiagnosticReport.hasTranscripts(dir);
        String empty = text(snapshot(dir, false));
        assert empty.contains("App version = 1.2.3 (42)\nAndroid API = 33\n");
        Instant.parse(empty.split("\n")[1].split(" = ")[1]);
        assert empty.contains("CPU threads = automatic");
        assert empty.contains("Selected model = none selected");
        String builtIn = "Selected model = " + ModelCatalog.findByFileName(DefaultModelContract.FILE_NAME).displayName;
        assert text(DiagnosticReport.snapshot(dir, "1.2.3", 42, 33, true, false)).contains(builtIn);
        Path retained = Files.createDirectory(root.resolve("builtin-model"));
        Path model = retained.resolve(DefaultModelContract.FILE_NAME);
        try (java.io.RandomAccessFile sparse = new java.io.RandomAccessFile(model.toFile(), "rw")) {
            sparse.setLength(DefaultModelContract.BYTE_SIZE);
        }
        assert text(snapshot(dir, false)).contains("Selected model = none selected");
        Files.createFile(retained.resolve(".extraction_complete"));
        assert text(snapshot(dir, false)).contains(builtIn);
        Files.delete(model);
        assert empty.contains("Activity logging = off");
        assert empty.contains("No retained events.");
        assert empty.contains("Transcript text = excluded");
        assert !Files.exists(root.resolve(TranscriptDiagnostics.LOCK_FILE));
        assert text(snapshot(dir, true)).contains("no retained transcripts");

        Files.writeString(root.resolve("active_model"), ModelCatalog.GRANITE_5_FILE);
        Files.writeString(root.resolve("model_threads"), "4\n");
        Files.writeString(root.resolve("model_translate"), "secret");
        Files.writeString(root.resolve("model_languages"), "secret");
        Files.writeString(root.resolve("dictionary"), "secret");
        Files.writeString(root.resolve("recording.wav"), "secret");
        Files.writeString(root.resolve("model_language"), "en-US");
        AutoStopDelay.set(dir, 5000);
        ModelDescriptor granite = ModelCatalog.findByFileName(ModelCatalog.GRANITE_5_FILE);
        Path namedImport = Files.createDirectory(root.resolve("models")).resolve(granite.fileName);
        try (java.io.RandomAccessFile sparse = new java.io.RandomAccessFile(namedImport.toFile(), "rw")) {
            sparse.setLength(granite.byteSize);
        }
        assert text(snapshot(dir, false)).contains("Selected model = custom or unknown");
        VerifiedModelProvenance.markVerified(dir, namedImport.toFile(), granite);
        String settings = text(snapshot(dir, false));
        Files.delete(namedImport);
        assert settings.contains("Language mode = fixed");
        assert settings.contains("Silence threshold (ms) = 5000");
        Files.writeString(root.resolve("model_languages"), "en,de");
        assert text(snapshot(dir, false)).contains("Language mode = multilingual");
        assert settings.contains("Selected model = " + ModelCatalog.findByFileName(ModelCatalog.GRANITE_5_FILE).displayName);
        assert settings.contains("CPU threads = 4\n");
        assert settings.contains("Translation = on");
        assert !settings.contains("secret");

        Files.writeString(root.resolve("active_model"), "/secret/" + ModelCatalog.GRANITE_5_FILE);
        Files.writeString(root.resolve("model_threads"), "4\nsecret");
        String custom = text(snapshot(dir, false));
        assert custom.contains("Selected model = custom or unknown");
        assert custom.contains("CPU threads = other");
        assert !custom.contains("secret");
        Files.writeString(root.resolve("active_model"), "secret".repeat(1000));
        assert text(snapshot(dir, false)).contains("Selected model = unknown");
    }

    private static void consentAndRetention() throws Exception {
        Path root = Files.createTempDirectory("ostt-report-consent-");
        File dir = root.toFile();
        DiagnosticLog.setEnabled(dir, true);
        DiagnosticLog.event(dir, "app_start", "process=app,version_code=42");
        DiagnosticLog.setTroubleshootingEnabled(dir, true);
        DiagnosticLog.troubleshootingEvent(dir, "resource", "process=ime,cpu_ms=77");
        assert DiagnosticLog.awaitIdleForTest(5000);
        String events = text(DiagnosticLog.snapshot(dir));
        assert events.contains(" app_start ") && events.contains(" resource ");

        TranscriptDiagnostics.enable(dir);
        String token = TranscriptDiagnostics.captureToken(dir);
        assert token != null;
        TranscriptDiagnostics.enqueue(dir, token, 1, "/private/test.gguf", "de", 0, 0, 0, 0,
                "Grüße", "Grüße", "Grüße", "Grüße", "Grüße 🌍");
        assert TranscriptDiagnostics.awaitIdleForTest(5000);
        assert DiagnosticReport.hasTranscripts(dir);
        String ordinary = text(snapshot(dir, false));
        assert ordinary.contains("Performance details = on");
        assert ordinary.contains("Text capture = on");
        assert ordinary.endsWith(events);
        assert !ordinary.contains("Grüße") && !ordinary.contains("test.gguf");
        assert !ordinary.contains(token) && !ordinary.contains("JSONL");

        TranscriptDiagnostics.stop(dir);
        DiagnosticLog.setEnabled(dir, false);
        assert DiagnosticReport.hasTranscripts(dir);
        String trace = text(TranscriptDiagnostics.snapshot(dir));
        assert trace.contains("Grüße 🌍");
        byte[] confirmed = snapshot(dir, true);
        assert !text(snapshot(dir, false)).contains("Grüße");
        DiagnosticLog.clear(dir);
        assert text(snapshot(dir, true)).endsWith(trace);
        TranscriptDiagnostics.clear(dir);
        assert !DiagnosticReport.hasTranscripts(dir);
        String saved = text(confirmed);
        assert saved.contains("Performance details = off");
        assert saved.contains("Text capture = off");
        assert saved.contains("Transcript text = included (sensitive)");
        assert saved.endsWith(events + "\nSensitive transcript diagnostics (JSONL)\n" + trace);
        assert !saved.contains(token) && !saved.contains("/private/");
    }

    private static void unavailableTranscriptStore() throws Exception {
        Path root = Files.createTempDirectory("ostt-report-locked-");
        Files.createDirectory(root.resolve(TranscriptDiagnostics.LOCK_FILE));
        Files.writeString(root.resolve(TranscriptDiagnostics.LOG_FILE), "secret\n");
        File dir = root.toFile();
        assert DiagnosticReport.hasTranscripts(dir);
        assert !text(snapshot(dir, false)).contains("secret");
        try {
            snapshot(dir, true);
            throw new AssertionError("An explicitly requested trace must not silently disappear");
        } catch (IOException expected) {
            // The trace lock cannot be opened, but basic exports still work.
        }
    }
}
