package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

public final class TranscriptDiagnosticsTest {
    private static final long TIMEOUT_MS = 5_000L;
    private static final int BOOT = 7;
    private static volatile long elapsed = 9_000_000L;

    public static void main(String[] args) throws Exception {
        TranscriptDiagnostics.configureClock(BOOT, () -> elapsed);
        testDisabledByDefaultAndIndependentOfLegacyMarkers();
        testEnableWriteSnapshotAndNoOrdinaryDiagnosticLog();
        testStopKeepsRetainedLogAndDropsStaleCaptures();
        testClearRevokesDeletesAndDropsStaleCaptures();
        testReEnableFreshTokenClearsPriorLogAndDropsOldToken();
        testExpiryFailsClosedAndKeepsRetainedLog();
        testClockRollbackFailsClosed();
        testMalformedLeasesFailClosed();
        testBootAndElapsedExpiry();
        testPartialAppendRecovery();
        testCrashSidecarCleanup();
        testNewlineControlBidiUnicodeEscapingAndCaps();
        testRotationByCompleteRecordAndSnapshotBound();
        testQueueBoundAndDefensiveHandling();
        System.out.println("All TranscriptDiagnostics tests passed.");
    }

    private static void testDisabledByDefaultAndIndependentOfLegacyMarkers() throws Exception {
        File dir = createTempDir();
        try {
            File nonexistent = new File(dir, "missing");
            check(TranscriptDiagnostics.captureToken(null) == null, "null dir must return null");
            check(TranscriptDiagnostics.captureToken(nonexistent) == null, "missing dir must fast-fail");
            check(!nonexistent.exists(), "captureToken fast-fail must not create directory");
            check(TranscriptDiagnostics.captureToken(dir) == null, "disabled by default");
            check(!new File(dir, TranscriptDiagnostics.LOCK_FILE).exists(),
                    "captureToken without marker must not create lock file");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "empty snapshot when disabled");

            // Create active legacy DiagnosticLog marker files directly (no dependency on DiagnosticLog).
            writeActiveLegacyMarkers(dir);
            check(TranscriptDiagnostics.captureToken(dir) == null,
                    "must remain disabled even when legacy diagnostic markers are active");

            TranscriptDiagnostics.enqueue(dir, "0123456789abcdef0123456789abcdef", 1L,
                    "base.bin", "en", 1, 2, 3, 4, "a", "b", "c", "d", "e");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "no write while disabled");
            check(!new File(dir, TranscriptDiagnostics.LOG_FILE).exists(), "no transcript log created");
            check(!new File(dir, "diagnostic.log").exists(), "no ordinary diagnostic.log created");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testEnableWriteSnapshotAndNoOrdinaryDiagnosticLog() throws Exception {
        File dir = createTempDir();
        try {
            writeActiveLegacyMarkers(dir);
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            check(token != null && token.matches("[0-9a-f]{32}"), "fresh 32-hex token expected");

            TranscriptDiagnostics.enqueue(
                    dir, token, 42L,
                    "/data/user/0/dev.notune.transcribe/files/models/ggml-base.en.bin",
                    "en-US", 3, 2, 1, 50,
                    "raw text", "after corr", "after pref", "after req", "final result");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");

            String text = new String(TranscriptDiagnostics.snapshot(dir), StandardCharsets.UTF_8);
            String[] lines = splitLines(text);
            check(lines.length == 1, "expected 1 line");
            String line = lines[0];
            check(line.contains("\"session\":42"), "session id present");
            check(line.contains("\"model\":\"ggml-base.en.bin\""), "model basename present");
            check(!line.contains("/data/user/0"), "full model path must not be retained");
            check(line.contains("\"lang\":\"en-US\""), "outputLanguage present");
            check(line.contains("\"corrections\":3,\"preferred\":2,\"request_terms\":1,\"vocabulary\":50"),
                    "counts present");
            check(line.contains("\"raw\":\"raw text\""), "raw stage present");
            check(line.contains("\"after_corrections\":\"after corr\""), "after_corrections present");
            check(line.contains("\"after_preferred\":\"after pref\""), "after_preferred present");
            check(line.contains("\"after_request\":\"after req\""), "after_request present");
            check(line.contains("\"result\":\"final result\""), "result present");
            check(!line.contains(token), "consent token must not be written to log");
            check(!new File(dir, "diagnostic.log").exists(), "must never write ordinary diagnostic.log");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testStopKeepsRetainedLogAndDropsStaleCaptures() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            check(token != null, "token active");

            TranscriptDiagnostics.enqueue(dir, token, 1L, "m.bin", "en", 0, 0, 0, 0,
                    "first", "first", "first", "first", "first");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            byte[] beforeStop = TranscriptDiagnostics.snapshot(dir);
            check(beforeStop.length > 0, "record committed before stop");

            TranscriptDiagnostics.stop(dir);
            check(TranscriptDiagnostics.captureToken(dir) == null, "stop revokes lease");
            check(Arrays.equals(beforeStop, TranscriptDiagnostics.snapshot(dir)),
                    "stop preserves retained log and snapshot stays accessible");

            TranscriptDiagnostics.enqueue(dir, token, 2L, "m.bin", "en", 0, 0, 0, 0,
                    "stale_after_stop", "", "", "", "stale_after_stop");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            byte[] afterStale = TranscriptDiagnostics.snapshot(dir);
            check(Arrays.equals(beforeStop, afterStale), "stale capture after stop must drop");
            check(!new File(dir, "diagnostic.log").exists(), "no diagnostic.log write");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testClearRevokesDeletesAndDropsStaleCaptures() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            TranscriptDiagnostics.enqueue(dir, token, 1L, "m.bin", "en", 0, 0, 0, 0,
                    "secret", "secret", "secret", "secret", "secret");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            check(TranscriptDiagnostics.snapshot(dir).length > 0, "log present before clear");

            TranscriptDiagnostics.clear(dir);
            check(TranscriptDiagnostics.captureToken(dir) == null, "clear revokes lease");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "clear deletes retained log");
            check(!new File(dir, TranscriptDiagnostics.LOG_FILE).exists(), "log file deleted");

            TranscriptDiagnostics.enqueue(dir, token, 2L, "m.bin", "en", 0, 0, 0, 0,
                    "after_clear", "", "", "", "after_clear");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "stale capture after clear drops");

