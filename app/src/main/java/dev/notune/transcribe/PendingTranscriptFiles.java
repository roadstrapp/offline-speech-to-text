package dev.notune.transcribe;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;

/** Context-free, lock-safe file operations for the one recovery record. */
final class PendingTranscriptFiles {
    private static final String FILE_NAME = "pending_ime_transcript";
    private static final String TEMP_NAME = FILE_NAME + ".tmp";
    private static final String LOCK_NAME = FILE_NAME + ".lock";

    enum ClearResult { CLEARED, CHANGED, FAILED }

    static final class Snapshot {
        final String text;
        private final byte[] fingerprint;

        private Snapshot(String text, byte[] fingerprint) {
            this.text = text;
            this.fingerprint = fingerprint;
        }
    }

    private PendingTranscriptFiles() { }

    static Snapshot saveIfEmpty(File directory, String text) {
        try {
            return withLock(directory, lockedDirectory -> {
                File target = new File(lockedDirectory, FILE_NAME);
                if (target.isFile()) {
                    byte[] previous = readEncodedRecord(target);
                    if (decodeText(previous) != null) {
                        return null;
                    }
                }
                byte[] encoded = PendingTranscriptRecord.encode(
                        text, System.currentTimeMillis());
                Snapshot staged = new Snapshot(text, PendingTranscriptRecord.newDigest().digest(encoded));
                File temporary = new File(lockedDirectory, TEMP_NAME);
                try (FileOutputStream output = new FileOutputStream(temporary, false)) {
                    output.write(encoded);
                    output.flush();
                    output.getFD().sync();
                }
                try {
                    Files.move(temporary.toPath(), target.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException atomicUnavailable) {
                    Files.move(temporary.toPath(), target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                return staged;
            });
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    static Snapshot read(File directory) {
        try {
            return withLock(directory, lockedDirectory -> {
                File target = new File(lockedDirectory, FILE_NAME);
                if (!target.isFile()) return null;
                byte[] encoded = readEncodedRecord(target);
                byte[] fingerprint = encoded == null ? fingerprint(target)
                        : PendingTranscriptRecord.newDigest().digest(encoded);
                return new Snapshot(decodeText(encoded), fingerprint);
            });
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    static boolean hasRecordFast(File directory) {
        return directory != null && new File(directory, FILE_NAME).isFile();
    }

    static ClearResult clear(File directory, Snapshot observed) {
        try {
            return withLock(directory, lockedDirectory -> {
                File target = new File(lockedDirectory, FILE_NAME);
                if (Files.notExists(target.toPath())) return ClearResult.CLEARED;
                if (!target.isFile()) return ClearResult.CHANGED;
                if (!MessageDigest.isEqual(observed.fingerprint, fingerprint(target))) {
                    return ClearResult.CHANGED;
                }
                return target.delete() ? ClearResult.CLEARED : ClearResult.FAILED;
            });
        } catch (IOException | RuntimeException failure) {
            return ClearResult.FAILED;
        }
    }

    private static byte[] readEncodedRecord(File target) throws IOException {
        return Files.size(target.toPath()) > PendingTranscriptRecord.MAX_ENCODED_BYTES
                ? null : Files.readAllBytes(target.toPath());
    }

    private static String decodeText(byte[] encoded) {
        if (encoded == null) return null;
        try {
            return PendingTranscriptRecord.decode(encoded).text;
        } catch (IOException damaged) {
            return null;
        }
    }

    private static byte[] fingerprint(File target) throws IOException {
        MessageDigest digest = PendingTranscriptRecord.newDigest();
        try (InputStream input = Files.newInputStream(target.toPath())) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return digest.digest();
    }

    static File recordFileForTest(File directory) {
        return new File(directory, FILE_NAME);
    }

    private interface Operation<T> { T run(File directory) throws IOException; }

    private static synchronized <T> T withLock(File directory, Operation<T> operation)
            throws IOException {
        if (directory == null || (!directory.isDirectory() && !directory.mkdirs())) {
            throw new IOException("private storage unavailable");
        }
        File lockFile = new File(directory, LOCK_NAME);
        try (RandomAccessFile randomAccess = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = randomAccess.getChannel();
             FileLock ignored = channel.lock()) {
            return operation.run(directory);
        }
    }
}
