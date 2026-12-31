package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/** Serializes immutable model installation and atomic active-pointer changes across processes. */
final class ModelInstaller {
    /** Where {@linkplain ModelDescriptor#auxiliary auxiliary} models live, under filesDir. */
    static final String AUXILIARY_DIRECTORY = "aux-models";

    static final class StagedIntegrityException extends IOException {
        StagedIntegrityException() { super("staged model failed integrity verification"); }
    }

    private ModelInstaller() {}

    static String installVerified(File filesDir, File staged, ModelDescriptor descriptor)
            throws IOException {
        return installVerified(filesDir, staged, descriptor, () -> false);
    }

    static String installVerified(File filesDir, File staged, ModelDescriptor descriptor,
                                  BooleanSupplier cancelled) throws IOException {
        return placeAndActivate(filesDir, staged, descriptor, cancelled);
    }

    static String resumeInstalledPack(File filesDir, ModelDescriptor descriptor,
                                      BooleanSupplier cancelled) throws IOException {
        return placeAndActivate(filesDir, null, descriptor, cancelled);
    }

    static boolean hasInstalledPackBytes(File filesDir, ModelDescriptor descriptor) {
        File file = packCacheCandidate(filesDir, descriptor);
        if (file == null) return false;
        try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            gate.read();
            return hasMatchingSize(file, descriptor);
        } catch (IOException unavailable) {
            return false;
        }
    }

    static boolean hasInstalledPackBytesAfterRecovery(File filesDir, ModelDescriptor descriptor) throws IOException {
        File file = packCacheCandidate(filesDir, descriptor);
        if (file == null) return false;
        return PackActivation.withRecoveredGate(filesDir, gate -> {
            gate.read();
            return hasMatchingSize(file, descriptor);
        });
    }

    private static File packCacheCandidate(File filesDir, ModelDescriptor descriptor) {
        if (descriptor == null || descriptor.auxiliary || !descriptor.isVerifiedDownload()
                || !ModelGuidance.isLanguagePack(descriptor) || !isSafeSpeechModelName(descriptor.fileName)) return null;
        return new File(new File(filesDir, "models"), descriptor.fileName);
    }

    private static boolean hasMatchingSize(File file, ModelDescriptor descriptor) {
        return file.isFile() && file.length() == descriptor.byteSize;
    }

    static void verifyStaged(File staged, ModelDescriptor descriptor, BooleanSupplier cancelled)
            throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(staged.toPath(), BasicFileAttributes.class);
        if (!attributes.isRegularFile()) throw new IOException("staged model is missing");
        long size = attributes.size();
        String digest = size == descriptor.byteSize ? sha256(staged, cancelled) : null;
        if (!ModelDownloadPolicy.acceptArtifact(size, digest, descriptor)) {
            throw new StagedIntegrityException();
        }
    }

    private static String placeAndActivate(File filesDir, File staged, ModelDescriptor descriptor,
                                           BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        if (descriptor == null || !descriptor.isVerifiedDownload()
                || !(isSafeSpeechModelName(descriptor.fileName)
                    || descriptor.auxiliary && isSafeArchiveName(descriptor.fileName))) {
            throw new IOException("verified model descriptor is invalid");
        }
        boolean pack = !descriptor.auxiliary && ModelGuidance.isLanguagePack(descriptor);
        if (staged == null && !pack) throw new IOException("Only a language pack can be resumed from its destination.");
        if (staged != null) verifyStaged(staged, descriptor, cancelled);
        checkCancelled(cancelled);
        File modelsDir = new File(filesDir, descriptor.auxiliary ? AUXILIARY_DIRECTORY : "models");
        if (!modelsDir.isDirectory() && !modelsDir.mkdirs()) {
            throw new IOException("model directory is unavailable");
        }
        ImportedModelSelection.PROCESS_LOCK.lock();
        try {
            File lockFile = new File(filesDir, "model_install.lock");
            try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
                 FileChannel lockChannel = lockAccess.getChannel();
                 FileLock ignored = lockChannel.lock()) {
                checkCancelled(cancelled);
                // Rollback can return an apparently installed destination to batch staging.
                if (TinyAsrPublication.hasPending(filesDir)) {
                    try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                        PackActivation.recoverWhileLocked(filesDir, gate);
                    }
                }
                File destination = new File(modelsDir, descriptor.fileName);
                boolean same = destination.isFile() && destination.length() == descriptor.byteSize
                        && descriptor.sha256.equalsIgnoreCase(sha256(destination, cancelled));
                try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                    PackActivation.recoverWhileLocked(filesDir, gate);
                    return publishWhileLocked(filesDir, gate, staged, descriptor, destination, pack, same, cancelled);
                }
            }
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    private static String publishWhileLocked(File filesDir, SelectionRevision.Gate gate,
                                             File staged, ModelDescriptor descriptor,
                                             File destination, boolean pack, boolean same,
                                             BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        PackSetup languages = PackSetup.atInstall(filesDir, descriptor);
        boolean recorded = same && VerifiedModelProvenance.isVerified(filesDir, destination, descriptor);
        if (same) {
            if (staged != null) Files.deleteIfExists(staged.toPath());
        } else {
            if (destination.exists() && !descriptor.auxiliary) {
                throw new IOException("A different model already uses this filename. Remove it and retry.");
            }
            if (staged == null) throw new IOException("Downloaded pack is missing. Tap Download to retry.");
            if (!CleanupPack.FILE_NAME.equals(descriptor.fileName)) gate.advance();
            try {
                Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        try {
            if (!recorded) {
                if (same && !CleanupPack.FILE_NAME.equals(descriptor.fileName)) gate.advance();
                VerifiedModelProvenance.markVerified(filesDir, destination, descriptor);
            }
            if (!descriptor.auxiliary) {
                if (pack) checkCancelled(cancelled);
                if (languages == null) PackActivation.setModelWhileLocked(filesDir, gate, destination.getName());
                else languages.activateWhileLocked(filesDir, gate, destination.getName());
            }
        } catch (IOException failure) {
            if (pack && !same) restoreStagedPack(filesDir, staged, destination, failure);
            throw failure;
        }
        if (pack) {
            try {
                PackSetup.forget(filesDir, descriptor);
            } catch (IOException ignoredCleanup) {
                // Activation already committed. Stale choices are swept with other staging files.
            }
        }
        return destination.getName();
    }

    private static void restoreStagedPack(File filesDir, File staged, File destination, IOException failure) {
        try {
            Files.move(destination.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING);
            VerifiedModelProvenance.forget(filesDir, destination.getName());
        } catch (IOException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
    }

    static final String PACK_EXTENSION = ".tzf.gz";
    private static final int MAX_IMPORT_NAME = 200;

    /**
     * Any speech model the app may hold: an imported or downloaded GGUF, or a downloaded language pack.
     * No length limit, because earlier versions could add a number to an import name of the greatest length.
     */
    static boolean isSafeSpeechModelName(String name) {
        return isSafeName(name, ".gguf") || isSafeName(name, PACK_EXTENSION);
    }

    /** A name offered for a new import. */
    static boolean isSafeModelName(String name) {
        return isSafeName(name, ".gguf") && name.length() <= MAX_IMPORT_NAME;
    }

    /** Auxiliary downloads may be a pinned zip archive (cleanup pack) or gzipped binary (tinylid). */
    static boolean isSafeArchiveName(String name) {
        return isSafeName(name, ".zip") || isSafeName(name, ".bin.gz");
    }

    private static boolean isSafeName(String name, String extension) {
        return name != null && name.equals(name.trim())
                && name.toLowerCase(Locale.ROOT).endsWith(extension)
                && new File(name).getName().equals(name)
                && name.indexOf('\0') < 0;
    }

    static String installImported(File filesDir, File staged, String requestedName)
            throws IOException {
        if (!staged.isFile() || !isSafeModelName(requestedName)) {
            throw new IOException("invalid staged model");
        }
        File modelsDir = new File(filesDir, "models");
        if (!modelsDir.isDirectory() && !modelsDir.mkdirs()) {
            throw new IOException("model directory is unavailable");
        }
        ImportedModelSelection.PROCESS_LOCK.lock();
        try {
            File lockFile = new File(filesDir, "model_install.lock");
            try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
                 FileChannel lockChannel = lockAccess.getChannel();
                 FileLock ignored = lockChannel.lock();
                 SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
                PackActivation.recoverWhileLocked(filesDir, gate);
                File destination = uniqueDestination(modelsDir, requestedName);
                gate.advance();
                try {
                    Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(staged.toPath(), destination.toPath());
                }
                VerifiedModelProvenance.forget(filesDir, destination.getName());
                PackActivation.setModelWhileLocked(filesDir, gate, destination.getName());
                return destination.getName();
            }
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    /** Remove the file and its verification receipt at a new inventory revision. */
    static void remove(File filesDir, String fileName) throws IOException {
        if (!isSafeSpeechModelName(fileName)) throw new IOException("Invalid model filename");
        ImportedModelSelection.PROCESS_LOCK.lock();
        try (RandomAccessFile lock = new RandomAccessFile(new File(filesDir, "model_install.lock"), "rw");
             FileChannel channel = lock.getChannel();
             FileLock ignored = channel.lock();
             SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            PackActivation.recoverWhileLocked(filesDir, gate);
            File model = new File(new File(filesDir, "models"), fileName);
            if (!model.isFile()) throw new IOException("The model is no longer installed.");
            gate.advance();
            Files.delete(model.toPath());
            try {
                VerifiedModelProvenance.forget(filesDir, fileName);
            } catch (IOException ignoredCleanup) {
                // A receipt on its own cannot verify a missing model.
            }
        } finally {
            ImportedModelSelection.PROCESS_LOCK.unlock();
        }
    }

    private static File uniqueDestination(File directory, String requestedName) throws IOException {
        File first = new File(directory, requestedName);
        if (!first.exists()) return first;
        int dot = requestedName.toLowerCase(Locale.ROOT).lastIndexOf(".gguf");
        String stem = dot > 0 ? requestedName.substring(0, dot) : requestedName;
        for (int suffix = 2; suffix < 1000; suffix++) {
            // A numbered name stays within the import limit, so its receipt name still fits on disk.
            String ending = "-" + suffix + ".gguf";
            int kept = Math.min(stem.length(), MAX_IMPORT_NAME - ending.length());
            if (Character.isHighSurrogate(stem.charAt(kept - 1))) kept--;
            File candidate = new File(directory, stem.substring(0, kept) + ending);
            if (!candidate.exists()) return candidate;
        }
        throw new IOException("too many models use this filename");
    }

    private static String sha256(File file, BooleanSupplier cancelled) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[1024 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    checkCancelled(cancelled);
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest.digest()) {
                result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 is unavailable", impossible);
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) throw new IOException("Download cancelled.");
    }
}
