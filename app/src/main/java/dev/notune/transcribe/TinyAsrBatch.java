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
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** Durable ownership of a user's exact TinyASR setup, through verification of all its inputs. */
final class TinyAsrBatch {
    private static final String REQUEST_FILE = "tinyasr_setup.request";
    private static final int SCHEMA = 1;
    private static final int MAX_RECORD_BYTES = 16 * 1024;
    private static final long ORPHAN_AGE_MILLIS = 24L * 60L * 60L * 1000L;
    private static final ReentrantLock REQUEST_LOCK = new ReentrantLock();
    private static final ReentrantLock WORKER_LOCK = new ReentrantLock();
    private static volatile Running active;

    enum State { PENDING, READY, CANCELLED, STALE, COMPLETE }

    static final class Snapshot {
        final UUID token;
        final State state;
        final String primary;
        final List<String> languages;
        final long downloadBytes;
        final long completedRevision;

        private Snapshot(Request request) {
            this(request, 0L);
        }

        private Snapshot(Request request, long completedRevision) {
            token = request.token;
            state = request.state;
            primary = request.primary;
            languages = request.languages;
            this.completedRevision = completedRevision;
            long bytes = 0;
            for (Pin pin : request.pins) {
                if (pin.download) bytes += pin.size;
            }
            downloadBytes = bytes;
        }
    }

    static final class Asset {
        final ModelDescriptor descriptor;
        final File file;
        final boolean installed;

        private Asset(ModelDescriptor descriptor, File file, boolean installed) {
            this.descriptor = descriptor;
            this.file = file;
            this.installed = installed;
        }
    }

    /** Verified worker inputs, fenced and revalidated before publication. */
    static final class Prepared {
        final Snapshot snapshot;
        final long selectionRevision;
        final UUID stage;
        final List<Asset> assets;

        private Prepared(Request request, List<Asset> assets) {
            snapshot = new Snapshot(request);
            selectionRevision = request.revision;
            stage = request.stage;
            this.assets = Collections.unmodifiableList(assets);
        }
    }

    interface Progress {
        void onProgress(long downloaded, long total);
    }

    interface StageTransfer {
        void stage(File filesDir, UUID stage, ModelDescriptor model, ModelDownloadTask.StageListener listener,
                   ModelDownloadTask.Handle handle);
    }

    private interface Operation<T> {
        T run() throws IOException;
    }

    private final File filesDir;
    private final File record;
    private final LongSupplier selectionRevision;
    private final Function<String, ModelDescriptor> catalog;
    private final StageTransfer transfer;

    TinyAsrBatch(File filesDir) {
        this(filesDir, () -> {
            try {
                return SelectionRevision.read(filesDir).revision;
            } catch (IOException unavailable) {
                // All valid prepared selections use a nonnegative revision.
                return -1L;
            }
        });
    }

    TinyAsrBatch(File filesDir, LongSupplier selectionRevision) {
        this(filesDir, selectionRevision, TinyAsrBatch::catalogArtifact, ModelDownloadTask::stageForBatch);
    }

    TinyAsrBatch(File filesDir, LongSupplier selectionRevision, Function<String, ModelDescriptor> catalog,
                 StageTransfer transfer) {
        this.filesDir = filesDir.getAbsoluteFile();
        record = new File(this.filesDir, REQUEST_FILE);
        this.selectionRevision = selectionRevision;
        this.catalog = catalog;
        this.transfer = transfer;
    }

    /** Record a visible choice before any work. The cached detector is the one used by the planner. */
    Snapshot begin(PackCoveragePlan plan, ModelDescriptor cachedDetector, long expectedRevision) throws IOException {
        List<Pin> pins = pinsFor(plan, cachedDetector);
        Request next = withWorker(() -> {
            TinyAsrPublication.recover(filesDir);
            Request previous = withRecord(() -> {
                if (selectionRevision.getAsLong() != expectedRevision) throw changed();
                return read();
            });
            UUID token = UUID.randomUUID();
            UUID stage = canReuse(previous, pins) ? previous.stage : token;
            Request request = new Request(token, stage, expectedRevision, plan.packs.get(0).fileName,
                    plan.languages, pins, State.PENDING);
            if (resolve(request) == null) throw changed();
            withRecord(() -> {
                Request current = read();
                if (current != null && stage.equals(current.stage) && current.state == State.CANCELLED) {
                    discardCancelledParts(current);
                }
                if (selectionRevision.getAsLong() != expectedRevision) throw changed();
                write(request);
                return null;
            });
            if (previous != null && !previous.stage.equals(stage)) discardStage(previous.stage);
            sweepOrphans(stage);
            return request;
        });
        return new Snapshot(next);
    }

