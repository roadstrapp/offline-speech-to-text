package dev.notune.transcribe;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.List;

/** Undo log for changing the active speech model and language markers. */
final class PackActivation {
    private static final String PENDING = "pack_activation.pending";
    private static final String[] MARKERS = {
            SpokenLanguages.LIST_FILE, SpokenLanguages.HINT_FILE, ImportedModelSelection.ACTIVE_MODEL_FILE
    };
    private static final int MAX_MARKER_BYTES = 64 * 1024;

    private PackActivation() {}

    static boolean hasPending(File filesDir) throws IOException {
        try {
            Files.readAttributes(new File(filesDir, PENDING).toPath(), BasicFileAttributes.class);
            return true;
        } catch (NoSuchFileException absent) {
            return false;
        }
    }

    static void activateWhileLocked(File filesDir, SelectionRevision.Gate gate, String packFile,
                                    List<String> languages) throws IOException {
        recoverWhileLocked(filesDir, gate);
        byte[][] previous = snapshot(filesDir);
        byte[][] next = languageMarkers(filesDir, previous, languages);
        next[2] = bytes(packFile);
        apply(filesDir, gate, previous, next);
    }

    static void setModelWhileLocked(File filesDir, SelectionRevision.Gate gate, String model) throws IOException {
        recoverWhileLocked(filesDir, gate);
        byte[][] previous = snapshot(filesDir);
        byte[][] next = previous.clone();
        next[2] = model == null ? null : bytes(model);
        apply(filesDir, gate, previous, next);
    }

    static void setLanguages(File filesDir, List<String> languages) throws IOException {
        withRecoveredGate(filesDir, gate -> {
            byte[][] previous = snapshot(filesDir);
            return apply(filesDir, gate, previous, languageMarkers(filesDir, previous, languages));
        });
    }

    static boolean setHint(File filesDir, String hint) throws IOException {
        return withRecoveredGate(filesDir, gate -> {
            byte[][] previous = snapshot(filesDir);
            byte[][] next = previous.clone();
            String old = previous[1] == null ? "" : new String(previous[1], StandardCharsets.UTF_8).trim();
            if (hint.equals(old) || (hint.isEmpty() && "auto".equalsIgnoreCase(old))) return false;
            next[1] = bytes(hint.isEmpty() ? "auto" : hint);
            return apply(filesDir, gate, previous, next);
        });
    }

    @FunctionalInterface
    interface SelectionOperation {
        boolean run(SelectionRevision.Gate gate) throws IOException;
    }

