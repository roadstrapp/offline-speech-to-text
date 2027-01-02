package dev.notune.transcribe;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/** Runs the signed app library with verified, locally installed model data. */
final class CleanupPreviewModel {
    private static boolean loaded;
    private static File folder;

    private CleanupPreviewModel() { }

    static synchronized String clean(Context context, String text, boolean parakeet) throws Exception {
        if (!loaded) {
            File filesDir = context.getFilesDir();
            CleanupPack.verify(filesDir);
            System.loadLibrary("ostt_cleanup_preview");
            folder = CleanupPack.directory(filesDir);
            loaded = true;
        }
        return cleanNative(folder.getAbsolutePath(), text, parakeet, loadProtectedTerms(context));
    }

    private static String loadProtectedTerms(Context context) {
        try {
            CustomTerms.Parsed parsed = CustomTerms.read(context.getFilesDir());
            return parsed.storedText == null ? "" : parsed.storedText;
        } catch (IOException | CustomTerms.InvalidTermsException ignored) {
            return "";
        }
    }

    static synchronized void release() {
        if (loaded) {
            try { releaseNative(); } finally { loaded = false; folder = null; }
        }
    }

    private static native void releaseNative();
    private static native String cleanNative(String modelDir, String text, boolean parakeet, String protectedTerms);
}
