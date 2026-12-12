package dev.notune.transcribe;

import dev.notune.transcribe.RecognitionFailure.Reason;

public final class RecognitionFailureTest {
    public static void main(String[] args) {
        // Missing or unloadable model uses the specific standard code, not the generic server one.
        check(RecognitionFailure.codeFor(Reason.NO_MODEL) == 13, "no_model code");
        check(RecognitionFailure.codeFor(Reason.MODEL_LOAD_FAILED) == 13, "load failed code");
        check(RecognitionFailure.codeFor(Reason.ENGINE_FAILED) == 4, "engine code");
        check(RecognitionFailure.codeFor(Reason.JOB_LOST) == 4, "job lost code");
        check(RecognitionFailure.codeFor(Reason.BUSY) == 8, "busy code");
        check(RecognitionFailure.codeFor(Reason.SERVICE_STOPPED) == 11, "service stopped code");
        // Every reason maps back to itself or to a safe default from its own code.
        for (Reason r : Reason.values()) {
            check(RecognitionFailure.forCode(RecognitionFailure.codeFor(r)) != null, "null for " + r);
            check(r.wire.matches("[a-z_]+"), "wire name " + r.wire);
        }
        check(RecognitionFailure.forCode(13) == Reason.NO_MODEL, "13 -> no_model");
        check(RecognitionFailure.forCode(4) == Reason.ENGINE_FAILED, "4 -> engine");
        check(RecognitionFailure.forCode(999) == Reason.UNKNOWN, "unknown code");
        check(Reason.NO_MODEL.fixableInApp && !Reason.ENGINE_FAILED.fixableInApp, "fixable flags");

        FailureReasonStore store = new FailureReasonStore();
        store.record(10123, Reason.NO_MODEL, 1000);
        check(store.latest(10123, 2000).reason == Reason.NO_MODEL, "own reason");
        check(store.latest(10456, 2000) == null, "another app saw it");
        check(store.latest(10123, 1000 + FailureReasonStore.TTL_MS + 1) == null, "stale entry kept");
        store.record(10123, Reason.BUSY, 5000);
        check(store.latest(10123, 5001).reason == Reason.BUSY, "newest wins");
        store.record(-1, Reason.BUSY, 5000);
        check(store.latest(-1, 5001) == null, "unknown uid stored");
        store.record(10123, Reason.BUSY, 9000);
        check(store.latest(10123, 8000) != null, "a record just after the query clock was dropped");
        store.clear(10123);
        check(store.latest(10123, 9001) == null, "clear kept the entry");
        System.out.println("RecognitionFailureTest passed");
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
}