    /** Recovery is passive. Only a new foreground invocation may run or retry this token. */
    Snapshot recover() throws IOException {
        TinyAsrPublication.recover(filesDir);
        return withRecord(() -> {
            Request request = read();
            if (request == null) return null;
            long completedRevision = reconcileCompletion(request);
            if (runnable(request) && (request.revision != selectionRevision.getAsLong()
                    || resolve(request) == null)) {
                request.state = State.STALE;
                write(request);
            }
            return new Snapshot(request, completedRevision);
        });
    }

    /** Revoke before signalling the worker. A cancelled request can never run again. */
    boolean cancel(UUID token) throws IOException {
        return withRecord(() -> {
            Request request = read();
            if (request == null || !request.token.equals(token)) return false;
            reconcileCompletion(request);
            if (!runnable(request)) return false;
            request.state = State.CANCELLED;
            write(request);
            Running worker = active;
            if (worker != null && worker.matches(filesDir, token)) worker.handle.cancel();
            return true;
        });
    }

    /** Run on the service worker after a user action, with a handle also used for interruption. */
    Prepared run(UUID token, ModelDownloadTask.Handle handle, Progress progress) throws IOException {
        return withWorker(() -> {
            TinyAsrPublication.recover(filesDir);
            Request request = withRecord(() -> {
                Request current = requireCurrent(token);
                current.state = State.PENDING;
                write(current);
                return current;
            });
            List<ModelDescriptor> descriptors = resolve(request);
            if (descriptors == null) throw markStale(token);
            Running worker = new Running(filesDir, token, handle);
            active = worker;
            try {
                List<Asset> assets = new ArrayList<>();
                long completed = 0;
                long total = new Snapshot(request).downloadBytes;
                for (int i = 0; i < descriptors.size(); i++) {
                    assertCurrent(token, handle);
                    ModelDescriptor descriptor = descriptors.get(i);
                    Pin pin = request.pins.get(i);
                    File file;
                    try {
                        file = verifiedInstalled(descriptor, handle);
                    } catch (ModelInstaller.StagedIntegrityException invalid) {
                        throw markStale(token);
                    }
                    boolean installed = file != null;
                    if (!installed) {
                        if (!pin.download) throw markStale(token);
                        assertCurrent(token, handle);
                        file = stage(request, descriptor, handle, progress, completed, total);
                    }
                    assets.add(new Asset(descriptor, file, installed));
                    if (pin.download) {
                        completed += pin.size;
                        progress.onProgress(completed, total);
                    }
                }
                return withRecord(() -> {
                    checkStopped(handle);
                    Request current = requireCurrent(token);
                    current.state = State.READY;
                    write(current);
                    return new Prepared(current, assets);
                });
            } finally {
                active = null;
            }
        });
    }

    /** Commit only the still-current, staged consent. A prepared result alone grants no write access. */
    long publish(Prepared prepared, ModelDownloadTask.Handle handle) throws IOException {
        return publish(prepared, handle, step -> {});
    }

    long publish(Prepared prepared, ModelDownloadTask.Handle handle, Consumer<String> checkpoint) throws IOException {
        return withWorker(() -> {
            TinyAsrPublication.recover(filesDir);
            long previous = withRecord(() -> {
                Request current = read();
                if (current == null || !current.token.equals(prepared.snapshot.token)) throw changed();
                long completed = reconcileCompletion(current);
                if (completed != 0) return completed;
                requirePrepared(prepared);
                return 0L;
            });
            if (previous != 0) return previous;
            Running worker = new Running(filesDir, prepared.snapshot.token, handle);
            active = worker;
            try {
                List<TinyAsrPublication.VerifiedAsset> verified =
                        TinyAsrPublication.verify(filesDir, prepared, handle::isStopped);
                return withRecord(() -> {
                    checkStopped(handle);
                    Request current = requirePrepared(prepared);
                    long committed = TinyAsrPublication.commit(filesDir, prepared, verified, handle::isStopped,
                            checkpoint);
                    current.state = State.COMPLETE;
                    write(current);
                    return committed;
                });
            } finally {
                active = null;
            }
        });
    }

    private Request requirePrepared(Prepared prepared) throws IOException {
        Request current = requireCurrent(prepared.snapshot.token);
        if (current.state != State.READY || !current.stage.equals(prepared.stage)
                || current.revision != prepared.selectionRevision || resolve(current) == null) throw changed();
        return current;
    }

