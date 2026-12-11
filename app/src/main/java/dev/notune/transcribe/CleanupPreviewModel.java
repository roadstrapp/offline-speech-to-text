package dev.notune.transcribe;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;

/** Exact bundled experimental weights. No network or selectable speech-model state. */
final class CleanupPreviewModel {
    private static final String[] NAMES = {"cleanup_tagger_v3.int8.onnx", "runtime.json", "tokenizer.json"};
    private static final long[] SIZES = {32565924, 57391, 3584171};
    private static final String[] SHA = {
        "432c7dcecd4e28af0f6a54af746636ba760f087ccdd08b239cd8485c68e927b7",
        "257880bae3920c19d96a77b5e81ed3024762b5f26c0d88775b7bc529e80b4d3c",
        "688b8465db1b50e35d32988347ece2923244b57f4f00db0dffde1b51940ffcbe"
    };
    private static boolean loaded;
    private static File folder;

    private CleanupPreviewModel() { }

    static synchronized String clean(Context context, String text, boolean parakeet) throws Exception {
        if (!BuildConfig.HAS_CLEANUP_PREVIEW) throw new IOException("Preview disabled");
        if (!loaded) {
            File dir = new File(context.getCacheDir(), "cleanup-preview-v3");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Model directory unavailable");
            for (int i = 0; i < NAMES.length; i++) install(context, dir, i);
            System.loadLibrary("ostt_cleanup_preview");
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

    private static void install(Context context, File dir, int i) throws Exception {
        File target = new File(dir, NAMES[i]);
        if (target.isFile() && target.length() == SIZES[i]) {
            try (InputStream in = Files.newInputStream(target.toPath())) {
                if (SHA[i].equals(hash(in, null, SIZES[i]))) return;
            }
        }
        File temp = File.createTempFile("asset-", ".part", dir);
        try {
            try (InputStream in = context.getAssets().open("cleanup-v3/" + NAMES[i]);
                 FileOutputStream out = new FileOutputStream(temp)) {
                if (!SHA[i].equals(hash(in, out, SIZES[i]))) throw new IOException("Model integrity mismatch");
                out.getFD().sync();
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            temp.delete();
        }
    }

    private static String hash(InputStream in, FileOutputStream out, long expected) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[32768];
        long count = 0;
        for (int n; (n = in.read(buffer)) != -1; ) {
            count += n;
            if (count > expected) throw new IOException("Unexpected model size");
            digest.update(buffer, 0, n);
            if (out != null) out.write(buffer, 0, n);
        }
        if (count != expected) throw new IOException("Unexpected model size");
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(Character.forDigit((b >>> 4) & 15, 16))
                .append(Character.forDigit(b & 15, 16));
        return hex.toString();
    }

    static synchronized void release() {
        if (loaded) {
            try { releaseNative(); } finally { loaded = false; folder = null; }
        }
    }

    private static native void releaseNative();
    private static native String cleanNative(String modelDir, String text, boolean parakeet, String protectedTerms);
}
