package dev.notune.transcribe;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/** Durable fence for active model, language and verified inventory changes. */
final class SelectionRevision {
    private static final String RECORD = "selection_revision";
    private static final int MAGIC = 0x4f535231;
    private static final ReentrantLock PROCESS_GATE = new ReentrantLock();

    private SelectionRevision() {}

    static final class State {
        final long revision;
        final UUID completedBatch;
        final long completedRevision;

        private State(long revision, UUID completedBatch, long completedRevision) {
            this.revision = revision;
            this.completedBatch = completedBatch;
            this.completedRevision = completedRevision;
        }
    }

    /** Read a single atomic record. Take the gate to read markers and inventory at the same revision. */
    static State read(File filesDir) throws IOException {
        if (TinyAsrPublication.hasPending(filesDir)) throw new IOException("TinyASR publication recovery is pending");
        return readPublicationRecord(filesDir);
    }

    /** The batch coordinator needs the commit receipt before the batch journal is cleaned up. */
    static State readPublicationRecord(File filesDir) throws IOException {
        if (PackActivation.hasPending(filesDir)) throw new IOException("Model selection recovery is pending");
        return readRecord(filesDir);
    }

    private static State readRecord(File filesDir) throws IOException {
        try (DataInputStream input = new DataInputStream(
                Files.newInputStream(new File(filesDir, RECORD).toPath()))) {
            int magic = input.readInt();
            long revision = input.readLong();
            long completedRevision = input.readLong();
            long most = input.readLong();
            long least = input.readLong();
            if (magic != MAGIC || revision <= 0 || completedRevision < 0 || completedRevision > revision
                    || (completedRevision == 0 && (most != 0 || least != 0)) || input.read() != -1) {
                throw new IOException("Invalid model selection revision");
            }
            return new State(revision, completedRevision == 0 ? null : new UUID(most, least), completedRevision);
        } catch (NoSuchFileException legacyInstall) {
            return new State(0, null, 0);
        }
    }

    /** Enter after any installer locks. Hold only for short marker and inventory operations. */
    static Gate enter(File filesDir) throws IOException {
        if (PROCESS_GATE.isHeldByCurrentThread()) throw new IllegalStateException("Model selection gate is held");
        PROCESS_GATE.lock();
        try {
            return new Gate(filesDir);
        } catch (IOException | RuntimeException | Error failure) {
            PROCESS_GATE.unlock();
            throw failure;
        }
    }

    static final class Gate implements AutoCloseable {
        private final File filesDir;
        private final RandomAccessFile access;
        private final FileLock lock;

        private Gate(File filesDir) throws IOException {
            this.filesDir = filesDir;
            access = new RandomAccessFile(new File(filesDir, "selection_revision.lock"), "rw");
            try {
                lock = access.getChannel().lock();
            } catch (IOException | RuntimeException | Error failure) {
                try { access.close(); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        State read() throws IOException {
            requireHeld();
            return SelectionRevision.read(filesDir);
        }

        State readPublicationRecord() throws IOException {
            requireHeld();
            return SelectionRevision.readPublicationRecord(filesDir);
        }

        /** Invalidate previous readers before changing legacy inputs. Keep the last batch receipt. */
        State advance() throws IOException {
            requireHeld();
            return next(null);
        }

        /** Publish the batch receipt after its transaction has durably saved the new inputs. */
        State commitBatch(UUID token) throws IOException {
            requireHeld();
            if (PackActivation.hasPending(filesDir)) throw new IOException("Model selection recovery is pending");
            return next(Objects.requireNonNull(token));
        }

        private State next(UUID token) throws IOException {
            State prev = readRecord(filesDir);
            if (prev.revision == Long.MAX_VALUE) throw new IOException("Model selection revision exhausted");
            long revision = prev.revision + 1;
            State state = new State(revision, token == null ? prev.completedBatch : token,
                    token == null ? prev.completedRevision : revision);
            write(filesDir.toPath(), state);
            return state;
        }

        private void requireHeld() {
            if (!PROCESS_GATE.isHeldByCurrentThread() || !lock.isValid()) {
                throw new IllegalStateException("Model selection gate required");
            }
        }

        @Override public void close() throws IOException {
            requireHeld();
            try {
                access.close();
            } finally {
                PROCESS_GATE.unlock();
            }
        }
    }

    private static void write(Path directory, State state) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeLong(state.revision);
            output.writeLong(state.completedRevision);
            output.writeLong(state.completedBatch == null ? 0 : state.completedBatch.getMostSignificantBits());
            output.writeLong(state.completedBatch == null ? 0 : state.completedBatch.getLeastSignificantBits());
        }
        Path temporary = directory.resolve(RECORD + ".tmp");
        try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.CREATE,
                     StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
             FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) {
            ByteBuffer data = ByteBuffer.wrap(bytes.toByteArray());
            while (data.hasRemaining()) file.write(data);
            file.force(true);
            Files.move(temporary, directory.resolve(RECORD), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            parent.force(true);
        }
    }
}