    /** The selection commit, not the request file, is the source of truth after process death. */
    private long reconcileCompletion(Request request) throws IOException {
        if (request.state != State.READY && request.state != State.COMPLETE) return 0;
        SelectionRevision.State committed = SelectionRevision.readPublicationRecord(filesDir);
        if (!request.token.equals(committed.completedBatch) || committed.completedRevision != request.revision + 1) {
            return 0;
        }
        if (request.state != State.COMPLETE) {
            request.state = State.COMPLETE;
            write(request);
        }
        return committed.completedRevision;
    }

    private File stage(Request request, ModelDescriptor descriptor, ModelDownloadTask.Handle handle,
                       Progress progress, long completed, long total) throws IOException {
        class Result implements ModelDownloadTask.StageListener {
            File part;
            String failure;

            @Override public void onProgress(long downloaded, long ignored) {
                progress.onProgress(completed + downloaded, total);
            }

            @Override public void onStaged(File verifiedPart) { part = verifiedPart; }
            @Override public void onFailure(String reason) { failure = reason; }
        }
        Result result = new Result();
        transfer.stage(filesDir, request.stage, descriptor, result, handle);
        assertCurrent(request.token, handle);
        if (result.failure != null) throw new IOException(result.failure);
        if (result.part == null) throw new IOException("TinyASR download did not finish.");
        return result.part;
    }

