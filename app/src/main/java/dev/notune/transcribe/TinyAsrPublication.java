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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Journals batch asset promotion and selection changes under the installer and selection locks. */
final class TinyAsrPublication {
    static final String ACTIVE_SELECTION = "tinyasr_active_selection";
    private static final String PENDING = "tinyasr_publication.pending";
    private static final String[] MARKERS = {
            SpokenLanguages.LIST_FILE, SpokenLanguages.HINT_FILE,
            ImportedModelSelection.ACTIVE_MODEL_FILE, ACTIVE_SELECTION
    };
    private static final int SCHEMA = 1;
    private static final int MAX_FILE_BYTES = 64 * 1024;
    private static final int MAX_ASSETS = ModelGuidance.MAX_LOADED_PACKS + 1;

    private TinyAsrPublication() {}

    static final class VerifiedAsset {
        private final TinyAsrBatch.Asset asset;
        private final BasicFileAttributes identity;

        private VerifiedAsset(TinyAsrBatch.Asset asset, BasicFileAttributes identity) {
            this.asset = asset;
            this.identity = identity;
        }
    }

    /** Pin the verified file identities without blocking durable cancellation or selection readers. */
    static List<VerifiedAsset> verify(File filesDir, TinyAsrBatch.Prepared prepared, BooleanSupplier stopped)
            throws IOException {
        return withInstaller(filesDir, () -> {
            List<VerifiedAsset> verified = new ArrayList<>();
            Set<File> directories = new HashSet<>();
            for (TinyAsrBatch.Asset asset : prepared.assets) {
                ModelDescriptor model = asset.descriptor;
                Entry entry = new Entry(model.id, model.fileName, model.auxiliary, !asset.installed, null);
                File expected = asset.installed ? destination(filesDir, entry) : staged(filesDir, prepared.stage, entry);
                if (!expected.equals(asset.file.getAbsoluteFile())) throw invalid();
                BasicFileAttributes identity = identity(filesDir, expected);
                ModelInstaller.verifyStaged(expected, model, stopped);
                sync(expected);
                checkIdentity(filesDir, expected, identity);
                File parent = expected.getParentFile();
                directories.add(parent);
                if (!asset.installed) {
                    directories.add(parent.getParentFile());
                    directories.add(parent.getParentFile().getParentFile());
                }
                verified.add(new VerifiedAsset(asset, identity));
            }
            // Make the rollback paths durable before any file can leave staging.
            for (File directory : directories) sync(directory);
            return verified;
        });
    }

