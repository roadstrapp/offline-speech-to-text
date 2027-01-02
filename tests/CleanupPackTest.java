package dev.notune.transcribe;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Executable tests for unpacking the optional AI cleanup download. */
public final class CleanupPackTest {
    private static final byte[] LIB = "library".getBytes(StandardCharsets.UTF_8);
    private static final byte[] MODEL = "model weights".getBytes(StandardCharsets.UTF_8);
    private static final String[] NAMES = {"lib.so", "model.onnx"};

    public static void main(String[] args) throws Exception {
        unpacksExactlyThePinnedFilesReadOnly();
        rejectedArchivesLeaveTheInstalledPackUntouched();
        cancellationDiscardsStagingAndAllowsRetry();
        descriptorIsAPinnedAuxiliaryArchive();
    }

    private static void unpacksExactlyThePinnedFilesReadOnly() throws Exception {
        Path root = Files.createTempDirectory("ostt-cleanup-pack");
        File zip = zip(root, new String[] {"model.onnx", "lib.so"}, new byte[][] {MODEL, LIB});
        File dir = root.resolve("aux-models/cleanup-v1").toFile();
        CleanupPack.unpack(zip, dir, NAMES, sizes(), digests());
        assertTrue(Files.readString(dir.toPath().resolve("lib.so")).equals("library")
                        && Files.readString(dir.toPath().resolve("model.onnx")).equals("model weights"),
                "each pinned entry is unpacked with its exact bytes");
        assertTrue(!new File(dir, "lib.so").canWrite() && !new File(dir, "model.onnx").canWrite(),
                "unpacked code and weights are read-only");
        assertTrue(leftovers(dir.getParentFile()) == 0, "no staging folder survives success");

        // Reinstalling over a read-only pack replaces it.
        CleanupPack.unpack(zip, dir, NAMES, sizes(), digests());
        assertTrue(new File(dir, "lib.so").isFile(), "a second install replaces the first");
        CleanupPack.deleteTree(dir);
        assertTrue(!dir.exists(), "removal deletes read-only files");
    }

    private static void rejectedArchivesLeaveTheInstalledPackUntouched() throws Exception {
        Path root = Files.createTempDirectory("ostt-cleanup-pack-reject");
        File dir = root.resolve("aux-models/cleanup-v1").toFile();
        CleanupPack.unpack(zip(root, NAMES, new byte[][] {LIB, MODEL}), dir, NAMES, sizes(), digests());

        expectRejected(zip(root, new String[] {"lib.so", "model.onnx", "extra.so"},
                new byte[][] {LIB, MODEL, LIB}), dir, "an unexpected entry");
        expectRejected(zip(root, new String[] {"lib.so"}, new byte[][] {LIB}), dir, "a missing entry");
        expectRejected(zip(root, NAMES, new byte[][] {LIB, "model weightz".getBytes(
                StandardCharsets.UTF_8)}), dir, "a changed entry");
        expectRejected(zip(root, NAMES, new byte[][] {LIB, "model".getBytes(
                StandardCharsets.UTF_8)}), dir, "a truncated entry");
        expectRejected(zip(root, new String[] {"../lib.so", "model.onnx"},
                new byte[][] {LIB, MODEL}), dir, "a path outside the folder");
        assertTrue(Files.readString(dir.toPath().resolve("model.onnx")).equals("model weights"),
                "rejected archives keep the installed pack");
        assertTrue(leftovers(dir.getParentFile()) == 0, "no staging folder survives failure");
    }

    private static void cancellationDiscardsStagingAndAllowsRetry() throws Exception {
        Path root = Files.createTempDirectory("ostt-cleanup-pack-cancel");
        File zip = zip(root, NAMES, new byte[][] {LIB, MODEL});
        File dir = root.resolve("aux-models/cleanup-v1").toFile();
        for (boolean replacing : new boolean[] {false, true}) {
            if (replacing) {
                Files.createDirectories(dir.toPath());
                Files.writeString(dir.toPath().resolve("lib.so"), "old");
            }
            try {
                CleanupPack.unpack(zip, dir, NAMES, sizes(), digests(), () -> {
                    File[] stages = dir.getParentFile().listFiles((d, n) -> n.startsWith(".cleanup-"));
                    if (stages == null || stages.length != 1) return false;
                    // Cancel during extraction, then at the last check before replacement.
                    return replacing ? new File(stages[0], "model.onnx").length() == MODEL.length
                            : new File(stages[0], "lib.so").length() == LIB.length;
                });
                throw new AssertionError("cancelled install succeeded");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("cancelled"), "cancel stopped the install");
            }
            assertTrue(leftovers(dir.getParentFile()) == 0, "cancel removes staged files");
            assertTrue(replacing ? Files.readString(dir.toPath().resolve("lib.so")).equals("old")
                    : !dir.exists(), "cancel preserves previous state");
        }
        CleanupPack.unpack(zip, dir, NAMES, sizes(), digests());
        assertTrue(new File(dir, "model.onnx").length() == MODEL.length, "retry succeeds");
    }

    private static void descriptorIsAPinnedAuxiliaryArchive() throws Exception {
        ModelDescriptor pack = CleanupPack.DESCRIPTOR;
        assertTrue(pack.auxiliary && ModelInstaller.isSafeArchiveName(pack.fileName),
                "the pack downloads as an auxiliary archive");
        assertTrue(pack.isVerifiedDownload() && pack.sha256.equals(CleanupPack.SHA256)
                        && pack.byteSize == CleanupPack.BYTE_SIZE,
                "the pack is pinned by size and digest");
        assertTrue(pack.downloadUrl.equals("https://blossom.primal.net/" + pack.sha256 + ".zip"),
                "the URL is the content address of the pinned digest");
        ModelDownloadTask.requireAllowedHttps(new java.net.URL(pack.downloadUrl));
        assertTrue(pack.minimumFreeBytes >= 2 * pack.byteSize,
                "free space covers the archive and its unpacked files");
    }

    private static void expectRejected(File zip, File dir, String what) throws Exception {
        try {
            CleanupPack.unpack(zip, dir, NAMES, sizes(), digests());
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("accepted " + what);
    }

    private static int leftovers(File parent) {
        String[] names = parent.list((d, name) -> name.startsWith(".cleanup-"));
        return names == null ? 0 : names.length;
    }

    private static long[] sizes() { return new long[] {LIB.length, MODEL.length}; }

    private static String[] digests() throws Exception {
        return new String[] {sha256(LIB), sha256(MODEL)};
    }

    private static File zip(Path root, String[] names, byte[][] bodies) throws IOException {
        File file = Files.createTempFile(root, "pack", ".zip").toFile();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            for (int i = 0; i < names.length; i++) {
                out.putNextEntry(new ZipEntry(names[i]));
                out.write(bodies[i]);
                out.closeEntry();
            }
        }
        return file;
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder value = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            value.append(String.format("%02x", b & 0xff));
        }
        return value.toString();
    }

    private static void assertTrue(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
