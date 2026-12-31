package dev.notune.transcribe;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;

/** Copies one user-selected GGUF into private staging, then atomically installs it. */
final class ModelImportTask {
    private static final int BUFFER_BYTES = 1024 * 1024;
    private static final String PART_SUFFIX = ".part";
    private static final ReentrantLock PROCESS_LOCK = new ReentrantLock();

    enum Failure { DEFAULT_MODEL_MISMATCH, IMPORT_FAILED }

    interface InputSource {
        InputStream open() throws IOException;
    }

    interface Listener {
        void onProgress(long copied, long total);
        void onComplete(String installedName);
        void onFailure(Failure failure);
    }

    private ModelImportTask() {}

    static void start(File filesDir, String requestedName, long expectedSize,
                      InputSource source, Listener listener) {
        new Thread(() -> run(filesDir, requestedName, expectedSize, source, listener),
                "model-import").start();
    }

    static void runForTest(File filesDir, String requestedName, long expectedSize,
                           InputSource source, Listener listener) {
        run(filesDir, requestedName, expectedSize, source, listener);
    }

    private static void run(File filesDir, String requestedName, long expectedSize,
                            InputSource source, Listener listener) {
        if (!ModelInstaller.isSafeModelName(requestedName)) {
            listener.onFailure(Failure.IMPORT_FAILED);
            return;
        }
        String installedName;
        PROCESS_LOCK.lock();
        try (FileChannel channel = openImportLock(filesDir);
             FileLock ignored = channel.lock()) {
            File models = new File(filesDir, "models");
            Files.createDirectories(models.toPath());
            installedName = copyAndInstall(filesDir, models, requestedName, expectedSize,
                    source, listener);
        } catch (Throwable error) {
            listener.onFailure(Failure.IMPORT_FAILED);
            if (error instanceof Error && !(error instanceof AssertionError)) {
                throw (Error) error;
            }
            return;
        } finally {
            PROCESS_LOCK.unlock();
        }
        if (installedName == null) {
            listener.onFailure(Failure.DEFAULT_MODEL_MISMATCH);
        } else {
            listener.onComplete(installedName);
        }
    }

    private static String copyAndInstall(File filesDir, File models, String requestedName,
                                         long expectedSize, InputSource source, Listener listener)
            throws IOException, NoSuchAlgorithmException {
        File staged = new File(models, requestedName + PART_SUFFIX);
        try {
            long copied = 0L;
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            try (InputStream raw = source.open()) {
                if (raw == null) throw new IOException("model source is unavailable");
                BufferedInputStream input = new BufferedInputStream(raw);
                try (FileOutputStream file = new FileOutputStream(staged);
                     BufferedOutputStream output = new BufferedOutputStream(file, BUFFER_BYTES)) {
                    byte[] buffer = new byte[BUFFER_BYTES];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                        sha256.update(buffer, 0, read);
                        copied += read;
                        listener.onProgress(copied, expectedSize);
                    }
                    output.flush();
                    file.getChannel().force(true);
                }
            }
            if (copied <= 0L) throw new IOException("model source is empty");
            if (DefaultModelContract.FILE_NAME.equals(requestedName)
                    && !DefaultModelContract.matches(requestedName, copied, toHex(sha256.digest()))) {
                return null;
            }
            return ModelInstaller.installImported(filesDir, staged, requestedName);
        } finally {
            discard(staged);
        }
    }

    static void sweepAbandonedImports(File filesDir) throws IOException {
        File models = new File(filesDir, "models");
        if (!models.isDirectory() || !PROCESS_LOCK.tryLock()) return;
        try (FileChannel channel = openImportLock(filesDir);
             FileLock lock = channel.tryLock()) {
            if (lock == null) return;
            File[] staged = models.listFiles(file -> file.isFile() && isImportPart(file.getName()));
            if (staged == null) return;
            for (File file : staged) discard(file);
        } finally {
            PROCESS_LOCK.unlock();
        }
    }

    private static boolean isImportPart(String name) {
        return name.endsWith(PART_SUFFIX) && ModelInstaller.isSafeModelName(
                name.substring(0, name.length() - PART_SUFFIX.length()));
    }

    private static FileChannel openImportLock(File filesDir) throws IOException {
        return FileChannel.open(new File(filesDir, "model_import.lock").toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    private static void discard(File staged) {
        try {
            Files.deleteIfExists(staged.toPath());
        } catch (IOException ignored) {
            // A hidden, unselected staging file cannot become an active model.
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
