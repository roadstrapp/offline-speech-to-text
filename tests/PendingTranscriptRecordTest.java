package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

public final class PendingTranscriptRecordTest {
    public static void main(String[] args) throws Exception {
        exactUnicodeTextRoundTrips();
        legacyResultCanBeRecoveredAndCleared();
        checksumRejectsTampering();
        emptyTextIsRejected();
        emergencyBufferNeverOverwritesUnrecoveredText();
        fileStoreNeverOverwritesAndCanClear();
        lateInsertionCleanupPreservesNewRecord();
        staleRecoveryActionPreservesNewRecordWithIdenticalText();
        damagedRecordIsReplacedByExactText();
        emergencyAndDiskActionsClearOnlyTheirOwnCopy();
        concurrentStagingKeepsExactlyOneCompleteResult();
    }

    private static void legacyResultCanBeRecoveredAndCleared() throws Exception {
        File directory = Files.createTempDirectory("ostt-legacy-record").toFile();
        // Version 1 record from the 0.44 codec, with timestamp 42.
        byte[] legacy = Base64.getDecoder().decode(
                "T1NUUgAAAAEAAAAAAAAAKgAAABNleGlzdGluZyB0cmFuc2NyaXB04zzsdiaZ9DFY5Y4e9D/3AoBKVdXWNSxIcv8vHjUpeLE=");
        Files.write(PendingTranscriptFiles.recordFileForTest(directory).toPath(), legacy);
        assertEquals(42L, PendingTranscriptRecord.decode(legacy).savedAtMillis,
                "a previously stored result keeps its timestamp after upgrading");
        assertEquals(null, PendingTranscriptFiles.saveIfEmpty(directory, "new result"),
                "upgrading does not let a valid legacy result be overwritten");
        PendingTranscriptRecovery displayed = PendingTranscriptRecovery.read(directory);
        assertEquals("existing transcript", displayed.text, "the upgraded recovery reads legacy text");
        assertEquals(PendingTranscriptFiles.ClearResult.CLEARED, displayed.clear(directory),
                "the upgraded recovery can explicitly clear a known legacy result");
    }

    private static void exactUnicodeTextRoundTrips() throws Exception {
        String original = "First line\nZażółć 👩‍💻\n  trailing spaces  ";
        long savedAt = 1_726_000_123_456L;
        PendingTranscriptRecord.Entry decoded = PendingTranscriptRecord.decode(
                PendingTranscriptRecord.encode(original, savedAt));
        assertEquals(original, decoded.text, "recovery keeps every recognized character");
        assertEquals(savedAt, decoded.savedAtMillis, "recovery keeps its timestamp");
    }

    private static void checksumRejectsTampering() throws Exception {
        byte[] encoded = PendingTranscriptRecord.encode("do not lose this", 42L);
        byte[] tampered = Arrays.copyOf(encoded, encoded.length);
        tampered[tampered.length - 1] ^= 1;
        assertThrows(() -> PendingTranscriptRecord.decode(tampered),
                "a damaged record must not be presented as exact text");
    }

    private static void emptyTextIsRejected() {
        assertThrows(() -> PendingTranscriptRecord.encode("  \n", 42L),
                "blank recognition results are not recovery records");
    }

    private static void emergencyBufferNeverOverwritesUnrecoveredText() {
        EmergencyTranscriptBuffer.putIfEmpty("first");
        EmergencyTranscriptBuffer.putIfEmpty("second");
        EmergencyTranscriptBuffer.Record first = EmergencyTranscriptBuffer.peek();
        assertEquals("first", first.text,
                "a later failure cannot overwrite an unrecovered result");
        EmergencyTranscriptBuffer.clear(first);
        EmergencyTranscriptBuffer.putIfEmpty("first");
        assertEquals(PendingTranscriptFiles.ClearResult.CHANGED, EmergencyTranscriptBuffer.clear(first),
                "the same text from a new recovery must also survive a stale action");
        assertEquals("first", EmergencyTranscriptBuffer.peek().text, "new emergency text survived");
        EmergencyTranscriptBuffer.clear(EmergencyTranscriptBuffer.peek());
        assertEquals(null, EmergencyTranscriptBuffer.peek(), "clear removes emergency text");
    }

    private static void fileStoreNeverOverwritesAndCanClear() throws Exception {
        Path directory = Files.createTempDirectory("ostt-pending-record");
        assertEquals(true, PendingTranscriptFiles.saveIfEmpty(directory.toFile(), "first") != null,
                "an empty recovery slot accepts a result");
        assertEquals(null, PendingTranscriptFiles.saveIfEmpty(directory.toFile(), "second"),
                "a valid pending result is never overwritten");
        PendingTranscriptFiles.Snapshot observed = PendingTranscriptFiles.read(directory.toFile());
        assertEquals("first", observed.text,
                "the first exact result remains recoverable");
        assertEquals(PendingTranscriptFiles.ClearResult.CLEARED,
                PendingTranscriptFiles.clear(directory.toFile(), observed),
                "explicit recovery clears the slot");
        assertEquals(false, PendingTranscriptFiles.hasRecordFast(directory.toFile()),
                "a cleared slot no longer blocks recording");
    }

