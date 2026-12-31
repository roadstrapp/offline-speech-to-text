package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;

/** Entry point for the short model selection gate used by native readers. */
final class NativeSelectionBridge {
    private NativeSelectionBridge() {}

    static Guard enter(String directory) throws IOException {
        return enter(new File(directory));
    }

    static Guard enter(File filesDir) throws IOException {
        SelectionRevision.Gate selection = SelectionRevision.enter(filesDir);
        try {
            if (TinyAsrPublication.hasPending(filesDir)) {
                throw new IOException("Model selection recovery is pending");
            }
            return new Guard(selection, selection.read().revision);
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

    static final class Guard implements AutoCloseable {
        private final SelectionRevision.Gate selection;
        final long revision;

        private Guard(SelectionRevision.Gate selection, long revision) {
            this.selection = selection;
            this.revision = revision;
        }

        @Override public void close() throws IOException {
            selection.close();
        }
    }
}
