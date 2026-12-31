package dev.notune.transcribe;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.locks.ReentrantLock;

/** Persists which installed speech model is active. */
final class ImportedModelSelection {
    static final String ACTIVE_MODEL_FILE = "active_model";
    static final ReentrantLock PROCESS_LOCK = new ReentrantLock();

    private ImportedModelSelection() {}

    static void activate(File filesDir, String modelName) throws IOException {
        activate(filesDir, modelName, null);
    }

    static void activate(File filesDir, String modelName, PackSetup setup) throws IOException {
        if (!ModelInstaller.isSafeSpeechModelName(modelName)) {
            throw new IllegalArgumentException("modelName must be a safe model filename");
        }
        PROCESS_LOCK.lock();
        try {
            File lockFile = new File(filesDir, "model_install.lock");
            try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
                 FileChannel lockChannel = lockAccess.getChannel();
                 FileLock ignored = lockChannel.lock();
                 SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                if (setup == null) {
                    PackActivation.setModelWhileLocked(filesDir, gate, modelName);
                } else {
                    PackActivation.recoverWhileLocked(filesDir, gate);
                    File file = new File(new File(filesDir, "models"), modelName);
                    if (!VerifiedModelProvenance.isVerified(filesDir, file, ModelCatalog.findByFileName(modelName))) {
                        throw new IOException("The language pack is no longer installed.");
                    }
                    setup.activateWhileLocked(filesDir, gate, modelName);
                }
            }
        } finally {
            PROCESS_LOCK.unlock();
        }
    }

    static void writeAtomically(File destination, byte[] value) throws IOException {
        File temporary = new File(destination.getParentFile(), destination.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(value);
            out.getChannel().force(true);
        }
        try {
            Files.move(temporary.toPath(), destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary.toPath(), destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Retire an observed pointer only if it still selects the same missing file. */
    static String clearMissing(File filesDir, String observed) throws IOException {
        PROCESS_LOCK.lock();
        try (RandomAccessFile lock = new RandomAccessFile(new File(filesDir, "model_install.lock"), "rw");
             FileChannel channel = lock.getChannel();
             FileLock ignored = channel.lock();
             SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            PackActivation.recoverWhileLocked(filesDir, gate);
            byte[] pointer = PackActivation.readMarker(new File(filesDir, ACTIVE_MODEL_FILE));
            String selected = pointer == null ? "" : new String(pointer, StandardCharsets.UTF_8).trim();
            if (!selected.equals(observed) || selected.isEmpty()) return selected;
            if (ModelInstaller.isSafeSpeechModelName(selected) &&
                    !Files.notExists(new File(new File(filesDir, "models"), selected).toPath())) return selected;
            PackActivation.setModelWhileLocked(filesDir, gate, null);
            return "";
        } finally {
            PROCESS_LOCK.unlock();
        }
    }

    static void deactivate(File filesDir) throws IOException {
        PROCESS_LOCK.lock();
        try {
            File lockFile = new File(filesDir, "model_install.lock");
            try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
                 FileChannel lockChannel = lockAccess.getChannel();
                 FileLock ignored = lockChannel.lock();
                 SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                PackActivation.setModelWhileLocked(filesDir, gate, null);
                Files.deleteIfExists(new File(filesDir, ACTIVE_MODEL_FILE + ".tmp").toPath());
            }
        } finally {
            PROCESS_LOCK.unlock();
        }
    }
}
