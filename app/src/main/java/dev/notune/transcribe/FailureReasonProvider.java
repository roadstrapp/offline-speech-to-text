package dev.notune.transcribe;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.SystemClock;

/**
 * Read-only answer to "why did my last request fail?" for the app that asked. A caller only ever
 * sees its own latest failure, as a content-free reason, so no permission is needed and nothing
 * about another app or any transcript is exposed. Query {@code content://<package>.failure/last};
 * no row means no recent failure.
 *
 * Columns: reason (see {@link RecognitionFailure.Reason#wire}), fixable_in_app (1 when opening
 * this app can resolve it), model_installed (1/0), age_ms.
 */
public final class FailureReasonProvider extends ContentProvider {
    static final FailureReasonStore STORE = new FailureReasonStore();
    static final String[] COLUMNS = {"reason", "fixable_in_app", "model_installed", "age_ms"};

    /** Used by the service; monotonic so wall-clock changes cannot revive or hide an entry. */
    static void record(int uid, RecognitionFailure.Reason reason) {
        STORE.record(uid, reason, SystemClock.elapsedRealtime());
    }

    /** A new request from this app supersedes its earlier failure, so a stale reason is never reused. */
    static void clear(int uid) {
        STORE.clear(uid);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
            String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(COLUMNS);
        long now = SystemClock.elapsedRealtime();
        FailureReasonStore.Entry entry = STORE.latest(Binder.getCallingUid(), now);
        if (entry == null || getContext() == null) return cursor;
        boolean installed = SpeechModelInventory.hasUsableModel(
                getContext().getFilesDir(), BuildConfig.HAS_BUNDLED_MODEL);
        cursor.addRow(new Object[] {
                entry.reason.wire,
                entry.reason.fixableInApp ? 1 : 0,
                installed ? 1 : 0,
                Math.max(0L, now - entry.atMs),
        });
        return cursor;
    }

    @Override public String getType(Uri uri) { return "vnd.android.cursor.item/vnd.offlinespeech.failure"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}
