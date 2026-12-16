package dev.notune.transcribe;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/**
 * Runs the downloaded cleanup pack. The runtime library and weights come only from
 * {@link CleanupPack}; nothing here is bundled in the APK or touches the network.
 */
final class CleanupPreviewModel {
    private static boolean libraryLoaded;
    private static boolean loaded;
    private static File folder;

    private CleanupPreviewModel() { }

    static synchronized String clean(Context context, String text, boolean parakeet) throws Exception {
        if (!loaded) {
            File filesDir = context.getFilesDir();
            // Check every file, including the library, before the process maps any of it.
            CleanupPack.verify(filesDir);
            File dir = CleanupPack.directory(filesDir);
            if (!libraryLoaded) {
                System.load(new File(dir, CleanupPack.LIBRARY).getAbsolutePath());
                libraryLoaded = true;
            }
            folder = dir;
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