    private static void lateInsertionCleanupPreservesNewRecord() throws Exception {
        File directory = Files.createTempDirectory("ostt-late-ime-insertion").toFile();
        PendingTranscriptFiles.Snapshot staged =
                PendingTranscriptFiles.saveIfEmpty(directory, "first");
        PendingTranscriptRecovery.read(directory).clear(directory);
        PendingTranscriptFiles.saveIfEmpty(directory, "second");
        assertEquals(PendingTranscriptFiles.ClearResult.CHANGED,
                PendingTranscriptFiles.clear(directory, staged),
                "IME finishing an older insertion cannot clear a later pending result");
        assertEquals("second", PendingTranscriptFiles.read(directory).text,
                "the later result survives finishing the older insertion");
    }

    private static void staleRecoveryActionPreservesNewRecordWithIdenticalText() throws Exception {
        File directory = Files.createTempDirectory("ostt-stale-recovery").toFile();
        // Keep the text and timestamp identical in the two sequential writes.
        Path target = PendingTranscriptFiles.recordFileForTest(directory).toPath();
        Files.write(target, PendingTranscriptRecord.encode("same text", 42L));
        PendingTranscriptRecovery displayed = PendingTranscriptRecovery.read(directory);
        PendingTranscriptFiles.clear(directory, PendingTranscriptFiles.read(directory));
        Files.write(target, PendingTranscriptRecord.encode("same text", 42L));
        assertEquals(PendingTranscriptFiles.ClearResult.CHANGED, displayed.clear(directory),
                "identical text and timestamp still identify distinct results");
        assertEquals("same text", PendingTranscriptRecovery.read(directory).text,
                "a fresh read still finds the later result");
    }

    private static void damagedRecordIsReplacedByExactText() throws Exception {
        Path directory = Files.createTempDirectory("ostt-damaged-record");
        Files.write(PendingTranscriptFiles.recordFileForTest(directory.toFile()).toPath(),
                "partial".getBytes(StandardCharsets.UTF_8));
        PendingTranscriptRecovery damaged = PendingTranscriptRecovery.read(directory.toFile());
        assertEquals(null, damaged.text, "a damaged record has no recoverable text");
        assertEquals(true, PendingTranscriptFiles.saveIfEmpty(directory.toFile(), "replacement") != null,
                "an undecodable partial record cannot block a complete result");
        assertEquals(PendingTranscriptFiles.ClearResult.CHANGED, damaged.clear(directory.toFile()),
                "permission to delete damaged data does not delete a newly valid record");
        assertEquals("replacement", PendingTranscriptFiles.read(directory.toFile()).text,
                "the replacement remains exact");
    }

    private static void emergencyAndDiskActionsClearOnlyTheirOwnCopy() throws Exception {
        File directory = Files.createTempDirectory("ostt-emergency-disk-recovery").toFile();
        EmergencyTranscriptBuffer.putIfEmpty("emergency");
        PendingTranscriptRecovery emergency = PendingTranscriptRecovery.read(directory);
        PendingTranscriptFiles.saveIfEmpty(directory, "disk");
        PendingTranscriptRecovery disk = PendingTranscriptRecovery.read(directory);
        assertEquals("disk", disk.text, "valid disk record keeps priority over emergency fallback");
        assertEquals(PendingTranscriptFiles.ClearResult.CLEARED, emergency.clear(directory),
                "the emergency action clears the displayed in-memory copy");
        assertEquals("disk", PendingTranscriptRecovery.read(directory).text,
                "the emergency action cannot erase disk data");
        EmergencyTranscriptBuffer.putIfEmpty("later emergency");
        assertEquals(PendingTranscriptFiles.ClearResult.CLEARED, disk.clear(directory),
                "the disk action clears the displayed disk copy");
        PendingTranscriptRecovery laterEmergency = PendingTranscriptRecovery.read(directory);
        assertEquals("later emergency", laterEmergency.text,
                "the disk action cannot erase a separate in-memory copy");
        laterEmergency.clear(directory);
    }

    private static void concurrentStagingKeepsExactlyOneCompleteResult() throws Exception {
        Path directory = Files.createTempDirectory("ostt-concurrent-record");
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger accepted = new AtomicInteger();
        for (String value : new String[] {"alpha", "beta"}) {
            new Thread(() -> {
                try {
                    start.await();
                    if (PendingTranscriptFiles.saveIfEmpty(directory.toFile(), value) != null) {
                        accepted.incrementAndGet();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();
        assertEquals(1, accepted.get(), "only one concurrent result claims the slot");
        String saved = PendingTranscriptFiles.read(directory.toFile()).text;
        assertEquals(true, saved.equals("alpha") || saved.equals("beta"),
                "the winner is a complete exact result");
    }

    private interface ThrowingAction { void run() throws Exception; }

    private static void assertThrows(ThrowingAction action, String message) {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        } catch (Exception unexpected) {
            throw new AssertionError(message + ": wrong exception", unexpected);
        }
        throw new AssertionError(message + ": no exception");
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }
}
