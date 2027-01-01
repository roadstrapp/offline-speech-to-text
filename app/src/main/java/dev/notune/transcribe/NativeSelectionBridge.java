package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/** Entry point for the short model selection gate used by native readers. */
final class NativeSelectionBridge {
    private NativeSelectionBridge() {}

    static Guard enter(String directory) throws IOException {
        return enter(new File(directory));
    }

    static Guard enter(File filesDir) throws IOException {
        SelectionRevision.Gate selection = SelectionRevision.enter(filesDir);
        try {
            return new Guard(filesDir, selection, selection.read().revision);
        } catch (IOException | RuntimeException | Error failure) {
            try { selection.close(); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static boolean isLoaded(File filesDir, long revision) {
        try (Guard selection = enter(filesDir)) {
            return selection.revision == revision && isLoadedAtRevision(revision);
        } catch (IOException | RuntimeException | UnsatisfiedLinkError unavailable) {
            return false;
        }
    }

    private static native boolean isLoadedAtRevision(long revision);

    private static native String[] readTinyAsrRoutes(String directory, Guard guard) throws IOException;

    static final class Guard implements AutoCloseable {
        private static final int VERIFIED = 0;
        private static final int MISSING = 1;
        private static final int UNVERIFIED = 2;

        private final File filesDir;
        private final SelectionRevision.Gate selection;
        final long revision;

        private Guard(File filesDir, SelectionRevision.Gate selection, long revision) {
            this.filesDir = filesDir;
            this.selection = selection;
            this.revision = revision;
        }

        /** Committed pack names followed by the detector slot, empty when files are missing, null for legacy. */
        String[] tinyAsrRoutes() throws IOException {
            File record = new File(filesDir, TinyAsrPublication.ACTIVE_SELECTION);
            if (Files.notExists(record.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
            try {
                return readTinyAsrRoutes(filesDir.getPath(), this);
            } catch (UnsatisfiedLinkError unavailable) {
                throw new IOException("Cannot check the TinyASR selection", unavailable);
            }
        }

        /** Called by native capture while this guard still owns the selection gate. */
        int carriedReceiptState(String packNames, String detectorName) {
            int state = VERIFIED;
            for (String name : packNames.split(",", -1)) {
                ModelDescriptor pack = ModelCatalog.findByFileName(name);
                if (pack == null || !ModelGuidance.isLanguagePack(pack)) return UNVERIFIED;
                state = Math.max(state, receiptState(pack));
            }
            if (detectorName.isEmpty()) return state;
            ModelDescriptor detector = ModelCatalog.tinyLanguageId();
            if (!detector.fileName.equals(detectorName)) detector = ModelCatalog.languageId();
            if (!detector.fileName.equals(detectorName)) return UNVERIFIED;
            return Math.max(state, receiptState(detector));
        }

        private int receiptState(ModelDescriptor model) {
            String directory = model.auxiliary ? ModelInstaller.AUXILIARY_DIRECTORY : "models";
            File artifact = new File(new File(filesDir, directory), model.fileName);
            if (Files.notExists(artifact.toPath(), LinkOption.NOFOLLOW_LINKS)) return MISSING;
            return Files.isRegularFile(artifact.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && VerifiedModelProvenance.isVerified(filesDir, artifact, model)
                    ? VERIFIED : UNVERIFIED;
        }

        @Override public void close() throws IOException {
            selection.close();
        }
    }
}
