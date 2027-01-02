package dev.notune.transcribe;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Starts a real manual import and leaves it blocked after the first written chunk. */
final class ImportRecoveryDeviceCheck {
    private static final String PICKED_NAME = "OSTT recovery test.gguf";
    private static final String PREVIOUS_MODEL = "pl-cs-sk.tzf.gz";
    private static final int PREFIX_BYTES = 1024 * 1024;
    private static final String[][] WITNESSES = {
            {"model", "models/" + PREVIOUS_MODEL},
            {"active_model", "active_model"},
            {"download_part", "models/.downloads/import-recovery-witness.part"},
            {"validator", "models/.downloads/import-recovery-witness.validator"},
            {"language", "models/.downloads/import-recovery-witness.language"},
            {"unrelated_part", "models/import-recovery-witness.tmp.part"}
    };

    private ImportRecoveryDeviceCheck() {}

    static void arm(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        File files = context.getFilesDir();
        File picked = new File(files, "models/" + PICKED_NAME);
        File part = new File(picked.getPath() + ".part");
        check(!picked.exists() && !part.exists(), "Import fixture requires a clean filename");
        File staged = new File(context.getCacheDir(), "ostt-import-recovery-pack");
        ModelDescriptor previous = ModelCatalog.findByFileName(PREVIOUS_MODEL);
        try (InputStream asset = test.getContext().getAssets().open(PREVIOUS_MODEL)) {
            Files.copy(asset, staged.toPath());
        }
        try {
            ModelInstaller.installVerified(files, staged, previous);
        } finally {
            Files.deleteIfExists(staged.toPath());
        }
        SpokenLanguages.write(files, java.util.Collections.singletonList("sk"));
        check(ForegroundRecordingActivity.hasUsableModel(context), "Previous pack is not ready");
        for (int i = 2; i < WITNESSES.length; i++) {
            File witness = new File(files, WITNESSES[i][1]);
            Files.createDirectories(witness.getParentFile().toPath());
            Files.write(witness.toPath(), new byte[] {(byte) i, 17, 43}, java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        JSONObject preserved = readWitnesses(files);

        CountDownLatch checkpoint = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> terminal = new AtomicReference<>();
        ModelImportTask.start(files, PICKED_NAME, 2L * PREFIX_BYTES, () -> new InputStream() {
            private boolean first = true;

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                if (first) {
                    check(length >= PREFIX_BYTES, "Import did not request a full prefix buffer");
                    first = false;
                    java.util.Arrays.fill(buffer, offset, offset + PREFIX_BYTES, (byte) 43);
                    buffer[offset] = 'G';
                    buffer[offset + 1] = 'G';
                    buffer[offset + 2] = 'U';
                    buffer[offset + 3] = 'F';
                    return PREFIX_BYTES;
                }
                checkpoint.countDown();
                try {
                    release.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("Import checkpoint expired");
            }

            @Override
            public int read() {
                throw new AssertionError("Unexpected one-byte read");
            }
        }, new ModelImportTask.Listener() {
            @Override public void onProgress(long copied, long expected) {}
            @Override public void onComplete(String name) { terminal.set("installed"); }
            @Override public void onFailure(ModelImportTask.Failure failure) { terminal.set(failure.name()); }
        });
        try {
            check(checkpoint.await(15, TimeUnit.SECONDS), "Import never reached the live checkpoint");
            check(part.isFile() && part.length() == PREFIX_BYTES && !picked.exists()
                    && terminal.get() == null, "Import prefix is absent or import already ended");
            Bundle status = new Bundle();
            JSONObject evidence = new JSONObject().put("pid", Process.myPid())
                    .put("part_bytes", part.length()).put("preserved_sha256", preserved);
            status.putString(ReleaseRecoveryDeviceCheck.ARGUMENT,
                    ReleaseRecoveryDeviceCheck.receipt("import-arm", evidence).toString());
            test.sendStatus(1, status);
            // The host must force-stop this still-running process. Releasing the stream would discard the fixture.
            SystemClock.sleep(90000);
            throw new AssertionError("Host did not stop the staged import");
        } finally {
            release.countDown();
        }
    }

    static JSONObject checkAfterRestart(Context context) throws Exception {
        File files = context.getFilesDir();
        File picked = new File(files, "models/" + PICKED_NAME);
        File part = new File(picked.getPath() + ".part");
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (part.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
        JSONObject preserved = readWitnesses(files);
        check(!part.exists() && !picked.exists(), "Startup left an abandoned import or installed a prefix");
        check(ForegroundRecordingActivity.hasUsableModel(context), "Previous pack lost model readiness");
        for (int i = 2; i < WITNESSES.length; i++) {
            Files.delete(new File(files, WITNESSES[i][1]).toPath());
        }
        return new JSONObject().put("pid", Process.myPid())
                .put("part_bytes", 0).put("part_absent", true).put("installed_import_absent", true)
                .put("preserved_sha256", preserved).put("previous_model_ready", true);
    }

    private static JSONObject readWitnesses(File files) throws Exception {
        JSONObject result = new JSONObject();
        byte[] buffer = new byte[64 * 1024];
        for (String[] witness : WITNESSES) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(new File(files, witness[1]).toPath())) {
                for (int size; (size = input.read(buffer)) != -1; ) digest.update(buffer, 0, size);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest.digest()) {
                hex.append(Character.forDigit((value & 0xFF) >>> 4, 16));
                hex.append(Character.forDigit(value & 0xF, 16));
            }
            result.put(witness[0], hex.toString());
        }
        return result;
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
