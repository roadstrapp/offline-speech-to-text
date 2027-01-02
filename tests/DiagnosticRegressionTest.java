package dev.notune.transcribe;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;

/** Regressions for consent, delayed writers, record validation and bounded retention. */
public final class DiagnosticRegressionTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("clear-child")) {
            DiagnosticLog.clear(Path.of(args[1]).toFile());
            return;
        }
        if (args.length == 0 || args[0].equals("lease")) dayLease();
        if (args.length == 0 || args[0].equals("timestamp")) eventTimestamp();
        if (args.length == 0 || args[0].equals("retention")) retention();
        if (args.length == 0 || args[0].equals("caller_timing")) callerTiming();
        if (args.length == 0 || args[0].equals("transcription_timing")) transcriptionTiming();
        if (args.length == 0 || args[0].equals("clear")) delayedWrites();
        if (args.length == 0 || args[0].equals("sessions")) sessionDetails();
        if (args.length == 0 || args[0].equals("privacy")) recordValidation();
        System.out.println("Diagnostic regression tests passed");
    }

    private static void dayLease() {
        long start = 1_000_000L;
        long hour = 60 * 60 * 1000L;
        long end = start + 24 * hour;
        assert DiagnosticLog.validTroubleshootingLease(start, end, start + hour + 1)
                : "Explicit day consent must remain valid after one hour";
        assert !DiagnosticLog.validTroubleshootingLease(start, end, end);
        assert !DiagnosticLog.validTroubleshootingLease(start, end, start - 1);
        assert DiagnosticLog.validTroubleshootingLease(start, Long.MAX_VALUE, start + 48 * hour);
        assert !DiagnosticLog.validTroubleshootingLease(start, Long.MAX_VALUE, start - 1);
        assert !DiagnosticLog.validTroubleshootingLease(start, start + 2 * hour, start + hour);

    }

    private static ReentrantLock writerLock() throws Exception {
        var field = DiagnosticLog.class.getDeclaredField("PROCESS_LOCK");
        field.setAccessible(true);
        return (ReentrantLock) field.get(null);
    }

    private static void delayedWrites() throws Exception {
        Path root = Files.createTempDirectory("ostt-clear-");
        // Upgrade from the original empty marker. The app clears while the
        // keyboard has queued events and has not acquired its file lock yet.
        Files.createFile(root.resolve("diagnostic_logging"));
        DiagnosticLog.setTroubleshootingEnabled(root.toFile(), true);
        ReentrantLock lock = writerLock();
        lock.lock();
        try {
            DiagnosticLog.event(root.toFile(), "timing", "elapsed_ms=1");
            DiagnosticLog.troubleshootingEvent(root.toFile(), "session", "session_id=2");
            String javaPath = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            Process clear = new ProcessBuilder(javaPath, "-cp", System.getProperty("java.class.path"),
                    DiagnosticRegressionTest.class.getName(), "clear-child", root.toString()).inheritIO().start();
            assert clear.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && clear.exitValue() == 0;
            assert DiagnosticLog.isTroubleshootingEnabled(root.toFile());
        } finally {
            lock.unlock();
        }
        assert DiagnosticLog.awaitIdleForTest(5000);
        assert DiagnosticLog.snapshot(root.toFile()).length == 0 : "Clear must invalidate pending writes";
        lock.lock();
        try {
            DiagnosticLog.event(root.toFile(), "timing", "elapsed_ms=3");
            DiagnosticLog.setEnabled(root.toFile(), false);
            DiagnosticLog.setEnabled(root.toFile(), true);
            DiagnosticLog.event(root.toFile(), "timing", "elapsed_ms=4");
        } finally {
            lock.unlock();
        }
        String result = new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8);
        assert result.matches("[0-9]+ timing elapsed_ms=4\n")
                : "An immediate snapshot should contain only the new recording period";
    }

    private static void sessionDetails() throws Exception {
        Path root = Files.createTempDirectory("ostt-session-");
        DiagnosticLog.setEnabled(root.toFile(), true);
        DiagnosticLog.setTroubleshootingEnabled(root.toFile(), true);
        String prefix = "process=service,session_id=999999999999,route=";
        String file = prefix + "file,version_code=86,phase=capture,reason=start,elapsed_ms=0";
        String replaced = prefix + "microphone,version_code=86,phase=delivery,reason=replaced,elapsed_ms=57";
        String pipeline = prefix + "caller_audio,version_code=2147483647,prepare_ms=999999999999"
                + ",decode_ms=999999999999,postprocess_ms=999999999999,stop_wait_ms=999999999999"
                + ",prepared_windows=2147483647,model_family=moonshine,model_warm=1";
        DiagnosticLog.troubleshootingEvent(root.toFile(), "session", file);
        DiagnosticLog.troubleshootingEvent(root.toFile(), "session", replaced);
        DiagnosticLog.troubleshootingEvent(root.toFile(), "pipeline", pipeline);
        String cohere = pipeline.replace("moonshine", "cohere");
        DiagnosticLog.troubleshootingEvent(root.toFile(), "pipeline", cohere);
        DiagnosticLog.troubleshootingEvent(root.toFile(), "pipeline", pipeline.replace("moonshine", "private_name"));
        assert DiagnosticLog.awaitIdleForTest(5000);
        String records = new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8);
        assert records.contains(" session " + file + "\n") : "File recognition must have session events";
        assert records.contains(" session " + replaced + "\n") : "Replacement must end the previous session";
        assert records.contains(" pipeline " + cohere + "\n") : "Cohere timing must survive export";
        assert !records.contains("private_name") : "Reject arbitrary model names";
        assert records.contains(" pipeline " + pipeline + "\n") : "Full pipeline metrics must fit";
    }

    private static void recordValidation() throws Exception {
        Path root = Files.createTempDirectory("ostt-records-");
        DiagnosticLog.setEnabled(root.toFile(), true);
        DiagnosticLog.event(root.toFile(), "error_code", "code=E_PRIVATE_TEXT");
        DiagnosticLog.event(root.toFile(), "session", "process=ime,session_id=1");
        DiagnosticLog.event(root.toFile(), "timing", "process=ime,session_id=1");
        assert DiagnosticLog.awaitIdleForTest(5000);
        assert !Files.exists(root.resolve("diagnostic.log")) : "Reject arbitrary codes and detailed metadata";
        String valid = "1000 timing elapsed_ms=25\n";
        Files.writeString(root.resolve("diagnostic.log"), "private timing elapsed_ms=2\n"
                + "1000 private process=app\n1001 timing transcript=secret\n"
                + valid + "1002 error_code code=E_PRIVATE_TEXT\n1003 timing elapsed_ms=1");
        assert new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8).equals(valid)
                : "Only complete, allowlisted records may leave the private log";
        for (boolean compact : new boolean[] {false, true}) {
            if (compact) {
                Files.writeString(root.resolve("diagnostic.log"), "x".repeat((int) DiagnosticLog.BASIC_MAX_BYTES)
                        + "\n" + valid + "1003 timing elapsed_ms=1");
            }
            DiagnosticLog.event(root.toFile(), "app_start", "process=app,version_code=86");
            String recovered = new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8);
            assert recovered.startsWith(valid) && recovered.lines().count() == 2
                    && recovered.endsWith(" app_start process=app,version_code=86\n")
                    : "A partial tail must not swallow the next event";
        }
    }

    private static void eventTimestamp() throws Exception {
        Path root = Files.createTempDirectory("ostt-event-time-");
        DiagnosticLog.setEnabled(root.toFile(), true);
        ReentrantLock writerLock = writerLock();
        long before, released;
        writerLock.lock();
        try {
            before = System.currentTimeMillis();
            DiagnosticLog.event(root.toFile(), "timing", "elapsed_ms=777123");
            // Hold the actual writer lock: recording time must precede this delay.
            Thread.sleep(150);
            released = System.currentTimeMillis();
        } finally {
            writerLock.unlock();
        }
        assert DiagnosticLog.awaitIdleForTest(5000);
        String line = new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8);
        long recorded = Long.parseLong(line.substring(0, line.indexOf(' ')));
        assert recorded >= before && recorded < released
                : "Timestamp must describe the event, not delayed disk IO";
    }

    private static void callerTiming() throws Exception {
        Path root = Files.createTempDirectory("ostt-caller-timing-");
        DiagnosticLog.setEnabled(root.toFile(), true);
        // Worst case: every stage present with the widest accepted value.
        String detail = "process=service,route=caller_audio,first_input_ms=999999999999"
                + ",input_ms=999999999999,warmup_ms=999999999999,gate_wait_ms=999999999999"
                + ",decode_ms=999999999999,stop_wait_ms=999999999999";
        DiagnosticLog.event(root.toFile(), "timing", detail);
        assert DiagnosticLog.awaitIdleForTest(5000);
        assert new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8)
                .endsWith(" timing " + detail + "\n")
                : "Caller audio stage timing must pass the diagnostic allowlist";
    }

    private static void transcriptionTiming() throws Exception {
        Path root = Files.createTempDirectory("ostt-transcription-timing-");
        DiagnosticLog.transcriptionTiming(root.toFile(), "app", 42, 13, 2);
        assert DiagnosticLog.snapshot(root.toFile()).length == 0 : "Timing requires basic opt-in";

        DiagnosticLog.setEnabled(root.toFile(), true);
        DiagnosticLog.transcriptionTiming(root.toFile(), "app", 42, 13, 2);
        DiagnosticLog.transcriptionTiming(root.toFile(), "ime", -1, 23, 3);
        DiagnosticLog.transcriptionTiming(root.toFile(), "service", 27, -1, -2);
        String records = new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8);
        assert records.lines().count() == 3;
        assert records.contains(" timing process=app,audio_ms=42,duration_ms=13,cpu_threads=2\n");
        assert records.contains(" timing process=ime,audio_ms=0,duration_ms=23,cpu_threads=3\n");
        assert records.contains(" timing process=service,audio_ms=27,duration_ms=0,cpu_threads=0\n");
    }

    private static void retention() throws Exception {
        Path root = Files.createTempDirectory("ostt-log-bound-");
        DiagnosticLog.setEnabled(root.toFile(), true);
        DiagnosticLog.setTroubleshootingEnabled(root.toFile(), true, DiagnosticLog.TROUBLESHOOTING_DAY_MS);
        String oldLine = "1000 timing elapsed_ms=1\n";
        String old = oldLine.repeat((int) (DiagnosticLog.MAX_BYTES / oldLine.length()));
        Files.writeString(root.resolve("diagnostic.log"), old, StandardCharsets.UTF_8);
        DiagnosticLog.event(root.toFile(), "callback_delivery", "process=service,reason=callback_failed");
        assert DiagnosticLog.awaitIdleForTest(5000);
        byte[] snapshot = DiagnosticLog.snapshot(root.toFile());
        String retained = new String(snapshot, StandardCharsets.UTF_8);
        assert snapshot.length < old.length() && snapshot.length <= DiagnosticLog.MAX_BYTES;
        assert retained.startsWith(oldLine) && retained.endsWith("reason=callback_failed\n");
        for (String line : retained.split("\n")) {
            assert line.matches("[0-9]+ (timing elapsed_ms=1|callback_delivery process=service,reason=callback_failed)")
                    : "Compaction must retain only whole records";
        }
        DiagnosticLog.event(root.toFile(), "callback_delivery", "process=service,reason=secret");
        assert DiagnosticLog.awaitIdleForTest(5000);
        assert new String(DiagnosticLog.snapshot(root.toFile()), StandardCharsets.UTF_8).equals(retained);
        DiagnosticLog.setTroubleshootingEnabled(root.toFile(), false);
        DiagnosticLog.event(root.toFile(), "timing", "elapsed_ms=2");
        assert DiagnosticLog.awaitIdleForTest(5000);
        byte[] basic = DiagnosticLog.snapshot(root.toFile());
        assert basic.length <= DiagnosticLog.BASIC_MAX_BYTES
                : "Basic writes must restore the original smaller retention after consent ends";
        assert new String(basic, StandardCharsets.UTF_8).endsWith("timing elapsed_ms=2\n");
    }
}
