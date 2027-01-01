package dev.notune.transcribe;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.TrafficStats;
import android.os.Process;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class TinyAsrBatchDeviceCheck {
    private static final ModelDescriptor ENGLISH = ModelCatalog.findByFileName("en-es-it-pt.tzf.gz");
    private static final ModelDescriptor GERMAN = ModelCatalog.findByFileName("fr-de.tzf.gz");
    private static final ModelDescriptor DETECTOR = ModelCatalog.tinyLanguageId();
    private static final List<String> LANGUAGES = Arrays.asList("en", "de");

    static JSONObject run(Instrumentation test, String phase) throws Exception {
        Context target = test.getTargetContext();
        require(!BuildConfig.HAS_BUNDLED_MODEL, "Isolated validation must not bundle the model");
        File files = target.getFilesDir();
        boolean foregroundResume = "tinyasr-en-de-resume".equals(phase);
        if (foregroundResume) resumeInModels(test, files);
        else if ("tinyasr-en-de".equals(phase)) publish(test, files);

        TinyAsrBatch.Snapshot request = new TinyAsrBatch(files).recover();
        SelectionRevision.State selection = SelectionRevision.read(files);
        require(request != null && request.state == TinyAsrBatch.State.COMPLETE
                && request.completedRevision == selection.revision
                && request.token.equals(selection.completedBatch),
                "The durable multilingual receipt does not match the current revision");
        require(ENGLISH.fileName.equals(request.primary) && LANGUAGES.equals(request.languages)
                && LANGUAGES.equals(SpokenLanguages.read(files))
                && SpokenLanguages.fixedHint(files).isEmpty()
                && !TinyAsrPublication.hasPending(files), "Incomplete multilingual publication");
        for (ModelDescriptor artifact : Arrays.asList(ENGLISH, GERMAN, DETECTOR)) {
            File directory = new File(files, artifact.auxiliary ? ModelInstaller.AUXILIARY_DIRECTORY : "models");
            require(VerifiedModelProvenance.isVerified(files, new File(directory, artifact.fileName), artifact),
                    "Missing verified receipt for " + artifact.id);
        }

        if ("tinyasr-en-de-readiness".equals(phase)) {
            File companion = new File(new File(files, "models"), GERMAN.fileName);
            CallerAudioProviderDeviceTest.verifyMissingTinyAsrCompanion(test, companion);
            require(SelectionRevision.read(files).revision == selection.revision
                    && VerifiedModelProvenance.isVerified(files, companion, GERMAN),
                    "The readiness check changed the committed selection");
            return new JSONObject().put("selection_revision", selection.revision)
                    .put("missing_companion", GERMAN.fileName)
                    .put("default_support_requires_setup", true)
                    .put("default_caller_audio_rejected", true)
                    .put("default_microphone_rejected", true)
                    .put("restored_support_ready", true);
        }

        JSONObject evidence = new JSONObject().put("loaded_committed_revision", request.completedRevision)
                .put("english_pack_sha256", ENGLISH.sha256).put("german_pack_sha256", GERMAN.sha256)
                .put("detector_sha256", DETECTOR.sha256).put("network_requests", 0);
        if ("tinyasr-en-de-auto".equals(phase)) {
            return evidence.put("automatic_routes", TinyAsrAutomaticRouteDeviceCheck.run(test, request.completedRevision));
        }
        if ("tinyasr-en-de-acoustic".equals(phase)) {
            return evidence.put("acoustic_capture", TinyAsrAcousticDeviceCheck.run(test, request.completedRevision));
        }
        CallerAudioProviderDeviceTest.verifyTinyAsrEnglishAndGerman(test);
        require(NativeSelectionBridge.isLoaded(files, request.completedRevision),
                "Named recognition did not load the committed revision");
        return evidence.put("english_route", true).put("german_route", true)
                .put("foreground_resume", foregroundResume);
    }

    private static PackCoveragePlan freshPlan(File files) throws IOException {
        File active = new File(files, ImportedModelSelection.ACTIVE_MODEL_FILE);
        require(!active.exists() && new TinyAsrBatch(files).recover() == null,
                "TinyASR publication requires a fresh isolated validation package");
        PackCoveragePlan plan = PackCoveragePlan.plan(LANGUAGES, null, Collections.emptyList(),
                ModelCatalog.curatedDownloads(), false);
        require(plan.status == PackCoveragePlan.Status.COVERED
                && plan.downloads.equals(Arrays.asList(DETECTOR, ENGLISH, GERMAN)),
                "The current catalog has a different English/German download plan");
        return plan;
    }

    private static File stageFixture(Instrumentation test, File directory, ModelDescriptor descriptor)
            throws IOException {
        File saved = new File(directory, descriptor.id + ".part");
        try (InputStream input = test.getContext().getAssets().open(descriptor.fileName)) {
            Files.createDirectories(directory.toPath());
            Files.copy(input, saved.toPath());
        }
        return saved;
    }

    private static void publish(Instrumentation test, File files) throws IOException {
        PackCoveragePlan plan = freshPlan(files);
        File active = new File(files, ImportedModelSelection.ACTIVE_MODEL_FILE);
        TinyAsrBatch batch = new TinyAsrBatch(files, () -> {
            try {
                return SelectionRevision.read(files).revision;
            } catch (IOException unavailable) {
                throw new AssertionError(unavailable);
            }
        }, id -> DETECTOR.id.equals(id) ? DETECTOR : ModelCatalog.findById(id),
                (root, stage, descriptor, listener, handle) -> {
                    try {
                        stageFixture(test, ModelDownloadTask.batchDirectory(root, stage), descriptor);
                    } catch (IOException failure) {
                        listener.onFailure("Could not stage local fixture " + descriptor.fileName + ": " + failure);
                        return;
                    }
                    ModelDownloadTask.stageForBatch(root, stage, descriptor, listener, handle, url -> {
                        throw new AssertionError("Offline qualification opened a network connection");
                    });
                });
        long before = SelectionRevision.read(files).revision;
        TinyAsrBatch.Snapshot request = batch.begin(plan, null, before);
        ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        TinyAsrBatch.Prepared prepared = batch.run(request.token, handle, (downloaded, total) -> {});
        require(!active.exists() && SelectionRevision.read(files).revision == before,
                "Staging changed the active selection");
        require(batch.publish(prepared, handle) == before + 1, "The publication did not commit one revision");
        require(ENGLISH.fileName.equals(new String(Files.readAllBytes(active.toPath()), StandardCharsets.UTF_8).trim()),
                "The first checked language is not the committed primary pack");
    }

    private static void resumeInModels(Instrumentation test, File files) throws Exception {
        PackCoveragePlan plan = freshPlan(files);
        TinyAsrBatch batch = new TinyAsrBatch(files);
        long before = SelectionRevision.read(files).revision;
        TinyAsrBatch.Snapshot pending = batch.begin(plan, null, before);
        require(pending.state == TinyAsrBatch.State.PENDING, "Expected a new pending TinyASR request");
        File stage = ModelDownloadTask.batchDirectory(files, pending.token);
        // A fresh request uses its own token as the stage ID. Exact complete parts bypass HTTP.
        for (ModelDescriptor descriptor : plan.downloads) {
            ModelInstaller.verifyStaged(stageFixture(test, stage, descriptor), descriptor, () -> false);
        }
        int uid = Process.myUid();
        long tx = TrafficStats.getUidTxBytes(uid);
        long rx = TrafficStats.getUidRxBytes(uid);
        require(tx >= 0 && rx >= 0, "App network accounting is unavailable");
        ModelsActivity activity = (ModelsActivity) test.startActivitySync(new Intent(
                test.getTargetContext(), ModelsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            long deadline = SystemClock.elapsedRealtime() + 10_000L;
            AtomicBoolean tapped = new AtomicBoolean();
            while (!tapped.get() && SystemClock.elapsedRealtime() < deadline) {
                test.runOnMainSync(() -> {
                    tapped.set(clickAction(activity, R.id.models_actions, R.string.models_transfer_resume));
                    if (!tapped.get()) {
                        clickAction(activity, R.id.models_recovery, R.string.ostt_show_download);
                    }
                });
                if (!tapped.get()) SystemClock.sleep(50L);
            }
            require(tapped.get(), "The Models screen did not show an enabled Resume action");
            deadline = SystemClock.elapsedRealtime() + 120_000L;
            TinyAsrBatch.Snapshot snapshot;
            do {
                snapshot = batch.recover();
                require(snapshot != null && pending.token.equals(snapshot.token),
                        "Resume replaced the pending TinyASR token");
                if (snapshot.state == TinyAsrBatch.State.COMPLETE) break;
                SystemClock.sleep(100L);
            } while (SystemClock.elapsedRealtime() < deadline);
            require(snapshot.state == TinyAsrBatch.State.COMPLETE && snapshot.completedRevision == before + 1,
                    "Foreground Resume did not commit the expected TinyASR revision");
            require(TrafficStats.getUidTxBytes(uid) == tx && TrafficStats.getUidRxBytes(uid) == rx,
                    "Foreground Resume used network traffic with complete local artifacts");
        } finally {
            test.runOnMainSync(activity::finish);
            test.waitForIdleSync();
        }
    }

    private static boolean clickAction(ModelsActivity activity, int groupId, int labelId) {
        View group = activity.findViewById(groupId);
        String label = activity.getString(labelId);
        ArrayList<View> matches = new ArrayList<>();
        group.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT);
        for (View view : matches) {
            if (view instanceof Button && view.isShown() && view.isEnabled()
                    && label.contentEquals(((Button) view).getText())) return view.performClick();
        }
        return false;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