    private File verifiedInstalled(ModelDescriptor model, ModelDownloadTask.Handle handle) throws IOException {
        File parent = new File(filesDir, model.auxiliary ? ModelInstaller.AUXILIARY_DIRECTORY : "models");
        File candidate = new File(parent, model.fileName);
        ImportedModelSelection.PROCESS_LOCK.lock();
        try (RandomAccessFile access = new RandomAccessFile(new File(filesDir, "model_install.lock"), "rw");
             FileLock ignored = access.getChannel().lock()) {
            checkStopped(handle);
            if (!candidate.exists()) return null;
            if (Files.isSymbolicLink(candidate.toPath())
                    || !parent.getCanonicalFile().equals(candidate.getCanonicalFile().getParentFile())) {
                throw new IOException("TinyASR cache is not a regular installed artifact.");
            }
            ModelInstaller.verifyStaged(candidate, model, handle::isStopped);
            return candidate;
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    private List<ModelDescriptor> resolve(Request request) {
        List<ModelDescriptor> descriptors = new ArrayList<>();
        for (Pin pin : request.pins) {
            ModelDescriptor descriptor = catalog.apply(pin.id);
            if (!pin.matches(descriptor)) return null;
            descriptors.add(descriptor);
        }
        return descriptors;
    }

    private void assertCurrent(UUID token, ModelDownloadTask.Handle handle) throws IOException {
        checkStopped(handle);
        withRecord(() -> requireCurrent(token));
    }

    private Request requireCurrent(UUID token) throws IOException {
        Request request = read();
        if (request == null || !request.token.equals(token)) throw changed();
        if (request.state == State.CANCELLED) throw new IOException("Download cancelled.");
        if (reconcileCompletion(request) != 0 || request.state == State.COMPLETE) throw changed();
        if (request.state == State.STALE || request.revision != selectionRevision.getAsLong()) {
            request.state = State.STALE;
            write(request);
            throw changed();
        }
        return request;
    }

    private IOException markStale(UUID token) throws IOException {
        withRecord(() -> {
            Request current = read();
            if (current != null && current.token.equals(token) && runnable(current)) {
                current.state = State.STALE;
                write(current);
            }
            return null;
        });
        return changed();
    }

    private static boolean runnable(Request request) {
        return request.state == State.PENDING || request.state == State.READY;
    }

    private static IOException changed() {
        return new IOException("TinyASR setup changed. Choose your languages again.");
    }

    private static void checkStopped(ModelDownloadTask.Handle handle) throws IOException {
        if (handle.isCancelled()) throw new IOException("Download cancelled.");
        if (handle.isStopped()) throw new IOException("Download interrupted. Tap Download to resume.");
    }

    private static List<Pin> pinsFor(PackCoveragePlan plan, ModelDescriptor cachedDetector) throws IOException {
        if (plan.status != PackCoveragePlan.Status.COVERED) throw changed();
        List<Pin> pins = new ArrayList<>();
        if (SpokenLanguages.needsDetector(plan.languages)) {
            ModelDescriptor detector = plan.downloads.stream().filter(model -> model.auxiliary)
                    .findFirst().orElse(cachedDetector);
            if (!isDetector(detector)) throw changed();
            pins.add(new Pin(detector, plan.downloads.contains(detector)));
        }
        for (ModelDescriptor pack : plan.packs) pins.add(new Pin(pack, plan.downloads.contains(pack)));
        return pins;
    }

    private static ModelDescriptor catalogArtifact(String id) {
        if (ModelCatalog.tinyLanguageId().id.equals(id)) return ModelCatalog.tinyLanguageId();
        if (ModelCatalog.languageId().id.equals(id)) return ModelCatalog.languageId();
        return ModelCatalog.findById(id);
    }

    private static boolean isDetector(ModelDescriptor descriptor) {
        return descriptor != null && descriptor.auxiliary && descriptor.isVerifiedDownload()
                && (ModelCatalog.tinyLanguageId().id.equals(descriptor.id)
                    || ModelCatalog.languageId().id.equals(descriptor.id));
    }

    private static boolean canReuse(Request previous, List<Pin> pins) {
        if (previous == null || previous.pins.size() != pins.size()) return false;
        for (Pin pin : pins) {
            if (previous.pins.stream().noneMatch(pin::sameArtifact)) return false;
        }
        return true;
    }

    private void discardCancelledParts(Request request) throws IOException {
        File directory = ModelDownloadTask.batchDirectory(filesDir, request.stage);
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        for (Pin pin : request.pins) {
            File part = new File(directory, pin.id + ".part");
            if (part.length() != pin.size) Files.deleteIfExists(part.toPath());
            Files.deleteIfExists(new File(directory, pin.id + ".validator").toPath());
            Files.deleteIfExists(new File(directory, pin.id + ".part.replacement.part").toPath());
        }
    }

    private void discardStage(UUID stage) {
        File directory = ModelDownloadTask.batchDirectory(filesDir, stage);
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        File[] parts = directory.listFiles();
        if (parts == null) return;
        for (File part : parts) {
            if (part.isFile()) part.delete();
        }
        directory.delete();
    }

    private void sweepOrphans(UUID stage) {
        File current = ModelDownloadTask.batchDirectory(filesDir, stage);
        File[] candidates = current.getParentFile().listFiles();
        if (candidates == null) return;
        long cutoff = System.currentTimeMillis() - ORPHAN_AGE_MILLIS;
        for (File candidate : candidates) {
            String name = candidate.getName();
            if (candidate.equals(current) || !name.startsWith("batch-") || name.length() != 42) continue;
            long changed = candidate.lastModified();
            if (changed <= 0 || changed >= cutoff) continue;
            try {
                UUID orphan = UUID.fromString(name.substring("batch-".length()));
                if (candidate.equals(ModelDownloadTask.batchDirectory(filesDir, orphan))) discardStage(orphan);
            } catch (IllegalArgumentException notAStage) {
                // Other staging entries have a different owner.
            }
        }
    }

    private <T> T withWorker(Operation<T> operation) throws IOException {
        if (WORKER_LOCK.isHeldByCurrentThread() || !WORKER_LOCK.tryLock()) throw busy();
        try (RandomAccessFile lock = new RandomAccessFile(new File(filesDir, "tinyasr_setup.worker.lock"), "rw");
             FileChannel channel = lock.getChannel(); FileLock ignored = channel.tryLock()) {
            if (ignored == null) throw busy();
            return operation.run();
        } finally {
            WORKER_LOCK.unlock();
        }
    }

    private static IOException busy() {
        return new IOException("Another TinyASR setup is already running.");
    }

    private <T> T withRecord(Operation<T> operation) throws IOException {
        REQUEST_LOCK.lock();
        try (RandomAccessFile lock = new RandomAccessFile(new File(filesDir, "tinyasr_setup.request.lock"), "rw");
             FileLock ignored = lock.getChannel().lock()) {
            return operation.run();
        } finally {
            REQUEST_LOCK.unlock();
        }
    }

    private Request read() throws IOException {
        if (!record.exists()) return null;
        if (record.length() > MAX_RECORD_BYTES) throw invalidRecord();
        try (DataInputStream input = new DataInputStream(Files.newInputStream(record.toPath()))) {
            if (input.readInt() != SCHEMA) throw invalidRecord();
            UUID token = UUID.fromString(input.readUTF());
            UUID stage = UUID.fromString(input.readUTF());
            State state = State.valueOf(input.readUTF());
            long revision = input.readLong();
            String primary = input.readUTF();
            int languageCount = input.readUnsignedByte();
            if (languageCount < 1 || languageCount > SpokenLanguages.MAX) throw invalidRecord();
            List<String> languages = new ArrayList<>();
            for (int i = 0; i < languageCount; i++) languages.add(input.readUTF());
            int count = input.readUnsignedByte();
            if (count < 1 || count > ModelGuidance.MAX_LOADED_PACKS + 1) throw invalidRecord();
            List<Pin> pins = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < count; i++) {
                Pin pin = new Pin(input);
                if (!ids.add(pin.id)) throw invalidRecord();
                pins.add(pin);
            }
            if (input.read() != -1) throw invalidRecord();
            return new Request(token, stage, revision, primary, languages, pins, state);
        } catch (IllegalArgumentException error) {
            throw invalidRecord();
        }
    }

    private void write(Request request) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(buffer)) {
            output.writeInt(SCHEMA);
            output.writeUTF(request.token.toString());
            output.writeUTF(request.stage.toString());
            output.writeUTF(request.state.name());
            output.writeLong(request.revision);
            output.writeUTF(request.primary);
            output.writeByte(request.languages.size());
            for (String language : request.languages) output.writeUTF(language);
            output.writeByte(request.pins.size());
            for (Pin pin : request.pins) pin.write(output);
        }
        if (buffer.size() > MAX_RECORD_BYTES) throw invalidRecord();
        ImportedModelSelection.writeAtomically(record, buffer.toByteArray());
    }

    private static IOException invalidRecord() {
        return new IOException("Invalid saved TinyASR setup.");
    }

    private static final class Request {
        final UUID token;
        final UUID stage;
        final long revision;
        final String primary;
        final List<String> languages;
        final List<Pin> pins;
        State state;

        Request(UUID token, UUID stage, long revision, String primary, List<String> languages,
                List<Pin> pins, State state) {
            this.token = token;
            this.stage = stage;
            this.revision = revision;
            this.primary = primary;
            this.languages = Collections.unmodifiableList(languages);
            this.pins = pins;
            this.state = state;
        }
    }

    private static final class Pin {
        final String id;
        final String name;
        final long size;
        final String digest;
        final String url;
        final String languages;
        final boolean auxiliary;
        final boolean download;

        Pin(ModelDescriptor model, boolean download) {
            id = model.id;
            name = model.fileName;
            size = model.byteSize;
            digest = model.sha256;
            url = model.downloadUrl;
            languages = String.join(",", new TreeSet<>(model.languages));
            auxiliary = model.auxiliary;
            this.download = download;
        }

        Pin(DataInputStream input) throws IOException {
            id = input.readUTF();
            name = input.readUTF();
            size = input.readLong();
            digest = input.readUTF();
            url = input.readUTF();
            languages = input.readUTF();
            auxiliary = input.readBoolean();
            download = input.readBoolean();
            if (!id.matches("[a-zA-Z0-9_-]+") || size <= 0) throw invalidRecord();
        }

        void write(DataOutputStream output) throws IOException {
            output.writeUTF(id);
            output.writeUTF(name);
            output.writeLong(size);
            output.writeUTF(digest);
            output.writeUTF(url);
            output.writeUTF(languages);
            output.writeBoolean(auxiliary);
            output.writeBoolean(download);
        }

        boolean matches(ModelDescriptor current) {
            return current != null && current.isVerifiedDownload()
                    && (current.auxiliary ? isDetector(current) : ModelGuidance.isLanguagePack(current)
                        && ModelInstaller.isSafeSpeechModelName(current.fileName)
                        && current.fileName.endsWith(ModelInstaller.PACK_EXTENSION))
                    && sameArtifact(new Pin(current, download));
        }

        boolean sameArtifact(Pin other) {
            return size == other.size && auxiliary == other.auxiliary && id.equals(other.id)
                    && name.equals(other.name) && digest.equals(other.digest) && url.equals(other.url)
                    && languages.equals(other.languages);
        }
    }

    private static final class Running {
        final File filesDir;
        final UUID token;
        final ModelDownloadTask.Handle handle;

        Running(File filesDir, UUID token, ModelDownloadTask.Handle handle) {
            this.filesDir = filesDir;
            this.token = token;
            this.handle = Objects.requireNonNull(handle);
        }

        boolean matches(File filesDir, UUID token) {
            return this.filesDir.equals(filesDir) && this.token.equals(token);
        }
    }
}
