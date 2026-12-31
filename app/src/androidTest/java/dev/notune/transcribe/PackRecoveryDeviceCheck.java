package dev.notune.transcribe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

import org.json.JSONObject;

import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Exercises restart recovery using exact catalog packs in the isolated validation app. */
final class PackRecoveryDeviceCheck {
    private static final String PENDING = "pack_activation.pending";
    private static final String ACTIVE = ImportedModelSelection.ACTIVE_MODEL_FILE;
    private static final String LIST = SpokenLanguages.LIST_FILE;
    private static final String HINT = SpokenLanguages.HINT_FILE;
    private static final ModelDescriptor WESTERN = ModelCatalog.findByFileName("en-es-it-pt.tzf.gz");
    private static final ModelDescriptor SLOVAK = ModelCatalog.findByFileName("pl-cs-sk.tzf.gz");
    private static final ModelDescriptor NORDIC = ModelCatalog.findByFileName("nl-sv-no-da-is-af.tzf.gz");

    private PackRecoveryDeviceCheck() {}

    static JSONObject run(Instrumentation test, String phase) throws Exception {
        Context target = test.getTargetContext();
        require("app.offlinespeechtotext.validation".equals(target.getPackageName()),
                "Pack recovery requires the isolated validation app");
        File files = target.getFilesDir();
        JSONObject out = new JSONObject().put("version", 1).put("phase", phase).put("pid", Process.myPid());
        switch (phase) {
            case "pack-arm":
                checkNorwegianChoice(test);
                arm(test, files, out);
                break;
            case "pack-check":
                checkRecovered(test, files, out);
                break;
            case "pack-retry":
                retry(files, out);
                break;
            case "pack-persist":
                persist(test, files, out);
                break;
            default:
                throw new AssertionError("Unknown pack recovery phase " + phase);
        }
        String digest = hash(new File(new File(files, "models"), SLOVAK.fileName));
        require(SLOVAK.sha256.equals(digest), "Slovak pack bytes changed");
        return out.put("pack_sha256", digest).put("journal_present", new File(files, PENDING).isFile())
                .put("status", "PASS");
    }

    private static void arm(Instrumentation test, File files, JSONObject out) throws Exception {
        require(!new File(files, PENDING).exists(), "Pack activation journal already exists");
        install(test, files, SLOVAK);
        install(test, files, WESTERN);
        install(test, files, ModelCatalog.tinyLanguageId());
        SpokenLanguages.write(files, Collections.singletonList("en"));
        // Include all three markers in the rollback witness, including a one-entry legacy list.
        Files.write(new File(files, LIST).toPath(), "en".getBytes(StandardCharsets.UTF_8));
        PackSetup setup = PackSetup.forDownload(files, SLOVAK, WESTERN, "en", "sk");
        require(setup.step == PackSetup.Step.SAVE && setup.languages.equals(Arrays.asList("en", "sk"))
                && setup.missingDetector(files, SLOVAK) == null, "Missing two-pack recovery plan");
        setup.remember(files, SLOVAK);
        require(test.getTargetContext().getSharedPreferences("model_download_request", Context.MODE_PRIVATE)
                .edit().putString("model", SLOVAK.id).putString("origin", "catalog").commit(),
                "Could not seed the interrupted request");
        out.put("previous", state(files));
        // Checkpoint after publishing the pointer but before removing the undo journal.
        // The host SIGKILL regression exercises the earlier publication boundary.
        try (DataOutputStream journal = new DataOutputStream(Files.newOutputStream(new File(files, PENDING).toPath()))) {
            for (String marker : Arrays.asList(LIST, HINT, ACTIVE)) {
                byte[] saved = Files.readAllBytes(new File(files, marker).toPath());
                journal.writeInt(saved.length);
                journal.write(saved);
            }
        }
        // Seed the raw on-disk checkpoint. Public mutation entry points recover the
        // pending journal before writing, which would remove this restart witness.
        Files.write(new File(files, LIST).toPath(), String.join(",", setup.languages).getBytes(StandardCharsets.UTF_8));
        Files.delete(new File(files, HINT).toPath());
        Files.write(new File(files, ACTIVE).toPath(), SLOVAK.fileName.getBytes(StandardCharsets.UTF_8));
        require(new File(files, PENDING).isFile(), "The restart witness lost its recovery journal");
        out.put("interrupted", committedState(files)).put("norwegian_choice_checked", true);
    }