            // Burst queued immediately before clear must also leave an empty log.
            TranscriptDiagnostics.enable(dir);
            String burstToken = TranscriptDiagnostics.captureToken(dir);
            for (int i = 0; i < 16; i++) {
                TranscriptDiagnostics.enqueue(dir, burstToken, i, "m.bin", "en", 0, 0, 0, 0,
                        "burst_" + i, "", "", "", "burst_" + i);
            }
            TranscriptDiagnostics.clear(dir);
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle after burst clear");
            check(TranscriptDiagnostics.captureToken(dir) == null, "burst lease revoked");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "no queued record survives clear");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testReEnableFreshTokenClearsPriorLogAndDropsOldToken() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token1 = TranscriptDiagnostics.captureToken(dir);
            TranscriptDiagnostics.enqueue(dir, token1, 1L, "m.bin", "en", 0, 0, 0, 0,
                    "gen_one", "", "", "", "gen_one");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            check(new String(TranscriptDiagnostics.snapshot(dir), StandardCharsets.UTF_8).contains("gen_one"),
                    "gen_one written");

            TranscriptDiagnostics.enable(dir);
            String token2 = TranscriptDiagnostics.captureToken(dir);
            check(token2 != null && !token1.equals(token2), "re-enable must issue a fresh token");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "re-enable must clear prior log");

            // Lease file exists with token2, so stale token1 reaches worker and must drop under lock.
            TranscriptDiagnostics.enqueue(dir, token1, 2L, "m.bin", "en", 0, 0, 0, 0,
                    "stale_gen_one", "", "", "", "stale_gen_one");
            TranscriptDiagnostics.enqueue(dir, token2, 3L, "m.bin", "en", 0, 0, 0, 0,
                    "fresh_gen_two", "", "", "", "fresh_gen_two");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");

            String text = new String(TranscriptDiagnostics.snapshot(dir), StandardCharsets.UTF_8);
            check(!text.contains("gen_one"), "prior log and stale token1 must not appear");
            check(text.contains("fresh_gen_two"), "fresh token2 record must commit");
            check(splitLines(text).length == 1, "only fresh token2 record retained");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testExpiryFailsClosedAndKeepsRetainedLog() throws Exception {
        long oneHour = TranscriptDiagnostics.LEASE_DURATION_MS;
        check(TranscriptDiagnostics.validLease(1_000L, 1_000L + oneHour, 1_000L), "valid at start");
        check(TranscriptDiagnostics.validLease(1_000L, 1_000L + oneHour, 1_000L + oneHour - 1L),
                "valid 1ms before expiry");
        check(!TranscriptDiagnostics.validLease(1_000L, 1_000L + oneHour, 1_000L + oneHour),
                "invalid at exact expiry");
        check(!TranscriptDiagnostics.validLease(1_000L, Long.MAX_VALUE, 2_000L), "forever rejected");
        check(!TranscriptDiagnostics.validLease(1_000L, 1_000L + 24L * oneHour, 2_000L), "24h rejected");
        check(!TranscriptDiagnostics.validLease(1_000L, 1_000L + 60_000L, 2_000L), "non-1h rejected");
        check(!TranscriptDiagnostics.validLease(0L, oneHour, 100L), "zero start rejected");

        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            TranscriptDiagnostics.enqueue(dir, token, 1L, "m.bin", "en", 0, 0, 0, 0,
                    "before_expiry", "", "", "", "before_expiry");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");

            long now = elapsed;
            File lease = new File(dir, TranscriptDiagnostics.LEASE_FILE);
            byte[] expired = TranscriptDiagnostics.encodeLease(BOOT,
                    now - oneHour - 5_000L, now - 5_000L, hexToBytes(token));
            Files.write(lease.toPath(), expired);

            TranscriptDiagnostics.enqueue(dir, token, 2L, "m.bin", "en", 0, 0, 0, 0,
                    "after_expiry", "", "", "", "after_expiry");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            check(!lease.exists(), "worker must revoke expired lease");

            String text = new String(TranscriptDiagnostics.snapshot(dir), StandardCharsets.UTF_8);
            check(text.contains("before_expiry"), "retained log still readable after expiry");
            check(!text.contains("after_expiry"), "expired capture must not commit");

            Files.write(lease.toPath(), expired);
            check(TranscriptDiagnostics.captureToken(dir) == null, "captureToken fails closed when expired");
            check(!lease.exists(), "captureToken revokes expired lease");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testClockRollbackFailsClosed() throws Exception {
        long oneHour = TranscriptDiagnostics.LEASE_DURATION_MS;
        check(!TranscriptDiagnostics.validLease(10_000L, 10_000L + oneHour, 9_999L),
                "clock rollback must fail closed");

        File dir = createTempDir();
        try {
            byte[] tokBytes = hexToBytes("112233445566778899aabbccddeeff00");
            String token = "112233445566778899aabbccddeeff00";
            long futureStart = elapsed + 60_000L;
            byte[] futureLease = TranscriptDiagnostics.encodeLease(BOOT, futureStart, futureStart + oneHour, tokBytes);
            File lease = new File(dir, TranscriptDiagnostics.LEASE_FILE);

            Files.write(lease.toPath(), futureLease);
            TranscriptDiagnostics.enqueue(dir, token, 1L, "m.bin", "en", 0, 0, 0, 0,
                    "clock_rollback", "", "", "", "clock_rollback");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
            check(TranscriptDiagnostics.snapshot(dir).length == 0, "clock rollback blocks commit");
            check(!lease.exists(), "worker revokes clock-reversed lease");

            Files.write(lease.toPath(), futureLease);
            check(TranscriptDiagnostics.captureToken(dir) == null, "captureToken rejects clock rollback");
            check(!lease.exists(), "captureToken revokes clock-reversed lease");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testMalformedLeasesFailClosed() throws Exception {
        File dir = createTempDir();
        try {
            long now = elapsed;
            long oneHour = TranscriptDiagnostics.LEASE_DURATION_MS;
            byte[] validTok = hexToBytes("abcdef0123456789abcdef0123456789");
            byte[] validLease = TranscriptDiagnostics.encodeLease(BOOT, now, now + oneHour, validTok);
            byte[] badMagic = Arrays.copyOf(validLease, validLease.length);
            badMagic[0] = 'X';
            byte[] extraByte = Arrays.copyOf(validLease, validLease.length + 1);

            byte[][] malformed = new byte[][] {
                    new byte[0],
                    ByteBuffer.allocate(16).putLong(now).putLong(now + oneHour).array(),
                    Arrays.copyOf(validLease, validLease.length - 1),
                    extraByte,
                    badMagic,
                    TranscriptDiagnostics.encodeLease(BOOT, now, now + 24L * oneHour, validTok),
                    TranscriptDiagnostics.encodeLease(BOOT, now, Long.MAX_VALUE, validTok),
                    TranscriptDiagnostics.encodeLease(BOOT, now, now - 1_000L, validTok),
                    TranscriptDiagnostics.encodeLease(BOOT, 0L, oneHour, validTok),
                    TranscriptDiagnostics.encodeLease(BOOT, now, now + oneHour, new byte[16])
            };

            File lease = new File(dir, TranscriptDiagnostics.LEASE_FILE);
            for (int i = 0; i < malformed.length; i++) {
                Files.write(lease.toPath(), malformed[i]);
                check(TranscriptDiagnostics.captureToken(dir) == null, "malformed case " + i + " fails closed");
                check(!lease.exists(), "malformed case " + i + " revoked");

                Files.write(lease.toPath(), malformed[i]);
                TranscriptDiagnostics.enqueue(dir, "abcdef0123456789abcdef0123456789", i,
                        "m.bin", "en", 0, 0, 0, 0, "bad_" + i, "", "", "", "bad_" + i);
                check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");
                check(TranscriptDiagnostics.snapshot(dir).length == 0, "malformed case " + i + " never writes");
                check(!lease.exists(), "worker revokes malformed case " + i);
            }
        } finally {
            deleteTree(dir);
        }
    }

    private static void testBootAndElapsedExpiry() throws Exception {
        File dir = createTempDir();
        long start = elapsed;
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            check(token != null, "boot-scoped consent");
            elapsed = start + TranscriptDiagnostics.LEASE_DURATION_MS - 1;
            check(token.equals(TranscriptDiagnostics.captureToken(dir)), "one millisecond before expiry");
            elapsed++;
            check(TranscriptDiagnostics.captureToken(dir) == null, "elapsed deadline");
            elapsed = start;
            check(TranscriptDiagnostics.captureToken(dir) == null, "expired lease does not resurrect");
            TranscriptDiagnostics.enable(dir);
            TranscriptDiagnostics.configureClock(BOOT + 1, () -> elapsed);
            check(TranscriptDiagnostics.captureToken(dir) == null, "reboot revokes even with same uptime");
            TranscriptDiagnostics.configureClock(-1, () -> elapsed);
            check(TranscriptDiagnostics.captureToken(dir) == null, "missing boot identity fails closed");
        } finally {
            elapsed = start;
            TranscriptDiagnostics.configureClock(BOOT, () -> elapsed);
            deleteTree(dir);
        }
    }

    private static void testPartialAppendRecovery() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            TranscriptDiagnostics.enqueue(dir, token, 1L, "m.bin", "en", 0, 0, 0, 0,
                    "first", "", "", "", "first");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "first write");
            byte[] before = TranscriptDiagnostics.snapshot(dir);
            Files.write(new File(dir, TranscriptDiagnostics.LOG_FILE).toPath(),
                    "{partial".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
            check(Arrays.equals(before, TranscriptDiagnostics.snapshot(dir)), "snapshot excludes torn record");
            TranscriptDiagnostics.enqueue(dir, token, 2L, "m.bin", "en", 0, 0, 0, 0,
                    "second", "", "", "", "second");
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "second write");
            String text = new String(TranscriptDiagnostics.snapshot(dir), StandardCharsets.UTF_8);
            check(text.contains("first") && text.contains("second") && !text.contains("partial"),
                    "append preserves both full records and removes torn tail");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testCrashSidecarCleanup() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            File abandoned = new File(dir, TranscriptDiagnostics.LOG_FILE + ".tmp");
            byte[] old = "prior sensitive fixture".getBytes(StandardCharsets.UTF_8);
            Files.write(abandoned.toPath(), old);
            TranscriptDiagnostics.enable(dir);
            check(!abandoned.exists(), "new consent deletes previous rotation sidecar");
            Files.write(abandoned.toPath(), old);
            TranscriptDiagnostics.stop(dir);
            check(!abandoned.exists(), "stop discards uncommitted sidecar");
            Files.write(abandoned.toPath(), old);
            check(TranscriptDiagnostics.snapshot(dir).length == 0 && !abandoned.exists(),
                    "snapshot discards uncommitted sidecar");
            Files.write(abandoned.toPath(), old);
            TranscriptDiagnostics.clear(dir);
            check(!abandoned.exists(), "clear removes sidecar");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testNewlineControlBidiUnicodeEscapingAndCaps() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);

            String trickyRaw = "l1\nl2\r\n\t\"q\"\\s\u0000\u001b[31m\u007f\u0085\u009b"
                    + "\u2028\u2029\u202eRLO\u2066LRI\u2069PDI\u200eLRM\u200fRLM\u061cALM";
            String unicode = "café 日本語 Привет مرحبا 🚀😀";
            String longAscii = "a".repeat(6000);
            String longEmoji = "🚀".repeat(1500);
            String longCjk = "あ".repeat(1500);

            TranscriptDiagnostics.enqueue(
                    dir, token, 10L,
                    "C:\\private\\models\\" + "m".repeat(200) + ".bin",
                    "en-US\n\t\u202e" + "x".repeat(60),
                    1, 2, 3, 4,
                    trickyRaw, unicode, longAscii, longEmoji, longCjk);

            // Edge-of-cap escape safety and unpaired UTF-16 surrogate handling.
            TranscriptDiagnostics.enqueue(
                    dir, token, 11L,
                    "/trailing/slash/",
                    null,
                    0, 0, 0, 0,
                    "a".repeat(4095) + "\n",
                    "a".repeat(4092) + "\u202e",
                    "ok\uD800end",
                    "ok\uDC00end",
                    null);
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "worker idle");

            byte[] rawBytes = TranscriptDiagnostics.snapshot(dir);
            String text = new String(rawBytes, StandardCharsets.UTF_8);
            String[] lines = splitLines(text);
            check(lines.length == 2, "strictly 2 single-line records expected");

            for (String line : lines) {
                assertNoDangerousUnescapedChars(line);
            }

            String line0 = lines[0];
            String modelVal = extractRawJsonStringField(line0, "model");
            String langVal = extractRawJsonStringField(line0, "lang");
            String rawVal = extractRawJsonStringField(line0, "raw");
            String corrVal = extractRawJsonStringField(line0, "after_corrections");
            String prefVal = extractRawJsonStringField(line0, "after_preferred");
            String reqVal = extractRawJsonStringField(line0, "after_request");
            String resVal = extractRawJsonStringField(line0, "result");

            check(!modelVal.contains("private") && !modelVal.contains("\\"), "Windows model path stripped");
            check(utf8Len(modelVal) <= TranscriptDiagnostics.MAX_MODEL_UTF8_BYTES, "model capped");
            check(utf8Len(langVal) <= TranscriptDiagnostics.MAX_LANG_UTF8_BYTES, "lang capped");
            check(rawVal.contains("\\n") && rawVal.contains("\\r") && rawVal.contains("\\t"),
                    "newline/cr/tab escaped");
            check(rawVal.contains("\\\"q\\\"\\\\s"), "quote and backslash escaped");
            check(rawVal.contains("\\u0000") && rawVal.contains("\\u001b") && rawVal.contains("\\u007f"),
                    "ASCII controls escaped");
            check(rawVal.contains("\\u0085") && rawVal.contains("\\u009b"), "C1 controls escaped");
            check(rawVal.contains("\\u2028") && rawVal.contains("\\u2029"), "Unicode separators escaped");
            check(rawVal.contains("\\u202e") && rawVal.contains("\\u2066") && rawVal.contains("\\u2069")
                    && rawVal.contains("\\u200e") && rawVal.contains("\\u200f") && rawVal.contains("\\u061c"),
                    "bidi controls escaped");
            check(corrVal.equals(unicode), "readable multi-script Unicode preserved");
            check(utf8Len(prefVal) == TranscriptDiagnostics.MAX_FIELD_UTF8_BYTES, "ASCII capped at 4096B");
            check(utf8Len(reqVal) == TranscriptDiagnostics.MAX_FIELD_UTF8_BYTES
                    && reqVal.codePointCount(0, reqVal.length()) == 1024,
                    "4-byte emoji capped cleanly at 1024 complete code points (4096B)");
            check(utf8Len(resVal) == 4095 && resVal.length() == 1365,
                    "3-byte CJK capped cleanly at 1365 complete chars (4095B)");

            String line1 = lines[1];
            check(extractRawJsonStringField(line1, "model").equals("slash"), "trailing slash basename");
            check(extractRawJsonStringField(line1, "raw").length() == 4095,
                    "no dangling backslash at 4096B boundary");
            check(extractRawJsonStringField(line1, "after_corrections").length() == 4092,
                    "no partial \\u escape at 4096B boundary");
            check(extractRawJsonStringField(line1, "after_preferred").equals("ok\uFFFDend"),
                    "lone high surrogate replaced with U+FFFD");
            check(extractRawJsonStringField(line1, "after_request").equals("ok\uFFFDend"),
                    "lone low surrogate replaced with U+FFFD");
            check(extractRawJsonStringField(line1, "result").isEmpty(), "null stage encoded cleanly");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testRotationByCompleteRecordAndSnapshotBound() throws Exception {
        File dir = createTempDir();
        try {
            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            String pad = "p".repeat(3800);

            int total = 100;
            for (int i = 0; i < total; i++) {
                TranscriptDiagnostics.enqueue(dir, token, i, "model.bin", "en", 0, 0, 0, 0,
                        "rec_" + i + "_" + pad, "", "", "", "end_" + i);
                if ((i + 1) % 8 == 0) {
                    check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "batch flush");
                }
            }
            check(TranscriptDiagnostics.awaitIdleForTest(TIMEOUT_MS), "final flush");

            byte[] snap = TranscriptDiagnostics.snapshot(dir);
            check(snap.length > 0 && snap.length <= TranscriptDiagnostics.MAX_BYTES,
                    "rotated log must stay within 256 KiB, got " + snap.length);
            check(snap[snap.length - 1] == '\n', "snapshot ends with newline");

            String text = new String(snap, StandardCharsets.UTF_8);
            String[] lines = splitLines(text);
            check(lines.length > 10 && lines.length < total, "oldest records evicted, recent retained");
            check(!text.contains("\"session\":0,"), "oldest session 0 rotated out");
            check(lines[lines.length - 1].contains("\"session\":" + (total - 1) + ","),
                    "newest session retained at tail");

            long expectedSession = -1;
            for (String line : lines) {
                check(line.startsWith("{\"ts\":") && line.endsWith("}"),
                        "every retained record must be complete JSONL");
                long session = extractSessionId(line);
                if (expectedSession >= 0) {
                    check(session == expectedSession, "retained sessions must be contiguous");
                }
                expectedSession = session + 1;
            }
            check(expectedSession == total, "tail ends at last session");

            // Defensive snapshot cap even if an oversized file exists on disk.
            StringBuilder oversized = new StringBuilder();
            for (int i = 0; i < 4000; i++) {
                oversized.append("{\"ts\":1,\"session\":").append(i).append(",\"payload\":\"")
                        .append("z".repeat(80)).append("\"}\n");
            }
            Files.write(new File(dir, TranscriptDiagnostics.LOG_FILE).toPath(),
                    oversized.toString().getBytes(StandardCharsets.UTF_8));
            byte[] bounded = TranscriptDiagnostics.snapshot(dir);
            check(bounded.length > 0 && bounded.length <= TranscriptDiagnostics.MAX_BYTES,
                    "snapshot bounded to 256 KiB even for oversized file");
            String[] boundedLines = splitLines(new String(bounded, StandardCharsets.UTF_8));
            check(boundedLines[0].startsWith("{\"ts\":") && boundedLines[0].endsWith("}"),
                    "bounded snapshot starts on complete record boundary");
            check(!new File(dir, "diagnostic.log").exists(), "never writes diagnostic.log");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testQueueBoundAndDefensiveHandling() throws Exception {
        File dir = createTempDir();
        try {
            check(TranscriptDiagnostics.QUEUE_CAPACITY > 0 && TranscriptDiagnostics.QUEUE_CAPACITY <= 32,
                    "queue bound at most 32 records");
            // Invalid args must never throw.
            TranscriptDiagnostics.enqueue(null, null, 0L, null, null, 0, 0, 0, 0, null, null, null, null, null);
            TranscriptDiagnostics.enqueue(dir, "not-hex!", 0L, null, null, 0, 0, 0, 0, null, null, null, null, null);

            TranscriptDiagnostics.enable(dir);
            String token = TranscriptDiagnostics.captureToken(dir);
            String huge = "h".repeat(50_000);
            for (int i = 0; i < 128; i++) {
                TranscriptDiagnostics.enqueue(dir, token, i, "m.bin", "en", 0, 0, 0, 0,
                        huge, huge, huge, huge, huge);
            }
            check(TranscriptDiagnostics.awaitIdleForTest(10_000L), "worker finishes nonblocking burst");
            byte[] snap = TranscriptDiagnostics.snapshot(dir);
            check(snap.length > 0 && snap.length <= TranscriptDiagnostics.MAX_BYTES, "burst stays bounded");
            for (String line : splitLines(new String(snap, StandardCharsets.UTF_8))) {
                check(line.startsWith("{\"ts\":") && line.endsWith("}"), "complete record after burst");
            }
            check(!new File(dir, "diagnostic.log").exists(), "never writes diagnostic.log");
        } finally {
            deleteTree(dir);
        }
    }

    private static void writeActiveLegacyMarkers(File dir) throws IOException {
        Files.write(new File(dir, "diagnostic_logging").toPath(), new byte[0]);
        long now = elapsed;
        byte[] legacyLease = ByteBuffer.allocate(16)
                .putLong(now)
                .putLong(now + TranscriptDiagnostics.LEASE_DURATION_MS)
                .array();
        Files.write(new File(dir, "diagnostic_troubleshooting").toPath(), legacyLease);
    }

    private static void assertNoDangerousUnescapedChars(String line) {
        for (int i = 0; i < line.length(); ) {
            int cp = line.codePointAt(i);
            i += Character.charCount(cp);
            check(cp >= 0x20 && cp != 0x7F, "unescaped ASCII control U+" + Integer.toHexString(cp));
            check(!(cp >= 0x80 && cp <= 0x9F), "unescaped C1 control U+" + Integer.toHexString(cp));
            check(cp != 0x2028 && cp != 0x2029, "unescaped line/para separator");
            int type = Character.getType(cp);
            check(type != Character.CONTROL && type != Character.FORMAT,
                    "unescaped control/format/bidi char U+" + Integer.toHexString(cp));
        }
    }

    private static String extractRawJsonStringField(String json, String key) {
        String prefix = "\"" + key + "\":\"";
        int start = json.indexOf(prefix);
        check(start >= 0, "missing JSON field: " + key);
        int from = start + prefix.length();
        boolean escaped = false;
        for (int i = from; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return json.substring(from, i);
            }
        }
        throw new AssertionError("unterminated JSON string field: " + key);
    }

    private static long extractSessionId(String json) {
        String prefix = "\"session\":";
        int start = json.indexOf(prefix);
        check(start >= 0, "missing session field");
        int from = start + prefix.length();
        int end = json.indexOf(',', from);
        check(end > from, "malformed session field");
        return Long.parseLong(json.substring(from, end));
    }

    private static String[] splitLines(String text) {
        check(!text.isEmpty() && text.endsWith("\n"), "log must end with trailing LF");
        return text.substring(0, text.length() - 1).split("\n", -1);
    }

    private static int utf8Len(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static File createTempDir() throws IOException {
        return Files.createTempDirectory("transcript-diagnostics-test-").toFile();
    }

    private static void deleteTree(File root) {
        if (root == null || !root.exists()) return;
        File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        root.delete();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