    /** A short marker or read operation may need to recover a prior batch before it can proceed. */
    static boolean withRecoveredGate(File filesDir, SelectionOperation operation) throws IOException {
        try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            if (!TinyAsrPublication.hasPending(filesDir)) {
                restoreSnapshot(filesDir, gate);
                return operation.run(gate);
            }
        }
        // Batch rollback can move models. Reenter in installer-before-selection order.
        return afterRecovery(filesDir, operation);
    }

    private static byte[][] languageMarkers(File filesDir, byte[][] previous, List<String> codes) {
        byte[][] next = previous.clone();
        if (codes.size() >= 2) {
            next[0] = bytes(String.join(",", SpokenLanguages.preferredOrder(filesDir, codes)));
            next[1] = null;
        } else {
            next[0] = null;
            if (codes.size() == 1) next[1] = bytes(codes.get(0));
        }
        return next;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean apply(File filesDir, SelectionRevision.Gate gate, byte[][] previous,
                                 byte[][] next) throws IOException {
        if (Arrays.deepEquals(previous, next)) return false;
        gate.read();
        File pending = new File(filesDir, PENDING);
        ImportedModelSelection.writeAtomically(pending, encode(previous));
        try {
            // Syncs the containing directory, including the undo log, before any marker changes.
            gate.advance();
            writeMarkers(filesDir, previous, next);
            finish(filesDir, pending);
            return true;
        } catch (IOException failure) {
            try {
                restoreSnapshot(filesDir, gate);
            } catch (IOException recoveryFailure) {
                failure.addSuppressed(recoveryFailure);
            }
            throw failure;
        }
    }

    /** Run before any model or language preferences are read on process start. */
    static void recover(File filesDir) throws IOException {
        if (hasPending(filesDir) || TinyAsrPublication.hasPending(filesDir)) {
            withRecoveredGate(filesDir, gate -> false);
        }
    }

    private static boolean afterRecovery(File filesDir, SelectionOperation operation) throws IOException {
        ImportedModelSelection.PROCESS_LOCK.lock();
        try (RandomAccessFile lock = new RandomAccessFile(new File(filesDir, "model_install.lock"), "rw");
             FileChannel channel = lock.getChannel();
             FileLock ignored = channel.lock();
             SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            recoverWhileLocked(filesDir, gate);
            return operation.run(gate);
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    /** Recover all interrupted selection changes under the installer locks and selection gate. */
    static void recoverWhileLocked(File filesDir, SelectionRevision.Gate gate) throws IOException {
        if (hasPending(filesDir)) {
            if (TinyAsrPublication.hasPending(filesDir)) {
                throw new IOException("Overlapping model selection recovery journals");
            }
            restoreSnapshot(filesDir, gate);
        } else {
            TinyAsrPublication.recoverWhileLocked(filesDir, gate);
        }
    }

    private static byte[][] snapshot(File filesDir) throws IOException {
        byte[][] result = new byte[MARKERS.length][];
        for (int i = 0; i < MARKERS.length; i++) result[i] = readMarker(new File(filesDir, MARKERS[i]));
        return result;
    }

    private static byte[] encode(byte[][] markers) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(buffer)) {
            for (byte[] value : markers) {
                output.writeInt(value == null ? -1 : value.length);
                if (value != null) output.write(value);
            }
        }
        return buffer.toByteArray();
    }

    private static void restoreSnapshot(File filesDir, SelectionRevision.Gate gate) throws IOException {
        if (!hasPending(filesDir)) return;
        File pending = new File(filesDir, PENDING);
        byte[][] previous = new byte[MARKERS.length][];
        try (DataInputStream input = new DataInputStream(Files.newInputStream(pending.toPath()))) {
            for (int i = 0; i < previous.length; i++) {
                int size = input.readInt();
                if (size == -1) continue;
                if (size < 0 || size > MAX_MARKER_BYTES) throw new IOException("Invalid pack activation snapshot");
                previous[i] = new byte[size];
                input.readFully(previous[i]);
            }
            if (input.read() != -1) throw new IOException("Invalid pack activation snapshot");
        }
        gate.advance();
        writeMarkers(filesDir, snapshot(filesDir), previous);
        finish(filesDir, pending);
    }

    private static void writeMarkers(File filesDir, byte[][] before, byte[][] after) throws IOException {
        for (int i = 0; i < MARKERS.length; i++) {
            if (Arrays.equals(before[i], after[i])) continue;
            File marker = new File(filesDir, MARKERS[i]);
            if (after[i] == null) Files.deleteIfExists(marker.toPath());
            else ImportedModelSelection.writeAtomically(marker, after[i]);
        }
    }

    private static void finish(File filesDir, File pending) throws IOException {
        try (FileChannel directory = FileChannel.open(filesDir.toPath(), StandardOpenOption.READ)) {
            directory.force(true);
            Files.delete(pending.toPath());
            directory.force(true);
        }
    }

    static byte[] readMarker(File marker) throws IOException {
        try (DataInputStream input = new DataInputStream(Files.newInputStream(marker.toPath()))) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            for (int n; (n = input.read(buffer)) != -1; ) {
                if (n > MAX_MARKER_BYTES - bytes.size()) throw new IOException("Model setting is too large");
                bytes.write(buffer, 0, n);
            }
            return bytes.toByteArray();
        } catch (NoSuchFileException missing) {
            return null;
        }
    }
}