    private static void checkRecovered(Instrumentation test, File files, JSONObject out) throws Exception {
        JSONObject restored = state(files);
        require(WESTERN.fileName.equals(restored.optString(ACTIVE)) && "en".equals(restored.optString(LIST))
                && "en".equals(restored.optString(HINT)) && !new File(files, PENDING).exists(),
                "Cold start did not restore the complete previous selection");
        require("sk".equals(PackSetup.remembered(files, SLOVAK)), "The interrupted language choice was lost");
        Activity models = test.startActivitySync(new Intent(test.getTargetContext(), ModelsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            test.waitForIdleSync();
            AtomicBoolean hasResume = new AtomicBoolean();
            test.runOnMainSync(() -> {
                ModelDownloadLifecycle.Snapshot transfer = ModelDownloadService.OWNER.snapshot();
                View actions = models.findViewById(R.id.models_actions);
                hasResume.set(transfer.state == ModelDownloadLifecycle.State.FAILED
                        && SLOVAK.id.equals(transfer.modelId) && hasEnabledAction(actions,
                        models.getText(R.string.models_transfer_resume).toString()));
            });
            require(hasResume.get(), "Verified pack has no Resume action");
            out.put("state", restored).put("resume_offered", true);
        } finally {
            test.runOnMainSync(models::finish);
            test.waitForIdleSync();
        }
    }

    private static void retry(File files, JSONObject out) throws Exception {
        require(!new File(new File(files, "models/.downloads"), SLOVAK.id + ".part").exists(),
                "Offline retry must use the installed pack");
        require("sk".equals(PackSetup.remembered(files, SLOVAK)), "The retry has no saved language choice");
        AtomicInteger requests = new AtomicInteger();
        String[] result = {null};
        ModelDownloadTask.runForTest(files, SLOVAK, new ModelDownloadTask.Listener() {
            @Override public void onStarted(ModelDownloadTask.Handle handle) {}
            @Override public void onProgress(long downloaded, long total) {}
            @Override public void onComplete(String installedName) { result[0] = installedName; }
            @Override public void onFailure(String reason) { result[0] = reason; }
        }, new AtomicBoolean(), url -> {
            requests.incrementAndGet();
            throw new IOException("Offline pack retry opened a network connection");
        });
        require(SLOVAK.fileName.equals(result[0]) && requests.get() == 0, "Offline pack retry failed: " + result[0]);
        require(PackSetup.remembered(files, SLOVAK) == null && !new File(files, PENDING).exists(),
                "Retry left activation pending");
        out.put("state", committedState(files)).put("network_requests", requests.get());
    }

    private static void persist(Instrumentation test, File files, JSONObject out) throws Exception {
        committedState(files);
        require(!new File(files, PENDING).exists() && ModelGuidance.installedPackLanguages(files, SLOVAK,
                SpokenLanguages.read(files), SpokenLanguages.fixedHint(files)).equals(Arrays.asList("en", "sk")),
                "Cold start has no usable Slovak and English routes");
        String transcript = SoundAlikeDeviceTest.transcribeSavedPack(test);
        require(transcript.split("\\s+").length >= 14 && transcript.contains("Madagaskar"),
                "Saved TinyASR route did not transcribe the Slovak clip");
        out.put("state", committedState(files)).put("network_requests", 0)
                .put("offline_dictation", true).put("correct_pack_route", true);
    }

    private static void checkNorwegianChoice(Instrumentation test) throws Exception {
        File files = Files.createTempDirectory(test.getTargetContext().getCacheDir().toPath(), "pack-norwegian-").toFile();
        try {
            install(test, files, NORDIC);
            SpokenLanguages.write(files, Collections.singletonList("nn"));
            PackSetup prompt = PackSetup.plan(files, NORDIC, null, "nn", null);
            require(prompt.step == PackSetup.Step.ASK && prompt.choices.contains("no")
                    && "nn".equals(SpokenLanguages.fixedHint(files)), "Nynorsk was silently changed or marked ready");
            require(ModelGuidance.needsLanguageChoice(files, NORDIC, SpokenLanguages.read(files), "nn"),
                    "Readiness unexpectedly accepts the saved Nynorsk hint");
            PackSetup choice = PackSetup.plan(files, NORDIC, null, "nn", "no");
            require(choice.step == PackSetup.Step.SAVE, "Explicit Norwegian was not accepted");
            ImportedModelSelection.activate(files, NORDIC.fileName, choice);
            require("no".equals(SpokenLanguages.fixedHint(files)) &&
                    ModelGuidance.packLanguages(NORDIC, SpokenLanguages.read(files), SpokenLanguages.fixedHint(files))
                            .equals(Collections.singletonList("no")), "Nordic pack has no Norwegian route after activation");
        } finally {
            Path[] paths;
            try (Stream<Path> tree = Files.walk(files.toPath())) {
                paths = tree.sorted(Comparator.reverseOrder()).toArray(Path[]::new);
            }
            for (Path path : paths) Files.delete(path);
        }
    }

    private static boolean hasEnabledAction(View view, String title) {
        if (view instanceof Button && view.isShown() && view.isEnabled()) {
            return title.contentEquals(((Button) view).getText());
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasEnabledAction(group.getChildAt(i), title)) return true;
            }
        }
        return false;
    }

    private static void install(Instrumentation test, File files, ModelDescriptor model) throws Exception {
        File staged = File.createTempFile("pack-recovery-", ".staged", test.getTargetContext().getCacheDir());
        try (InputStream input = test.getContext().getAssets().open(model.fileName)) {
            Files.copy(input, staged.toPath(), StandardCopyOption.REPLACE_EXISTING);
            ModelInstaller.installVerified(files, staged, model);
        } finally {
            Files.deleteIfExists(staged.toPath());
        }
    }

    private static JSONObject state(File files) throws Exception {
        JSONObject values = new JSONObject();
        for (String marker : Arrays.asList(ACTIVE, LIST, HINT)) {
            File path = new File(files, marker);
            values.put(marker, path.isFile()
                    ? new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8) : JSONObject.NULL);
        }
        return values;
    }

    private static JSONObject committedState(File files) throws Exception {
        JSONObject current = state(files);
        require(SLOVAK.fileName.equals(current.optString(ACTIVE)) && "en,sk".equals(current.optString(LIST))
                && current.isNull(HINT), "TinyASR selection did not publish both languages together");
        return current;
    }

    private static String hash(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
