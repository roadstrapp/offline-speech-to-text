package dev.notune.transcribe;

/** Last-resort process-memory copy used only when private file staging fails. */
final class EmergencyTranscriptBuffer {
    static final class Record {
        final String text;

        private Record(String text) {
            this.text = text;
        }
    }

    private static Record pending;

    private EmergencyTranscriptBuffer() { }

    static synchronized boolean putIfEmpty(String text) {
        if (pending != null || text == null || text.trim().isEmpty()) return false;
        pending = new Record(text);
        return true;
    }

    static synchronized Record peek() {
        return pending;
    }

    static synchronized PendingTranscriptFiles.ClearResult clear(Record observed) {
        if (pending != null && pending != observed) {
            return PendingTranscriptFiles.ClearResult.CHANGED;
        }
        pending = null;
        return PendingTranscriptFiles.ClearResult.CLEARED;
    }
}
