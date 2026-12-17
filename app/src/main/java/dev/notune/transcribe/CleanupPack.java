package dev.notune.transcribe;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The optional AI cleanup runtime and model. It is never bundled in the APK: the user
 * downloads one archive pinned here by SHA-256 (built by tools/cleanup-pack), and every
 * file is checked again before the native library is loaded.
 */
final class CleanupPack {
    static final String FILE_NAME = "ostt-cleanup-pack-v1.zip";
    static final long BYTE_SIZE = 34782599L;
    static final String SHA256 = "4178ceaa9a9583784a24f70c3514ca28722af25c3c2bf2200b531258a526fac5";
    static final String LIBRARY = "libostt_cleanup_preview.so";
    private static final String DIRECTORY = "cleanup-v1";
    private static final String SOURCE_URL =
            "https://github.com/anomalyco/hex/releases/tag/model-cleanup-tagger-3";

    // Archive entries from tools/cleanup-pack/assemble.py; values match pack-manifest.json.
    private static final String[] NAMES = {
        LIBRARY,
        "cleanup_tagger_v3.int8.onnx",
        "runtime.json",
        "tokenizer.json",
        "LICENSE-HEX",
        "LICENSE-model-APACHE-2.0",
        "MODEL-NOTICE",
    };
    private static final long[] SIZES = {28236416L, 32565924L, 57391L, 3584171L, 1076L, 11358L, 430L};
    private static final String[] SHA = {
        "0d0099386e656976dd440f48adad3dd41d51c8890a5b4bb1c724171390dff2f7",
        "432c7dcecd4e28af0f6a54af746636ba760f087ccdd08b239cd8485c68e927b7",
        "257880bae3920c19d96a77b5e81ed3024762b5f26c0d88775b7bc529e80b4d3c",
        "688b8465db1b50e35d32988347ece2923244b57f4f00db0dffde1b51940ffcbe",
        "0c267f186f600c6f4d9d229d1792861361f2c433cfb23054fece61f227006344",
        "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
        "f8d0697515f8e9413953968391f5a1dc7fbba236d1c91cf5749194d695eb821b",
    };

    static final ModelDescriptor DESCRIPTOR = new ModelDescriptor(
            "cleanup-pack-v1", "AI cleanup preview", "token-tagger", "tract-onnx",
            FILE_NAME, BYTE_SIZE, SHA256, "https://blossom.primal.net/" + SHA256 + ".zip",
            SOURCE_URL, "Apache-2.0", SOURCE_URL,
            Collections.singleton("arm64-v8a"), false, false, Collections.singleton("en"),
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            0L, 4L * BYTE_SIZE, ModelDescriptor.Provenance.EXACT_PINNED, true);

    private CleanupPack() { }

    static File directory(File filesDir) {
        return new File(new File(filesDir, ModelInstaller.AUXILIARY_DIRECTORY), DIRECTORY);
    }

    private static File archive(File filesDir) {
        return new File(new File(filesDir, ModelInstaller.AUXILIARY_DIRECTORY), FILE_NAME);
    }

    /** Read on a worker so a recreated preview waits for any ongoing install or removal. */
    static synchronized boolean isInstalled(File filesDir) {
        File dir = directory(filesDir);
        for (int i = 0; i < NAMES.length; i++) {
            File file = new File(dir, NAMES[i]);
            if (!file.isFile() || file.length() != SIZES[i]) return false;
        }
        return true;
    }

    /** Throws unless every installed file matches its pinned size and digest. */
    static synchronized void verify(File filesDir) throws IOException {
        File dir = directory(filesDir);
        for (int i = 0; i < NAMES.length; i++) {
            File file = new File(dir, NAMES[i]);
            if (!file.isFile() || file.length() != SIZES[i]) {
                throw new IOException("AI cleanup download is missing or incomplete");
            }
            try (InputStream in = Files.newInputStream(file.toPath())) {
                if (!SHA[i].equals(copy(in, null, SIZES[i], () -> false))) {
                    throw new IOException("AI cleanup download failed verification");
                }
            }
        }
    }

    /**
     * Unpacks the verified download into its own folder and deletes the archive.
     * Runs on the download thread after {@link ModelInstaller} checked the archive digest.
     */
    static void installDownloaded(File filesDir) throws IOException {
        installDownloaded(filesDir, () -> false);
    }

    static void installDownloaded(File filesDir, BooleanSupplier cancelled) throws IOException {
        File zip = archive(filesDir);
        try {
            installArchive(filesDir, zip, cancelled);
        } finally {
            Files.deleteIfExists(zip.toPath());
            VerifiedModelProvenance.forget(filesDir, FILE_NAME);
        }
    }

