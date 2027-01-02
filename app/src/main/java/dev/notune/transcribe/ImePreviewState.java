package dev.notune.transcribe;

/** Main-thread admission for display-only snapshots. */
final class ImePreviewState {
    static final String SETTING = "ime_live_preview";
    private long nextId;
    private long activeId;
    private int latestRevision;

    long begin() {
        activeId = ++nextId;
        latestRevision = -1;
        return activeId;
    }

    boolean matches(long id) {
        return id != 0 && id == activeId;
    }

    boolean accept(long id, int revision) {
        if (!matches(id) || revision <= latestRevision) return false;
        latestRevision = revision;
        return true;
    }

    boolean end() {
        if (activeId == 0) return false;
        activeId = 0;
        return true;
    }
}
