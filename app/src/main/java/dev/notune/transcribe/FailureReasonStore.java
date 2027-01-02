package dev.notune.transcribe;

import java.util.HashMap;
import java.util.Map;

/**
 * The last failure reason per calling app, so an app that just received an error can ask why.
 * Holds only the reason and a time, never text or audio, and expires entries so it never becomes
 * a history. Android-independent: time is passed in.
 */
final class FailureReasonStore {
    static final long TTL_MS = 60_000L;
    private static final int MAX_ENTRIES = 64;

    static final class Entry {
        final RecognitionFailure.Reason reason;
        final long atMs;
        Entry(RecognitionFailure.Reason reason, long atMs) {
            this.reason = reason;
            this.atMs = atMs;
        }
    }

    private final Map<Integer, Entry> byUid = new HashMap<>();

    synchronized void record(int uid, RecognitionFailure.Reason reason, long nowMs) {
        if (uid < 0 || reason == null) return;
        if (byUid.size() >= MAX_ENTRIES && !byUid.containsKey(uid)) {
            byUid.values().removeIf(e -> nowMs - e.atMs > TTL_MS);
            if (byUid.size() >= MAX_ENTRIES) return;
        }
        byUid.put(uid, new Entry(reason, nowMs));
    }

    /** The caller's own latest reason, or null when none or older than the TTL. */
    synchronized Entry latest(int uid, long nowMs) {
        Entry e = byUid.get(uid);
        if (e == null) return null;
        // A query that sampled its clock just before a concurrent record sees age zero, not a miss.
        if (nowMs - e.atMs > TTL_MS) {
            byUid.remove(uid);
            return null;
        }
        return e;
    }

    synchronized void clear(int uid) {
        byUid.remove(uid);
    }
}