    /** Checks the archive digest, then extracts only the pinned entries atomically. */
    private static synchronized void installArchive(File filesDir, File zip,
                                                     BooleanSupplier cancelled) throws IOException {
        if (zip.length() != BYTE_SIZE) throw new IOException("AI cleanup download has the wrong size");
        try (InputStream in = Files.newInputStream(zip.toPath())) {
            if (!SHA256.equals(copy(in, null, BYTE_SIZE, cancelled))) {
                throw new IOException("AI cleanup download failed verification");
            }
        }
        unpack(zip, directory(filesDir), NAMES, SIZES, SHA, cancelled);
    }

    /**
     * Replaces {@code dir} with exactly the named entries of {@code zip}, each checked
     * against its size and digest, or leaves {@code dir} untouched on any failure.
     */
    static void unpack(File zip, File dir, String[] names, long[] sizes, String[] sha)
            throws IOException {
        unpack(zip, dir, names, sizes, sha, () -> false);
    }

    static void unpack(File zip, File dir, String[] names, long[] sizes, String[] sha,
                       BooleanSupplier cancelled) throws IOException {
        File parent = dir.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Private storage is unavailable");
        File[] stale = parent.listFiles((d, name) -> name.startsWith(".cleanup-"));
        if (stale != null) for (File old : stale) deleteTree(old);
        File staging = Files.createTempDirectory(parent.toPath(), ".cleanup-").toFile();
        try {
            try (ZipFile archive = new ZipFile(zip)) {
                Set<String> expected = new HashSet<>();
                Collections.addAll(expected, names);
                Enumeration<? extends ZipEntry> entries = archive.entries();
                int count = 0;
                while (entries.hasMoreElements()) {
                    if (!expected.contains(entries.nextElement().getName())) {
                        throw new IOException("AI cleanup download has unexpected contents");
                    }
                    count++;
                }
                if (count != names.length) throw new IOException("AI cleanup download is incomplete");
                for (int i = 0; i < names.length; i++) {
                    File target = new File(staging, names[i]);
                    try (InputStream in = archive.getInputStream(archive.getEntry(names[i]));
                         FileOutputStream out = new FileOutputStream(target)) {
                        if (!sha[i].equals(copy(in, out, sizes[i], cancelled))) {
                            throw new IOException("AI cleanup download failed verification");
                        }
                        out.getFD().sync();
                    }
                    // Loaded code and weights stay read-only, as Android expects for loaded files.
                    if (!target.setReadOnly()) throw new IOException("Private storage is unavailable");
                }
            }
            // Once replacement starts, finish it even if the dialog closes.
            checkCancelled(cancelled);
            deleteTree(dir);
            try {
                Files.move(staging.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(staging.toPath(), dir.toPath());
            }
        } finally {
            deleteTree(staging);
        }
    }

    /** Deletes the download. A library already loaded stays mapped until the process ends. */
    static synchronized void remove(File filesDir, File cacheDir) throws IOException {
        deleteTree(directory(filesDir));
        Files.deleteIfExists(archive(filesDir).toPath());
        VerifiedModelProvenance.forget(filesDir, FILE_NAME);
        ModelDownloadTask.discardStagedDownload(filesDir, DESCRIPTOR);
        deleteLegacyCache(cacheDir);
    }

    /** 0.31 to 0.36 unpacked bundled weights into the cache; nothing uses them now. */
    static void deleteLegacyCache(File cacheDir) {
        try {
            deleteTree(new File(cacheDir, "cleanup-preview-v3"));
        } catch (IOException ignored) {
            // The system clears the cache directory under storage pressure anyway.
        }
    }

    static void deleteTree(File file) throws IOException {
        if (!file.exists()) return;
        File[] children = file.isDirectory() ? file.listFiles() : null;
        if (children != null) for (File child : children) deleteTree(child);
        Files.deleteIfExists(file.toPath());
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) throw new IOException("AI cleanup download cancelled");
    }

    private static String copy(InputStream in, FileOutputStream out, long expected,
                               BooleanSupplier cancelled) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 is unavailable", impossible);
        }
        byte[] buffer = new byte[65536];
        long count = 0;
        for (int n; (n = in.read(buffer)) != -1; ) {
            checkCancelled(cancelled);
            count += n;
            if (count > expected) throw new IOException("AI cleanup download has the wrong size");
            digest.update(buffer, 0, n);
            if (out != null) out.write(buffer, 0, n);
        }
        if (count != expected) throw new IOException("AI cleanup download has the wrong size");
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) {
            hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }
}