    /** The caller already owns the batch worker and exact request locks. */
    static long commit(File filesDir, TinyAsrBatch.Prepared prepared, List<VerifiedAsset> verified,
                       BooleanSupplier stopped, Consumer<String> checkpoint) throws IOException {
        return withInstaller(filesDir, () -> {
            try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                PackActivation.restoreSnapshot(filesDir, gate);
                recoverWhileLocked(filesDir, gate);
                long revision = prepared.selectionRevision;
                UUID token = prepared.snapshot.token;
                if (gate.read().revision != revision || revision == Long.MAX_VALUE) {
                    throw new IOException("TinyASR selection changed before publication.");
                }
                if (stopped.getAsBoolean()) throw new IOException("TinyASR setup interrupted.");
                Journal journal = makeJournal(filesDir, prepared, verified);
                File pending = new File(filesDir, PENDING);
                writeAtomically(pending, journal.encode());
                try {
                    checkpoint.accept("journal");
                    for (int i = 0; i < journal.entries.size(); i++) {
                        Entry entry = journal.entries.get(i);
                        File model = destination(filesDir, entry);
                        if (entry.promote) {
                            move(staged(filesDir, journal.stage, entry), model);
                            checkpoint.accept("asset:" + entry.id);
                        }
                        VerifiedModelProvenance.markVerified(filesDir, model, verified.get(i).asset.descriptor);
                        File receipt = VerifiedModelProvenance.marker(filesDir, entry.name);
                        sync(receipt);
                        sync(receipt.getParentFile());
                        checkpoint.accept("receipt:" + entry.id);
                    }
                    writeSelection(filesDir, prepared, journal, checkpoint);
                    if (stopped.getAsBoolean()) throw new IOException("TinyASR setup interrupted.");
                    long committed = gate.commitBatch(token).revision;
                    checkpoint.accept("commit");
                    deleteDurably(pending);
                    return committed;
                } catch (IOException failure) {
                    try {
                        recoverWhileLocked(filesDir, gate);
                    } catch (IOException recovery) {
                        failure.addSuppressed(recovery);
                    }
                    throw failure;
                }
            }
        });
    }

    /** The caller must recover before discarding staging or admitting work against a selection. */
    static void recover(File filesDir) throws IOException {
        if (!hasPending(filesDir)) return;
        withInstaller(filesDir, () -> {
            try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                PackActivation.restoreSnapshot(filesDir, gate);
                recoverWhileLocked(filesDir, gate);
            }
            return null;
        });
    }

    static boolean hasPending(File filesDir) throws IOException {
        return exists(new File(filesDir, PENDING));
    }

    /** The caller holds the installer locks and selection gate. */
    static void recoverWhileLocked(File filesDir, SelectionRevision.Gate gate) throws IOException {
        File pending = new File(filesDir, PENDING);
        Journal journal = Journal.read(pending);
        if (journal == null) return;
        SelectionRevision.State state = gate.read();
        if (journal.token.equals(state.completedBatch) && state.completedRevision == journal.revision + 1) {
            sync(filesDir);
            deleteDurably(pending);
            return;
        }
        if (state.revision != journal.revision) {
            throw new IOException("Cannot recover TinyASR publication over a newer selection.");
        }
        for (Entry entry : journal.entries) {
            if (entry.promote) {
                File stage = staged(filesDir, journal.stage, entry);
                File model = destination(filesDir, entry);
                boolean hasStage = exists(stage);
                boolean hasModel = exists(model);
                if (hasStage == hasModel) throw invalid();
                identity(filesDir, hasModel ? model : stage);
                if (hasModel) move(model, stage);
            }
            restore(VerifiedModelProvenance.marker(filesDir, entry.name), entry.receipt);
        }
        for (int i = 0; i < MARKERS.length; i++) {
            restore(new File(filesDir, MARKERS[i]), journal.markers[i]);
        }
        // Gate readers reject pending journals. Restoring the same selection keeps its revision valid.
        deleteDurably(pending);
    }

    private static Journal makeJournal(File filesDir, TinyAsrBatch.Prepared prepared, List<VerifiedAsset> verified)
            throws IOException {
        List<Entry> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (VerifiedAsset check : verified) {
            TinyAsrBatch.Asset asset = check.asset;
            ModelDescriptor descriptor = asset.descriptor;
            String name = descriptor.fileName;
            if (!names.add(name)) throw invalid();
            File receipt = VerifiedModelProvenance.marker(filesDir, name);
            requireDirectory(filesDir, receipt.getParentFile());
            Entry entry = new Entry(descriptor.id, name, descriptor.auxiliary, !asset.installed, readSmall(receipt));
            checkIdentity(filesDir, asset.file, check.identity);
            File model = destination(filesDir, entry);
            if (entry.promote && exists(model)) {
                throw new IOException("A different TinyASR file already uses this name. Choose the languages again.");
            }
            requireDirectory(filesDir, model.getParentFile());
            entries.add(entry);
        }
        byte[][] markers = new byte[MARKERS.length][];
        for (int i = 0; i < MARKERS.length; i++) markers[i] = readSmall(new File(filesDir, MARKERS[i]));
        return new Journal(prepared.snapshot.token, prepared.stage, prepared.selectionRevision, entries, markers);
    }

    private static void writeSelection(File filesDir, TinyAsrBatch.Prepared prepared, Journal journal,
                                       Consumer<String> checkpoint) throws IOException {
        List<String> packs = new ArrayList<>();
        String detector = "";
        for (Entry entry : journal.entries) {
            if (entry.auxiliary) {
                if (!detector.isEmpty()) throw invalid();
                detector = entry.name;
            } else {
                packs.add(entry.name);
            }
        }
        List<String> languages = prepared.snapshot.languages;
        boolean multilingual = SpokenLanguages.needsDetector(languages);
        if (packs.isEmpty() || !packs.get(0).equals(prepared.snapshot.primary)
                || languages.isEmpty() || languages.size() > SpokenLanguages.MAX
                || languages.stream().anyMatch(language -> !language.matches("[a-z]{2,3}"))
                || multilingual == detector.isEmpty()) throw invalid();

        replace(new File(filesDir, SpokenLanguages.LIST_FILE), multilingual ? String.join(",", languages) : null);
        checkpoint.accept("languages");
        replace(new File(filesDir, SpokenLanguages.HINT_FILE), multilingual ? null : languages.get(0));
        checkpoint.accept("hint");
        replace(new File(filesDir, ImportedModelSelection.ACTIVE_MODEL_FILE), packs.get(0));
        checkpoint.accept("primary");
        replace(new File(filesDir, ACTIVE_SELECTION), "1\n" + (journal.revision + 1) + "\n"
                + String.join(",", languages) + "\n" + String.join(",", packs) + "\n" + detector + "\n");
        checkpoint.accept("selection");
    }

    private static void replace(File file, String text) throws IOException {
        if (text == null) deleteDurably(file);
        else writeAtomically(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void restore(File file, byte[] previous) throws IOException {
        if (Arrays.equals(previous, readSmall(file))) return;
        if (previous == null) deleteDurably(file);
        else writeAtomically(file, previous);
    }

    private static boolean exists(File file) throws IOException {
        return attributes(file) != null;
    }

    private static BasicFileAttributes attributes(File file) throws IOException {
        try {
            return Files.readAttributes(file.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private static BasicFileAttributes identity(File filesDir, File file) throws IOException {
        requirePathInside(filesDir, file);
        BasicFileAttributes identity = attributes(file);
        if (identity == null || !identity.isRegularFile() || identity.fileKey() == null) throw invalid();
        return identity;
    }

    private static void checkIdentity(File filesDir, File file, BasicFileAttributes prior) throws IOException {
        BasicFileAttributes now = identity(filesDir, file);
        if (!prior.fileKey().equals(now.fileKey()) || prior.size() != now.size()
                || !prior.lastModifiedTime().equals(now.lastModifiedTime())) throw invalid();
    }

    private static void requireDirectory(File filesDir, File directory) throws IOException {
        requirePathInside(filesDir, directory);
        Files.createDirectories(directory.toPath());
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) throw invalid();
    }

    private static void requirePathInside(File filesDir, File file) throws IOException {
        // Android can provide a files directory whose system-managed ancestors are aliases.
        Path root = filesDir.getAbsoluteFile().toPath();
        Path path = file.getAbsoluteFile().toPath();
        if (!path.startsWith(root) || !new File(filesDir.getCanonicalFile(), root.relativize(path).toString())
                .equals(file.getCanonicalFile())) throw invalid();
    }

    private static File destination(File filesDir, Entry entry) {
        return new File(new File(filesDir, entry.auxiliary ? ModelInstaller.AUXILIARY_DIRECTORY : "models"), entry.name);
    }

    private static File staged(File filesDir, UUID stage, Entry entry) {
        return new File(ModelDownloadTask.batchDirectory(filesDir, stage), entry.id + ".part");
    }

    private static byte[] readSmall(File file) throws IOException {
        BasicFileAttributes attrs = attributes(file);
        if (attrs == null) return null;
        if (!attrs.isRegularFile() || attrs.size() > MAX_FILE_BYTES) throw invalid();
        return Files.readAllBytes(file.toPath());
    }

    private static void writeAtomically(File target, byte[] bytes) throws IOException {
        File temporary = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temporary.toPath(), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(bytes);
            while (data.hasRemaining()) channel.write(data);
            channel.force(true);
        }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        sync(target.getParentFile());
    }

    private static void move(File from, File to) throws IOException {
        if (exists(to)) throw invalid();
        // Both paths are private and all supported file writers are excluded by the installer lock.
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
        sync(to.getParentFile());
        sync(from.getParentFile());
    }

    private static void deleteDurably(File file) throws IOException {
        if (Files.deleteIfExists(file.toPath())) sync(file.getParentFile());
    }

    private static void sync(File file) throws IOException {
        try (FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private interface Operation<T> {
        T run() throws IOException;
    }

    private static <T> T withInstaller(File filesDir, Operation<T> operation) throws IOException {
        ImportedModelSelection.PROCESS_LOCK.lock();
        try (RandomAccessFile access = new RandomAccessFile(new File(filesDir, "model_install.lock"), "rw");
             FileLock ignored = access.getChannel().lock()) {
            return operation.run();
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    private static IOException invalid() {
        return new IOException("Invalid TinyASR publication state.");
    }

    private static final class Entry {
        final String id;
        final String name;
        final boolean auxiliary;
        final boolean promote;
        final byte[] receipt;

        Entry(String id, String name, boolean auxiliary, boolean promote, byte[] receipt) throws IOException {
            if (!id.matches("[A-Za-z0-9_-]+") || !name.matches("[A-Za-z0-9._-]+")
                    || !(auxiliary ? (name.endsWith(".bin.gz") || ModelInstaller.isSafeModelName(name))
                        : name.endsWith(ModelInstaller.PACK_EXTENSION))) throw invalid();
            this.id = id;
            this.name = name;
            this.auxiliary = auxiliary;
            this.promote = promote;
            this.receipt = receipt;
        }
    }

    private static final class Journal {
        final UUID token;
        final UUID stage;
        final long revision;
        final List<Entry> entries;
        final byte[][] markers;

        Journal(UUID token, UUID stage, long revision, List<Entry> entries, byte[][] markers) {
            this.token = token;
            this.stage = stage;
            this.revision = revision;
            this.entries = entries;
            this.markers = markers;
        }

        static Journal read(File file) throws IOException {
            if (!exists(file)) return null;
            long max = (long) (MAX_ASSETS + MARKERS.length + 1) * MAX_FILE_BYTES;
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.size(file.toPath()) > max) {
                throw invalid();
            }
            try (DataInputStream input = new DataInputStream(Files.newInputStream(file.toPath()))) {
                if (input.readInt() != SCHEMA) throw invalid();
                UUID token = UUID.fromString(input.readUTF());
                UUID stage = UUID.fromString(input.readUTF());
                long revision = input.readLong();
                int count = input.readUnsignedByte();
                if (revision < 0 || revision == Long.MAX_VALUE || count < 1 || count > MAX_ASSETS) throw invalid();
                List<Entry> entries = new ArrayList<>();
                Set<String> names = new HashSet<>();
                Set<String> ids = new HashSet<>();
                for (int i = 0; i < count; i++) {
                    Entry entry = new Entry(input.readUTF(), input.readUTF(), input.readBoolean(),
                            input.readBoolean(), readBytes(input));
                    if (!names.add(entry.name) || !ids.add(entry.id)) throw invalid();
                    entries.add(entry);
                }
                byte[][] markers = new byte[MARKERS.length][];
                for (int i = 0; i < markers.length; i++) markers[i] = readBytes(input);
                if (input.read() != -1) throw invalid();
                return new Journal(token, stage, revision, entries, markers);
            } catch (IllegalArgumentException error) {
                throw invalid();
            }
        }

        byte[] encode() throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(buffer)) {
                output.writeInt(SCHEMA);
                output.writeUTF(token.toString());
                output.writeUTF(stage.toString());
                output.writeLong(revision);
                output.writeByte(entries.size());
                for (Entry entry : entries) {
                    output.writeUTF(entry.id);
                    output.writeUTF(entry.name);
                    output.writeBoolean(entry.auxiliary);
                    output.writeBoolean(entry.promote);
                    writeBytes(output, entry.receipt);
                }
                for (byte[] marker : markers) writeBytes(output, marker);
            }
            return buffer.toByteArray();
        }

        private static byte[] readBytes(DataInputStream input) throws IOException {
            int length = input.readInt();
            if (length == -1) return null;
            if (length < 0 || length > MAX_FILE_BYTES) throw invalid();
            byte[] data = new byte[length];
            input.readFully(data);
            return data;
        }

        private static void writeBytes(DataOutputStream output, byte[] bytes) throws IOException {
            output.writeInt(bytes == null ? -1 : bytes.length);
            if (bytes != null) output.write(bytes);
        }
    }
}
