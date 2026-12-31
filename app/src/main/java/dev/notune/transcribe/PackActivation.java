package dev.notune.transcribe;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/** Undo log for activating a pack and changing its languages together. */
final class PackActivation {
    private static final String PENDING = "pack_activation.pending";
    private static final String[] MARKERS = {
            SpokenLanguages.LIST_FILE, SpokenLanguages.HINT_FILE, ImportedModelSelection.ACTIVE_MODEL_FILE
    };
    private static final int MAX_MARKER_BYTES = 64 * 1024;

    private PackActivation() {}

    static void activateWhileLocked(File filesDir, String packFile, List<String> languages) throws IOException {
        synchronized (SpokenLanguages.class) {
            activateWithLanguagesLocked(filesDir, packFile, languages);
        }
    }

    private static void activateWithLanguagesLocked(File filesDir, String packFile, List<String> languages)
            throws IOException {
        restoreSnapshot(filesDir);
        File pending = new File(filesDir, PENDING);
        ImportedModelSelection.writeAtomically(pending, snapshot(filesDir));
        try {
            SpokenLanguages.write(filesDir, languages);
            ImportedModelSelection.activateWhileLocked(filesDir, packFile);
            Files.delete(pending.toPath());
        } catch (IOException failure) {
            try {
                restoreSnapshot(filesDir);
            } catch (IOException recoveryFailure) {
                failure.addSuppressed(recoveryFailure);
            }
            throw failure;
        }
    }

    /** Run before any model or language preferences are read on process start. */
    static void recover(File filesDir) throws IOException {
        if (!new File(filesDir, PENDING).exists()) return;
        ImportedModelSelection.PROCESS_LOCK.lock();
        try (RandomAccessFile lock = new RandomAccessFile(new File(filesDir, "model_install.lock"), "rw");
             FileChannel channel = lock.getChannel();
             FileLock ignored = channel.lock()) {
            recoverWhileLocked(filesDir);
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    private static byte[] snapshot(File filesDir) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(buffer)) {
            for (String marker : MARKERS) {
                byte[] value = readMarker(new File(filesDir, marker));
                output.writeInt(value == null ? -1 : value.length);
                if (value != null) output.write(value);
            }
        }
        return buffer.toByteArray();
    }

    static void recoverWhileLocked(File filesDir) throws IOException {
        synchronized (SpokenLanguages.class) {
            restoreSnapshot(filesDir);
        }
    }

    private static void restoreSnapshot(File filesDir) throws IOException {
        File pending = new File(filesDir, PENDING);
        if (!pending.exists()) return;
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
        for (int i = 0; i < MARKERS.length; i++) {
            File marker = new File(filesDir, MARKERS[i]);
            if (Arrays.equals(previous[i], readMarker(marker))) continue;
            if (previous[i] == null) Files.deleteIfExists(marker.toPath());
            else ImportedModelSelection.writeAtomically(marker, previous[i]);
        }
        Files.delete(pending.toPath());
    }

    private static byte[] readMarker(File marker) throws IOException {
        if (!marker.exists()) return null;
        if (Files.size(marker.toPath()) > MAX_MARKER_BYTES) throw new IOException("Model setting is too large");
        return Files.readAllBytes(marker.toPath());
    }
}
