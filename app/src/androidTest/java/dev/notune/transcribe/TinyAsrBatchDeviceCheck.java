package dev.notune.transcribe;

import android.app.Instrumentation;
import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
        if ("tinyasr-en-de".equals(phase)) publish(test, files);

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

        CallerAudioProviderDeviceTest.verifyTinyAsrEnglishAndGerman(test);
        require(NativeSelectionBridge.isLoaded(files, request.completedRevision),
                "Named recognition did not load the committed revision");
        return new JSONObject().put("loaded_committed_revision", request.completedRevision)
                .put("english_route", true).put("german_route", true)
                .put("english_pack_sha256", ENGLISH.sha256).put("german_pack_sha256", GERMAN.sha256)
                .put("detector_sha256", DETECTOR.sha256).put("network_requests", 0);
    }

    private static void publish(Instrumentation test, File files) throws IOException {
        File active = new File(files, ImportedModelSelection.ACTIVE_MODEL_FILE);
        require(!active.exists() && new TinyAsrBatch(files).recover() == null,
                "TinyASR publication requires a fresh isolated validation package");
        PackCoveragePlan plan = PackCoveragePlan.plan(LANGUAGES, null, Collections.emptyList(),
                ModelCatalog.curatedDownloads(), false);
        require(plan.status == PackCoveragePlan.Status.COVERED
                && plan.downloads.equals(Arrays.asList(DETECTOR, ENGLISH, GERMAN)),
                "The current catalog has a different English/German download plan");
        TinyAsrBatch batch = new TinyAsrBatch(files, () -> {
            try {
                return SelectionRevision.read(files).revision;
            } catch (IOException unavailable) {
                throw new AssertionError(unavailable);
            }
        }, id -> DETECTOR.id.equals(id) ? DETECTOR : ModelCatalog.findById(id),
                (root, stage, descriptor, listener, handle) -> {
                    File directory = ModelDownloadTask.batchDirectory(root, stage);
                    File saved = new File(directory, descriptor.id + ".part");
                    try (InputStream input = test.getContext().getAssets().open(descriptor.fileName)) {
                        Files.createDirectories(directory.toPath());
                        Files.copy(input, saved.toPath());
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

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
