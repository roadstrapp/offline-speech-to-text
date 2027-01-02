package dev.notune.transcribe;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Executable downloader/installer trust-boundary regression tests. */
public final class ModelDownloadBoundaryTest {
    private static final byte[] APPROVED = "approved model bytes".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && "recover-batch".equals(args[0])) {
            BatchFixture fixture = new BatchFixture(new File(args[1]).toPath());
            ScriptedConnections none = new ScriptedConnections();
            TinyAsrBatch.Snapshot request = fixture.coordinator(none).recover();
            assertEquals(UUID.fromString(args[2]), request.token, "the process recovers the exact request");
            assertEquals(TinyAsrBatch.State.PENDING, request.state, "the interrupted request is retryable");
            assertEquals(0, none.openCount, "a new process never restarts the network by itself");
            return;
        }
        if (args.length == 3 && "publish-batch".equals(args[0])) {
            BatchFixture fixture = new BatchFixture(new File(args[1]).toPath());
            TinyAsrBatch batch = fixture.publicationCoordinator(new ScriptedConnections()
                    .add(200, APPROVED, headers()).add(200, APPROVED, headers()));
            TinyAsrBatch.Prepared ready = fixture.preparePublication(batch);
            batch.publish(ready, publicationHandle(), step -> {
                if (step.equals(args[2])) Runtime.getRuntime().halt(73);
            });
            throw new AssertionError("No publication checkpoint named " + args[2]);
        }
        if (args.length == 1) {
            Path files = new File(args[0]).toPath();
            ModelDescriptor pack = pack("crash", "cs", "sk");
            ModelInstaller.installVerified(files.toFile(),
                    files.resolve("models/.downloads/crash.part").toFile(), pack);
            throw new AssertionError("The parent should stop this process during activation");
        }
        disallowedRedirectAndRedirectLimitFailClosed();
        ignoredRangeAndMismatchedValidatorRestartFromZero();
        interruptedResponseResumesAutomatically();
        interruptedResponseWithoutValidatorRestartsInOneRequest();
        interruptedRestartPreservesPreviousBytes(true);
        interruptedRestartPreservesPreviousBytes(false);
        emptyRestartPreservesPreviousBytes();
        interruptedReplacementHandlesLongerPrefix(false, false);
        interruptedReplacementHandlesLongerPrefix(true, false);
        interruptedReplacementHandlesLongerPrefix(true, true);
        replacementCanResumeAfterCatchingUp();
        retryServerErrorKeepsStaging();
        truncatedAndOversizedBodiesNeverActivate();
        midStreamCancellationDiscardsStaging();
        interruptionPreservesValidatedStagingForExplicitResume();
        concurrentOwnershipFailsWithoutTouchingStaging();
        conflictingDestinationIsRecoverableAndAtomicActivationSucceeds();
        existingDestinationIsVerifiedEvenWithAReceipt();
        staleStagingIsSweptButFreshResumeStateSurvives();
        blossomArchiveInstallsOnlyAsAuxiliaryDownload();
        unfinishedPacksLeaveTheSavedLanguagesAlone();
        aCorruptCompletePackKeepsTheLanguageChoiceForRetry();
        aStorageFailureKeepsTheCompletePackAndValidator();
        aLatePackCancellationPreservesTheCurrentModelAndLanguages();
        aFailedPackActivationCanBeRetried();
        aKilledPackActivationRestoresThePreviousSettings();
        aDestinationOnlyDownloadCanBeRetriedOffline();
        batchStagesPacksAndDetectorWithoutPublishing();
        batchCancellationAndIntegrityFailureStayIsolated();
        batchRetryResumesItsOwnPrefix();
        durableBatchReopensOnlyOnExplicitRetry();
        durableBatchCancellationReusesOnlyVerifiedCompleteParts();
        durableBatchRejectsLaterSelectionAndCatalogChanges();
        durableBatchVerifiesCachedInputsOffline();
        durableBatchRejectsLaterLanguageAndCompanionChanges();
        legacySelectionUpgradesAndRetainsTheBatchReceipt();
        durableBatchStopsWhenItsDetectorFails();
        foregroundBatchAttemptPausesRetriesAndCancels();
        durableBatchPublishesTheExactOrderedPlan();
        durableBatchRejectsCancellationTamperingAndCollision();
        durableBatchRecoversAtEachPublicationCheckpoint();
        legacyWritersRecoverInterruptedPublication();
        invalidPublicationBlocksSelectionReadsAndWrites();
        aPackResumedAfterProcessDeathSavesItsLanguage();
        packsDownloadedInTurnKeepEachOthersLanguages();
        aFailedDetectorLeavesTheSavedLanguagesAlone();
    }

    private static void durableBatchReopensOnlyOnExplicitRetry() throws Exception {
        BatchFixture fixture = new BatchFixture();
        ScriptedConnections initial = new ScriptedConnections().add(200, APPROVED, headers())
                .add(503, new byte[0], headers());
        TinyAsrBatch first = fixture.coordinator(initial);
        TinyAsrBatch.Snapshot request = first.begin(fixture.plan(), fixture.detector, 1);
        assertEquals(java.util.Arrays.asList("en", "de"), request.languages, "the checked order persists");
        assertEquals(2L * APPROVED.length, request.downloadBytes, "estimate excludes cached detector");
        assertEquals(0, initial.openCount, "recording an explicit request never starts it alone");
        fixture.assertRunFails(first, request.token, "503");
        assertEquals(TinyAsrBatch.State.PENDING, first.recover().state, "a failed batch retains its retry state");
        Process reopened = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(),
                "-cp", System.getProperty("java.class.path"), ModelDownloadBoundaryTest.class.getName(),
                "recover-batch", fixture.files.toString(), request.token.toString()).inheritIO().start();
        try {
            assertTrue(reopened.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "the new process reads the journal");
            assertEquals(0, reopened.exitValue(), "the new process passively restores the request");
        } finally {
            if (reopened.isAlive()) reopened.destroyForcibly();
        }

        ScriptedConnections subsequent = new ScriptedConnections().add(200, APPROVED, headers());
        TinyAsrBatch restarted = fixture.coordinator(subsequent);
        assertEquals(request.token, restarted.recover().token, "a new coordinator reads the exact durable token");
        assertEquals(0, subsequent.openCount, "recovery is passive");
        TinyAsrBatch.Prepared ready = fixture.run(restarted, request.token);
        assertEquals(TinyAsrBatch.State.READY, ready.snapshot.state, "every prepared input verified");
        assertEquals(3, ready.assets.size(), "two packs and the exact cached detector are prepared");
        assertTrue(ready.assets.get(0).installed, "the verified detector stays in its existing destination");
        assertFalse(ready.assets.get(1).installed, "the first pack remains hidden");
        assertFalse(ready.assets.get(2).installed, "the second pack remains hidden");
        assertEquals(1, subsequent.openCount, "only the missing second pack uses network on Retry");
        fixture.assertPriorSelection();
    }

    private static void durableBatchCancellationReusesOnlyVerifiedCompleteParts() throws Exception {
        BatchFixture fixture = new BatchFixture();
        ScriptedConnections initial = new ScriptedConnections();
        TinyAsrBatch owner = fixture.coordinator(initial);
        TinyAsrBatch.Snapshot first = owner.begin(fixture.plan(), fixture.detector, 1);
        initial.add(200, APPROVED, headers()).add(200, APPROVED, headers(), () -> {
            try {
                assertTrue(owner.cancel(first.token), "the current request can be revoked while staging");
            } catch (IOException error) {
                throw new AssertionError(error);
            }
        });
        fixture.assertRunFails(owner, first.token, "cancelled");
        ScriptedConnections retry = new ScriptedConnections().add(200, APPROVED, headers());
        TinyAsrBatch restarted = fixture.coordinator(retry);
        assertEquals(TinyAsrBatch.State.CANCELLED, restarted.recover().state, "cancellation survives restart");
        fixture.assertRunFails(restarted, first.token, "cancelled");
        assertEquals(0, retry.openCount, "revoked token cannot reopen network");

        TinyAsrBatch.Snapshot second = restarted.begin(fixture.plan(), fixture.detector, 1);
        assertFalse(first.token.equals(second.token), "a new tap creates a different token");
        assertFalse(restarted.cancel(first.token), "an old notification cannot cancel the new token");
        TinyAsrBatch.Prepared ready = fixture.run(restarted, second.token);
        assertEquals(TinyAsrBatch.State.READY, ready.snapshot.state, "new request can complete");
        assertEquals(1, retry.openCount, "only the cancelled leg needs traffic after the new tap");
        assertFalse(retry.firstOpened.requestHeaders.containsKey("Range"), "cancelled prefix cannot reappear");
        fixture.assertPriorSelection();
    }

    private static void durableBatchRejectsLaterSelectionAndCatalogChanges() throws Exception {
        BatchFixture fixture = new BatchFixture();
        ScriptedConnections initial = new ScriptedConnections().add(200, APPROVED, headers(), () -> {
            fixture.revision.incrementAndGet();
            fixture.revision.incrementAndGet();
        });
        TinyAsrBatch coordinator = fixture.coordinator(initial);
        TinyAsrBatch.Snapshot request = coordinator.begin(fixture.plan(), fixture.detector, 1);
        fixture.assertRunFails(coordinator, request.token, "setup changed");
        assertEquals(1, initial.openCount, "a newer choice stops before the next artifact");
        assertEquals(TinyAsrBatch.State.STALE, coordinator.recover().state, "an ABA choice invalidates the plan");
        fixture.assertPriorSelection();

        ScriptedConnections none = new ScriptedConnections();
        TinyAsrBatch updated = fixture.coordinator(none);
        TinyAsrBatch.Snapshot next = updated.begin(fixture.plan(), fixture.detector, 3);
        fixture.catalog.put(fixture.german.id,
                languageArtifact(fixture.german.id, fixture.german.fileName, false, "fr"));
        assertEquals(TinyAsrBatch.State.STALE, updated.recover().state, "pin changes are detected without traffic");
        fixture.assertRunFails(updated, next.token, "setup changed");
        assertEquals(0, none.openCount, "a changed later pin prevents all network requests");
        fixture.assertPriorSelection();
    }

    private static void durableBatchVerifiesCachedInputsOffline() throws Exception {
        BatchFixture fixture = new BatchFixture();
        Path models = fixture.files.resolve("models");
        Files.createDirectories(models);
        Files.write(models.resolve(fixture.english.fileName), APPROVED);
        Path german = Files.write(models.resolve(fixture.german.fileName), APPROVED);
        PackCoveragePlan plan = PackCoveragePlan.plan(java.util.Arrays.asList("en", "de"), null,
                java.util.Arrays.asList(fixture.english, fixture.german), fixture.packs, true);
        ScriptedConnections none = new ScriptedConnections();
        TinyAsrBatch coordinator = fixture.coordinator(none);
        TinyAsrBatch.Snapshot request = coordinator.begin(plan, fixture.detector, 1);
        TinyAsrBatch.Prepared ready = fixture.run(coordinator, request.token);
        assertTrue(ready.assets.stream().allMatch(asset -> asset.installed), "the authorized local pair verifies offline");
        assertEquals(0L, ready.snapshot.downloadBytes, "an all-cached plan authorizes no network");

        byte[] corrupt = APPROVED.clone();
        corrupt[0] ^= 1;
        Files.write(german, corrupt);
        TinyAsrBatch.Snapshot recheck = coordinator.begin(plan, fixture.detector, 1);
        fixture.assertRunFails(coordinator, recheck.token, "setup changed");
        assertEquals(TinyAsrBatch.State.STALE, coordinator.recover().state, "same-size corruption requires re-planning");
        assertEquals(0, none.openCount, "a cached-only plan cannot turn into a download");
        assertFileBytes(german, corrupt, "the coordinator never overwrites an installed candidate");
        fixture.assertPriorSelection();
    }

    private static void durableBatchRejectsLaterLanguageAndCompanionChanges() throws Exception {
        BatchFixture fixture = new BatchFixture();
        File filesDir = fixture.files.toFile();
        Path models = Files.createDirectories(fixture.files.resolve("models"));
        Path english = Files.write(models.resolve(fixture.english.fileName), APPROVED);
        Path german = Files.write(models.resolve(fixture.german.fileName), APPROVED);
        VerifiedModelProvenance.markVerified(filesDir, german.toFile(), fixture.german);
        SpokenLanguages.write(filesDir, List.of("en", "de"));
        PackCoveragePlan plan = PackCoveragePlan.plan(List.of("en", "de"), null,
                fixture.packs, fixture.packs, true);
        ScriptedConnections none = new ScriptedConnections();
        TinyAsrBatch coordinator = fixture.coordinator(none, () -> {
            try {
                return SelectionRevision.read(filesDir).revision;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });

        coordinator.begin(plan, fixture.detector, SelectionRevision.read(filesDir).revision);
        SpokenLanguages.write(filesDir, List.of("en", "es"));
        assertEquals(TinyAsrBatch.State.STALE, coordinator.recover().state,
                "changing only a secondary language invalidates a prepared selection");
        assertEquals(List.of("en", "es"), SpokenLanguages.read(filesDir), "the latest choice persists");

        TinyAsrBatch.Snapshot request = coordinator.begin(plan, fixture.detector,
                SelectionRevision.read(filesDir).revision);
        assertEquals(TinyAsrBatch.State.READY, fixture.run(coordinator, request.token).snapshot.state,
                "an unchanged revision can prepare matching cached inputs");
        ModelInstaller.remove(filesDir, fixture.german.fileName);
        assertEquals(TinyAsrBatch.State.STALE, coordinator.recover().state,
                "removing an inactive companion invalidates a ready selection");
        assertEquals("original.gguf", Files.readString(fixture.files.resolve("active_model")),
                "removing the companion leaves the active model marker intact");
        assertTrue(Files.isRegularFile(english), "the other verified input stays installed");
        assertEquals(0, none.openCount, "stale and all-cached plans never reopen the network");
    }

    private static void legacySelectionUpgradesAndRetainsTheBatchReceipt() throws Exception {
        BatchFixture fixture = new BatchFixture(Files.createTempDirectory("ostt-legacy-selection"));
        Files.writeString(fixture.files.resolve("active_model"), "original.gguf");
        Files.writeString(fixture.files.resolve(SpokenLanguages.HINT_FILE), "sk");
        File filesDir = fixture.files.toFile();
        assertEquals(0L, SelectionRevision.read(filesDir).revision, "legacy markers start at revision zero");
        assertFalse(Files.exists(fixture.files.resolve("selection_revision")), "legacy reads do not write");
        ImportedModelSelection.activate(filesDir, "original.gguf");
        assertFalse(SpokenLanguages.writeHint(filesDir, "sk"), "same hint is a no-op on a legacy install");
        assertEquals(0L, SelectionRevision.read(filesDir).revision, "legacy no-ops do not invent a revision");
        fixture.assertPriorSelection();

        UUID token = UUID.randomUUID();
        try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            assertEquals(1L, gate.commitBatch(token).revision, "first durable record upgrades the old install");
        }
        assertTrue(SpokenLanguages.writeHint(filesDir, "de"), "a changed hint updates the revision");
        SelectionRevision.State state = SelectionRevision.read(filesDir);
        assertEquals(2L, state.revision, "ordinary writes advance the persisted revision");
        assertEquals(token, state.completedBatch, "ordinary writes retain the batch recovery receipt");
        assertEquals(1L, state.completedRevision, "receipt keeps its original publication revision");
        assertEquals("de", SpokenLanguages.fixedHint(filesDir), "the latest hint remains visible");

        Files.write(fixture.files.resolve("selection_revision"), new byte[]{1, 2, 3});
        try {
            SpokenLanguages.writeHint(filesDir, "it");
            throw new AssertionError("an invalid durable revision must block selection writes");
        } catch (IOException expected) {
            assertEquals("de", SpokenLanguages.fixedHint(filesDir), "corruption cannot overwrite the hint");
            assertFalse(PackActivation.hasPending(filesDir), "corruption does not start a marker transaction");
        }
    }

    private static void durableBatchStopsWhenItsDetectorFails() throws Exception {
        BatchFixture fixture = new BatchFixture();
        Files.delete(fixture.files.resolve("aux-models/tinylid.bin.gz"));
        fixture.catalog.put(ModelCatalog.tinyLanguageId().id, ModelCatalog.tinyLanguageId());
        PackCoveragePlan plan = PackCoveragePlan.plan(java.util.Arrays.asList("en", "de"), null,
                Collections.emptyList(), fixture.packs, false);
        ScriptedConnections failing = new ScriptedConnections().add(503, new byte[0], headers());
        TinyAsrBatch coordinator = fixture.coordinator(failing);
        TinyAsrBatch.Snapshot request = coordinator.begin(plan, null, 1);
        fixture.assertRunFails(coordinator, request.token, "503");
        assertEquals(1, failing.openCount, "failure of the planned detector prevents both pack transfers");
        assertEquals(ModelCatalog.tinyLanguageId().downloadUrl, failing.firstRequested.toString(),
                "the coordinator uses the compact detector pin from the plan");
        fixture.assertPriorSelection();
    }

    private static void foregroundBatchAttemptPausesRetriesAndCancels() throws Exception {
        BatchFixture fixture = new BatchFixture();
        ScriptedConnections firstNetwork = new ScriptedConnections();
        TinyAsrBatch firstOwner = fixture.coordinator(firstNetwork);
        TinyAsrServiceTransfer first = TinyAsrServiceTransfer.begin(firstOwner, fixture.plan(), fixture.detector, 1);
        assertEquals(0, firstNetwork.openCount, "recording foreground consent does not begin traffic");
        assertEquals(TinyAsrServiceTransfer.State.RUNNING, first.running(0).state, "the service can show queued progress");
        firstNetwork.add(200, APPROVED, headers()).add(200, APPROVED, headers(), first.handle::interrupt);
        AtomicLong downloaded = new AtomicLong();
        try {
            first.run((bytes, total) -> {
                assertEquals(2L * APPROVED.length, total, "batch progress retains the approved aggregate size");
                downloaded.set(bytes);
            });
            throw new AssertionError("the interrupted service attempt must stop");
        } catch (IOException expected) {
            TinyAsrServiceTransfer.Update paused = first.finished(downloaded.get(), 0L, expected);
            assertEquals(TinyAsrServiceTransfer.State.PAUSED, paused.state, "service stop leaves a paused request");
            assertEquals((long) APPROVED.length, paused.downloaded, "the completed first pack contributes to progress");
        }

        ScriptedConnections retryNetwork = new ScriptedConnections().add(200, APPROVED, headers());
        TinyAsrBatch restarted = fixture.coordinator(retryNetwork);
        assertEquals(first.request.token, restarted.recover().token, "restart recovers the exact request");
        assertEquals(null, TinyAsrServiceTransfer.retry(restarted, UUID.randomUUID()), "stale retry does not enqueue");
        TinyAsrServiceTransfer retry = TinyAsrServiceTransfer.retry(restarted, first.request.token);
        assertFalse(retry == first, "retry is a distinct invocation of the same durable request");
        assertEquals(0, retryNetwork.openCount, "a reserved retry starts only on service admission");
        restarted.run(retry.request.token, retry.handle, (bytes, total) -> downloaded.set(bytes));
        assertEquals(1, retryNetwork.openCount, "retry skips the previously verified first pack");
        assertTrue(retry.cancel(), "explicit cancellation durably revokes READY before a delayed callback");
        assertEquals(TinyAsrBatch.State.CANCELLED, restarted.recover().state, "notification cancellation persists");
        TinyAsrServiceTransfer.Update cancelled = retry.finished(downloaded.get(), 0L, null);
        assertEquals(TinyAsrServiceTransfer.State.CANCELLED, cancelled.state, "late preparation is suppressed");
        assertEquals(0L, cancelled.completedRevision, "cancellation carries no committed revision");
        assertEquals(null, TinyAsrServiceTransfer.retry(restarted, first.request.token), "a revoked token cannot be retried");

        ScriptedConnections none = new ScriptedConnections();
        fixture.assertPriorSelection();
        TinyAsrBatch publisher = fixture.publicationCoordinator(none);
        long revision = SelectionRevision.read(fixture.files.toFile()).revision;
        TinyAsrServiceTransfer replacement = TinyAsrServiceTransfer.begin(publisher, fixture.plan(),
                fixture.detector, revision);
        assertFalse(retry.cancel(), "old invocation cannot cancel a different durable batch");
        long published = replacement.run((bytes, total) -> {});
        assertFalse(replacement.cancel(), "a late cancellation cannot revoke a committed transfer");
        TinyAsrServiceTransfer.Update complete = replacement.finished(0, published, null);
        assertEquals(TinyAsrServiceTransfer.State.INSTALLED, complete.state, "the terminal transfer reports installation");
        assertEquals(revision + 1, complete.completedRevision, "the terminal transfer carries the revision it committed");
        TinyAsrBatch.Snapshot recovered = publisher.recover();
        assertEquals(replacement.request.token, recovered.token, "recovery finds the exact published token");
        assertEquals(published, recovered.completedRevision, "recovery retains the committed revision");
        assertEquals(fixture.english.fileName, recovered.primary, "publication retains the agreed primary");
        assertEquals(java.util.Arrays.asList("en", "de"), SpokenLanguages.read(fixture.files.toFile()),
                "the service publishes both agreed languages");
        assertEquals(0, none.openCount, "a new confirmed request can reuse verified parts without traffic");
    }

    private static void durableBatchPublishesTheExactOrderedPlan() throws Exception {
        Path dataDir = new BatchFixture().files;
        Path alias = Files.createTempDirectory("ostt-app-data-root").resolve("app-files");
        Files.createSymbolicLink(alias, dataDir);
        BatchFixture fixture = new BatchFixture(alias);
        ScriptedConnections network = new ScriptedConnections()
                .add(200, APPROVED, headers()).add(200, APPROVED, headers());
        TinyAsrBatch batch = fixture.publicationCoordinator(network);
        TinyAsrBatch.Prepared ready = fixture.preparePublication(batch);
        long committed = batch.publish(ready, publicationHandle());
        assertEquals(ready.selectionRevision + 1, committed, "the exact plan advances the revision once");
        assertEquals(committed, batch.publish(ready, publicationHandle()), "the same commit is idempotent");
        assertFalse(batch.cancel(ready.snapshot.token), "a published choice cannot be cancelled");
        assertEquals(2, network.openCount, "publishing staged files is offline");
        fixture.assertPublished(batch, committed);
    }

    private static void durableBatchRejectsCancellationTamperingAndCollision() throws Exception {
        for (String blocker : new String[] {"cancel", "tamper", "collision", "interrupt", "selection"}) {
            BatchFixture fixture = new BatchFixture();
            TinyAsrBatch batch = fixture.publicationCoordinator(new ScriptedConnections()
                    .add(200, APPROVED, headers()).add(200, APPROVED, headers()));
            TinyAsrBatch.Prepared ready = fixture.preparePublication(batch);
            Path collision = fixture.files.resolve("models").resolve(fixture.german.fileName);
            if (blocker.equals("cancel")) assertTrue(batch.cancel(ready.snapshot.token), "cancel before commit wins");
            if (blocker.equals("tamper")) Files.write(ready.assets.get(1).file.toPath(), new byte[APPROVED.length]);
            if (blocker.equals("collision")) Files.writeString(collision, "other bytes");
            long revision = ready.selectionRevision;
            if (blocker.equals("selection")) {
                try (SelectionRevision.Gate gate = SelectionRevision.enter(fixture.files.toFile())) {
                    revision = gate.advance().revision;
                }
            }
            ModelDownloadTask.Handle handle = publicationHandle();
            try {
                batch.publish(ready, handle, step -> {
                    if (blocker.equals("interrupt") && step.equals("selection")) handle.interrupt();
                });
                throw new AssertionError("Publication should fail for " + blocker);
            } catch (IOException expected) {
                assertFalse(TinyAsrPublication.hasPending(fixture.files.toFile()), "no unfinished publication");
            }
            assertEquals(revision, SelectionRevision.read(fixture.files.toFile()).revision, "no new selection revision");
            assertEquals("original.gguf", Files.readString(fixture.files.resolve("active_model")), "previous model");
            assertEquals("sk", SpokenLanguages.fixedHint(fixture.files.toFile()), "previous language");
            assertFalse(Files.exists(fixture.files.resolve(TinyAsrPublication.ACTIVE_SELECTION)), "no strict selection");
            assertFalse(Files.exists(fixture.files.resolve("models").resolve(fixture.english.fileName)), "no companion");
            if (blocker.equals("collision")) assertEquals("other bytes", Files.readString(collision), "no replacement");
            else assertFalse(Files.exists(collision), "no new primary");
        }
    }

    private static void durableBatchRecoversAtEachPublicationCheckpoint() throws Exception {
        String[] checkpoints = {"journal", "receipt:" + ModelCatalog.tinyLanguageId().id, "asset:german",
                "receipt:german", "asset:english", "receipt:english", "languages", "hint", "primary",
                "selection", "commit"};
        for (String checkpoint : checkpoints) {
            BatchFixture fixture = new BatchFixture();
            File filesDir = fixture.files.toFile();
            long originalRevision = SelectionRevision.read(filesDir).revision;
            Path strict = fixture.files.resolve(TinyAsrPublication.ACTIVE_SELECTION);
            String priorName = "original-sk" + ModelInstaller.PACK_EXTENSION;
            String priorStrict = "1\n" + originalRevision + "\nsk\n" + priorName + "\n\n";
            Files.writeString(strict, priorStrict);
            Files.writeString(fixture.files.resolve("active_model"), priorName);
            Path priorReceipt = VerifiedModelProvenance.marker(filesDir, fixture.german.fileName).toPath();
            Files.createDirectories(priorReceipt.getParent());
            Files.writeString(priorReceipt, "preexisting receipt bytes\n");
            interruptPublication(fixture, checkpoint);
            assertSelectionUnavailable(filesDir);
            ScriptedConnections none = new ScriptedConnections();
            TinyAsrBatch batch = fixture.publicationCoordinator(none);
            if (checkpoint.equals("hint") || checkpoint.equals("commit")) {
                if (checkpoint.equals("commit")) {
                    UUID token = SelectionRevision.readPublicationRecord(filesDir).completedBatch;
                    assertTrue(token != null, "the completion receipt is available during recovery");
                    assertFalse(batch.cancel(token), "committed requests cannot be cancelled before cleanup");
                }
                PackActivation.recover(filesDir);
                assertFalse(TinyAsrPublication.hasPending(filesDir), "startup recovers interrupted publication");
            }
            TinyAsrBatch.Snapshot request = batch.recover();
            assertFalse(TinyAsrPublication.hasPending(filesDir), "recovery clears pending at " + checkpoint);
            if (checkpoint.equals("commit")) {
                fixture.assertPublished(batch, originalRevision + 1);
                assertFalse(batch.cancel(request.token), "restart cannot revoke a committed result");
            } else {
                assertEquals(originalRevision, SelectionRevision.read(filesDir).revision, "prior revision restored");
                assertEquals(priorName, Files.readString(fixture.files.resolve("active_model")), "prior model restored");
                assertEquals("sk", SpokenLanguages.fixedHint(filesDir), "prior fixed language restored");
                assertTrue(SpokenLanguages.read(filesDir).isEmpty(), "prior language list restored");
                assertEquals(priorStrict, Files.readString(strict), "prior strict marker restored byte for byte");
                assertEquals("preexisting receipt bytes\n", Files.readString(priorReceipt), "prior receipt restored");
                for (ModelDescriptor pack : fixture.packs) {
                    assertFalse(Files.exists(fixture.files.resolve("models").resolve(pack.fileName)), "hidden after rollback");
                    Path part = ModelDownloadTask.batchDirectory(filesDir, request.token).toPath().resolve(pack.id + ".part");
                    assertFileBytes(part, APPROVED, "exact hidden part available for explicit retry");
                }
                assertEquals(TinyAsrBatch.State.READY, request.state, "rollback recovers the original authorized request");
                assertEquals(request.token, batch.recover().token, "repeat recovery is stable");
            }
            assertEquals(0, none.openCount, "process recovery performs no network work");
        }
    }

    private static void legacyWritersRecoverInterruptedPublication() throws Exception {
        BatchFixture settings = new BatchFixture();
        File settingsDir = settings.files.toFile();
        long revision = SelectionRevision.read(settingsDir).revision;
        interruptPublication(settings, "selection");
        assertTrue(SpokenLanguages.writeHint(settingsDir, "it"), "an ordinary setting recovers and updates");
        assertFalse(TinyAsrPublication.hasPending(settingsDir), "ordinary setting clears the pending rollback");
        assertEquals("original.gguf", Files.readString(settings.files.resolve("active_model")), "old model restored");
        assertTrue(SpokenLanguages.read(settingsDir).isEmpty(), "temporary language list removed by rollback");
        assertEquals("it", SpokenLanguages.fixedHint(settingsDir), "new setting follows rollback");
        assertEquals(revision + 1, SelectionRevision.read(settingsDir).revision, "only the ordinary setting commits");

        BatchFixture cache = new BatchFixture();
        File cacheDir = cache.files.toFile();
        interruptPublication(cache, "asset:german");
        assertFalse(ModelInstaller.hasInstalledPackBytes(cacheDir, cache.german),
                "the display cache probe reports pending files as unavailable");
        assertTrue(TinyAsrPublication.hasPending(cacheDir), "the display cache probe leaves recovery to the worker");
        assertFalse(ModelInstaller.hasInstalledPackBytesAfterRecovery(cacheDir, cache.german),
                "legacy download cannot mistake a temporarily promoted file for a cache hit");
        assertFalse(TinyAsrPublication.hasPending(cacheDir), "the cache probe recovers pending rollback");

        BatchFixture installer = new BatchFixture();
        File installDir = installer.files.toFile();
        interruptPublication(installer, "asset:german");
        Path legacyPart = Files.write(installer.files.resolve("legacy-german.part"), APPROVED);
        assertEquals(installer.german.fileName, ModelInstaller.installVerified(
                installDir, legacyPart.toFile(), installer.german), "legacy install rechecks after rollback");
        File installed = installer.files.resolve("models").resolve(installer.german.fileName).toFile();
        assertTrue(VerifiedModelProvenance.isVerified(installDir, installed, installer.german),
                "the receipt belongs to a verified installed model");
        assertFalse(TinyAsrPublication.hasPending(installDir), "legacy install clears the pending rollback");
    }

    private static void invalidPublicationBlocksSelectionReadsAndWrites() throws Exception {
        BatchFixture fixture = new BatchFixture();
        File filesDir = fixture.files.toFile();
        Path journal = Files.write(fixture.files.resolve("tinyasr_publication.pending"), new byte[]{1, 2, 3});
        assertSelectionUnavailable(filesDir);
        try {
            SpokenLanguages.writeHint(filesDir, "it");
            throw new AssertionError("a corrupt journal must block a later settings write");
        } catch (IOException expected) {
            assertEquals("sk", SpokenLanguages.fixedHint(filesDir), "fixed hint was preserved");
            assertFileBytes(journal, new byte[]{1, 2, 3}, "a failed recovery preserves the pending journal");
        }
    }

    private static void interruptPublication(BatchFixture fixture, String checkpoint) throws Exception {
        Process child = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(),
                "-cp", System.getProperty("java.class.path"), ModelDownloadBoundaryTest.class.getName(),
                "publish-batch", fixture.files.toString(), checkpoint).inheritIO().start();
        try {
            assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "child ran through " + checkpoint);
            assertEquals(73, child.exitValue(), "child died at " + checkpoint);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
        assertTrue(TinyAsrPublication.hasPending(fixture.files.toFile()), "journal survives " + checkpoint);
    }

    private static void assertSelectionUnavailable(File filesDir) throws IOException {
        try {
            SelectionRevision.read(filesDir);
            throw new AssertionError("a pending publication must block a new revision read");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("recovery is pending"), "read requires recovery");
        }
        try (SelectionRevision.Gate gate = SelectionRevision.enter(filesDir)) {
            try {
                gate.read();
                throw new AssertionError("a pending publication must block a new selection snapshot");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("recovery is pending"), "snapshot requires recovery");
            }
        }
    }

    private static ModelDownloadTask.Handle publicationHandle() {
        return new ModelDownloadTask.Handle(new AtomicBoolean());
    }

    private static final class BatchFixture {
        final Path files;
        final AtomicLong revision = new AtomicLong(1);
        final ModelDescriptor english = pack("english", "en");
        final ModelDescriptor german = pack("german", "de");
        final ModelDescriptor detector = languageArtifact(ModelCatalog.tinyLanguageId().id, "tinylid.bin.gz", true);
        final Map<String, ModelDescriptor> catalog = new HashMap<>();
        final List<ModelDescriptor> packs = java.util.Arrays.asList(english, german);

        BatchFixture() throws Exception {
            this(withLanguage("sk"));
            Files.writeString(files.resolve("active_model"), "original.gguf");
            Files.createDirectories(files.resolve("aux-models"));
            Files.write(files.resolve("aux-models/tinylid.bin.gz"), APPROVED);
        }

        BatchFixture(Path files) throws Exception {
            this.files = files;
            for (ModelDescriptor artifact : java.util.Arrays.asList(english, german, detector)) {
                catalog.put(artifact.id, artifact);
            }
        }

        PackCoveragePlan plan() {
            return PackCoveragePlan.plan(java.util.Arrays.asList("en", "de"), null, Collections.emptyList(),
                    packs, true);
        }

        TinyAsrBatch coordinator(ScriptedConnections connections) {
            return coordinator(connections, revision::get);
        }

        TinyAsrBatch coordinator(ScriptedConnections connections, LongSupplier currentRevision) {
            return new TinyAsrBatch(files.toFile(), currentRevision, catalog::get,
                    (root, stage, descriptor, listener, handle) ->
                            ModelDownloadTask.stageForBatch(root, stage, descriptor, listener, handle, connections));
        }

        TinyAsrBatch publicationCoordinator(ScriptedConnections connections) {
            return new TinyAsrBatch(files.toFile(), () -> {
                try {
                    return SelectionRevision.read(files.toFile()).revision;
                } catch (IOException failure) {
                    return -1;
                }
            }, catalog::get, (root, stage, descriptor, listener, handle) ->
                    ModelDownloadTask.stageForBatch(root, stage, descriptor, listener, handle, connections));
        }

        TinyAsrBatch.Prepared preparePublication(TinyAsrBatch coordinator) throws Exception {
            PackCoveragePlan choice = PackCoveragePlan.plan(java.util.Arrays.asList("de", "en"), null,
                    Collections.emptyList(), packs, true);
            long revision = SelectionRevision.read(files.toFile()).revision;
            return run(coordinator, coordinator.begin(choice, detector, revision).token);
        }

        void assertPublished(TinyAsrBatch coordinator, long revision) throws Exception {
            TinyAsrBatch.Snapshot complete = coordinator.recover();
            assertEquals(TinyAsrBatch.State.COMPLETE, complete.state, "the committed receipt completes the request");
            SelectionRevision.State state = SelectionRevision.read(files.toFile());
            assertEquals(complete.token, state.completedBatch, "receipt identifies the exact request");
            assertEquals(revision, state.completedRevision, "the commit receipt includes its revision");
            assertEquals(german.fileName, Files.readString(files.resolve("active_model")), "first checked route is primary");
            assertEquals(java.util.Arrays.asList("de", "en"), SpokenLanguages.read(files.toFile()), "selected route order");
            assertEquals("", SpokenLanguages.fixedHint(files.toFile()), "multilingual publication removes the fixed hint");
            String record = "1\n" + revision + "\nde,en\n" + german.fileName + "," + english.fileName
                    + "\n" + detector.fileName + "\n";
            assertEquals(record, Files.readString(files.resolve(TinyAsrPublication.ACTIVE_SELECTION)), "exact strict manifest");
            for (ModelDescriptor pack : packs) {
                File path = files.resolve("models").resolve(pack.fileName).toFile();
                assertTrue(VerifiedModelProvenance.isVerified(files.toFile(), path, pack), "verified live model receipt");
            }
            File auxiliary = files.resolve(ModelInstaller.AUXILIARY_DIRECTORY).resolve(detector.fileName).toFile();
            assertTrue(VerifiedModelProvenance.isVerified(files.toFile(), auxiliary, detector), "chosen detector receipt");
        }

        TinyAsrBatch.Prepared run(TinyAsrBatch coordinator, UUID token) throws IOException {
            return coordinator.run(token, new ModelDownloadTask.Handle(new AtomicBoolean()), (n, total) -> {});
        }

        void assertRunFails(TinyAsrBatch coordinator, UUID token, String expected) throws Exception {
            try {
                run(coordinator, token);
                throw new AssertionError("batch unexpectedly completed");
            } catch (IOException failure) {
                assertTrue(failure.getMessage().contains(expected), "wrong failure: " + failure.getMessage());
            }
        }

        void assertPriorSelection() throws Exception {
            assertEquals("original.gguf", Files.readString(files.resolve("active_model")), "active model unchanged");
            assertEquals("sk", SpokenLanguages.fixedHint(files.toFile()), "fixed language unchanged");
            assertTrue(SpokenLanguages.read(files.toFile()).isEmpty(), "no batch language list published");
            assertFalse(Files.exists(files.resolve("model_provenance")), "no install receipts published");
        }
    }

    private static void batchStagesPacksAndDetectorWithoutPublishing() throws Exception {
        Path files = withLanguage("sk");
        byte[] previous = "original.gguf".getBytes(StandardCharsets.UTF_8);
        Files.write(files.resolve("active_model"), previous);
        UUID batch = UUID.randomUUID();
        ModelDescriptor english = pack("english", "en");
        ModelDescriptor german = pack("german", "de");
        ModelDescriptor detector = languageArtifact("detector", "tinylid.bin.gz", true);

        for (ModelDescriptor artifact : new ModelDescriptor[] {english, german, detector}) {
            StageResult result = stage(files, batch, artifact,
                    new ScriptedConnections().add(200, APPROVED, headers("ETag", "\"stable\"")),
                    new AtomicBoolean());
            Path hidden = files.resolve("models/.downloads/batch-" + batch + "/" + artifact.id + ".part");
            assertEquals(null, result.failure, "the pinned asset stages successfully");
            assertEquals(hidden.toFile(), result.part, "verification returns the hidden batch part");
            assertFileBytes(hidden, APPROVED, "the hidden part keeps exact verified bytes");
            assertFalse(Files.exists(files.resolve((artifact.auxiliary ? "aux-models/" : "models/")
                    + artifact.fileName)), "staging exposes no installed artifact");
            assertFalse(Files.exists(files.resolve("model_provenance/" + artifact.fileName + ".verified")),
                    "staging writes no installed provenance");
            assertFileBytes(files.resolve("active_model"), previous, "staging never switches the active model");
            assertEquals("sk", SpokenLanguages.fixedHint(files.toFile()), "staging never changes the language");
        }

        ScriptedConnections offline = new ScriptedConnections();
        StageResult reopened = stage(files, batch, english, offline, new AtomicBoolean());
        assertTrue(reopened.part != null && reopened.failure == null, "a complete hidden part verifies offline");
        assertEquals(0, offline.openCount, "a complete hidden part needs no connection");

        Path lockPath = files.resolve("models/.downloads/download.lock");
        try (RandomAccessFile access = new RandomAccessFile(lockPath.toFile(), "rw");
             FileLock ignored = access.getChannel().lock()) {
            StageResult busy = stage(files, batch, english, offline, new AtomicBoolean());
            assertEquals("Another model download is already running.", busy.failure,
                    "batch staging uses the existing transfer lock");
            assertFileBytes(reopened.part.toPath(), APPROVED, "a conflicting stage cannot touch existing bytes");
        }
    }

    private static void batchCancellationAndIntegrityFailureStayIsolated() throws Exception {
        Path files = withLanguage("sk");
        ModelDescriptor english = pack("english", "en");
        ModelDescriptor german = pack("german", "de");
        UUID batch = UUID.randomUUID();
        UUID earlierBatch = UUID.randomUUID();
        Path downloads = files.resolve("models/.downloads");
        Path older = downloads.resolve("batch-" + earlierBatch + "/german.part");
        Files.createDirectories(older.getParent());
        Files.write(older, APPROVED);
        Files.write(downloads.resolve("german.part"), new byte[] {1});
        Files.writeString(downloads.resolve("german.validator"), "\"ordinary\"");
        Files.writeString(downloads.resolve("german.language"), "de");
        StageResult first = stage(files, batch, english,
                new ScriptedConnections().add(200, APPROVED, headers()), new AtomicBoolean());
        assertTrue(first.part != null, "the first staged part exists");

        AtomicBoolean cancelled = new AtomicBoolean();
        StageResult cancelledResult = stage(files, batch, german, new ScriptedConnections().add(
                200, APPROVED, headers(), () -> cancelled.set(true)), cancelled);
        assertEquals("Download cancelled.", cancelledResult.failure, "batch part reports explicit cancellation");
        assertEquals(null, cancelledResult.part, "a cancelled part is never handed off");

        byte[] tampered = APPROVED.clone();
        tampered[0] ^= 1;
        StageResult corrupt = stage(files, batch, german,
                new ScriptedConnections().add(200, tampered, headers()), new AtomicBoolean());
        assertEquals("Downloaded file failed integrity verification.", corrupt.failure,
                "the correct length alone cannot establish integrity");
        assertEquals(null, corrupt.part, "a corrupt part is never handed off");
        assertFalse(Files.exists(first.part.toPath().resolveSibling("german.part")), "failed part is removed");
        assertFileBytes(first.part.toPath(), APPROVED, "failure leaves the previous batch part intact");
        assertFileBytes(older, APPROVED, "failure leaves a different request's part intact");
        assertFileBytes(downloads.resolve("german.part"), new byte[] {1}, "the ordinary part is untouched");
        assertEquals("\"ordinary\"", Files.readString(downloads.resolve("german.validator")),
                "the ordinary validator is preserved");
        assertEquals("de", PackSetup.remembered(files.toFile(), german), "ordinary pack choice is preserved");
        assertEquals("sk", SpokenLanguages.fixedHint(files.toFile()), "failure leaves the earlier language");
    }

    private static void batchRetryResumesItsOwnPrefix() throws Exception {
        Path files = withLanguage("sk");
        ModelDescriptor pack = pack("english", "en");
        UUID batch = UUID.randomUUID();
        String validator = "\"stable\"";
        byte[] prefix = java.util.Arrays.copyOf(APPROVED, 8);
        byte[] suffix = java.util.Arrays.copyOfRange(APPROVED, prefix.length, APPROVED.length);
        ScriptedConnections broken = new ScriptedConnections()
                .add(200, prefix, headers("ETag", validator)).add(503, new byte[0], headers());
        StageResult interrupted = stage(files, batch, pack, broken, new AtomicBoolean());
        assertTrue(interrupted.failure != null && interrupted.part == null, "a retryable failure leaves stage only");
        Path hidden = files.resolve("models/.downloads/batch-" + batch + "/english.part");
        assertFileBytes(hidden, prefix, "retryable failure retains a valid prefix in its own batch");
        String range = "bytes " + prefix.length + "-" + (APPROVED.length - 1) + "/" + APPROVED.length;
        ScriptedConnections remaining = new ScriptedConnections().add(206, suffix,
                headers("ETag", validator, "Content-Range", range));
        StageResult resumed = stage(files, batch, pack, remaining, new AtomicBoolean());
        assertEquals(hidden.toFile(), resumed.part, "explicit retry verifies the same hidden part");
        assertEquals("bytes=" + prefix.length + "-", remaining.firstOpened.requestHeaders.get("Range"),
                "the shared transport requests just the remaining bytes");
        assertEquals(validator, remaining.firstOpened.requestHeaders.get("If-Range"),
                "the shared transport preserves the batch's validator");
        assertFileBytes(hidden, APPROVED, "the resumed stage contains the pinned bytes");
    }

    private static StageResult stage(Path files, UUID batch, ModelDescriptor model,
                                     ScriptedConnections connections, AtomicBoolean cancelled) {
        StageResult result = new StageResult();
        ModelDownloadTask.stageForBatch(files.toFile(), batch, model, result,
                new ModelDownloadTask.Handle(cancelled), connections);
        return result;
    }

    private static void unfinishedPacksLeaveTheSavedLanguagesAlone() throws Exception {
        ModelDescriptor pack = pack("first", "cs", "sk");
        for (boolean cancel : new boolean[] {true, false}) {
            Path files = withLanguage("en");
            choose(files, pack, "sk");
            AtomicBoolean cancelled = new AtomicBoolean();
            Result result = run(files, pack, cancel
                    ? new ScriptedConnections().add(200, APPROVED, headers("ETag", "v1"), () -> cancelled.set(true))
                    : new ScriptedConnections().add(500, new byte[0], headers()), cancelled);
            assertTrue(result.failure != null && result.complete == null, "the pack download does not finish");
            assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "saved language after cancel=" + cancel);
            assertEquals(cancel ? null : "sk", PackSetup.remembered(files.toFile(), pack),
                    "only a failed download can be resumed with its answer");
        }
    }

    private static void aCorruptCompletePackKeepsTheLanguageChoiceForRetry() throws Exception {
        ModelDescriptor pack = pack("corrupt", "cs", "sk");
        Path files = withLanguage("en");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        choose(files, pack, "sk");
        Path downloads = files.resolve("models/.downloads");
        Path part = Files.write(downloads.resolve(pack.id + ".part"), new byte[APPROVED.length]);
        Path validator = Files.writeString(downloads.resolve(pack.id + ".validator"), "v1");

        ScriptedConnections offline = new ScriptedConnections();
        Result corrupt = run(files, pack, offline, new AtomicBoolean());
        assertEquals("Downloaded file failed integrity verification.", corrupt.failure,
                "a complete part from a previous process still needs the pinned digest");
        assertEquals(0, offline.openCount, "a complete staged part is verified locally");
        assertFalse(Files.exists(part), "corrupt bytes are discarded");
        assertFalse(Files.exists(validator), "the corrupt part's validator is discarded");
        assertFalse(Files.exists(files.resolve("models").resolve(pack.fileName)), "the pack is not installed");
        assertEquals("original.gguf", Files.readString(files.resolve("active_model")), "the old model stays active");
        assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "the old language stays active");
        assertEquals("sk", PackSetup.remembered(files.toFile(), pack), "retry retains the pending choice");

        ScriptedConnections clean = new ScriptedConnections().add(200, APPROVED, headers("ETag", "v2"));
        assertEquals(pack.fileName, run(files, pack, clean, new AtomicBoolean()).complete,
                "a fresh transfer installs the exact bytes");
        assertEquals(null, clean.firstOpened.requestHeaders.get("Range"), "retry starts from zero");
        assertEquals("sk", SpokenLanguages.fixedHint(files.toFile()), "the exact pack saves the pending choice");
    }

    private static void aStorageFailureKeepsTheCompletePackAndValidator() throws Exception {
        ModelDescriptor pack = pack("storage-failure", "cs", "sk");
        Path files = withLanguage("en");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        choose(files, pack, "sk");
        Path downloads = files.resolve("models/.downloads");
        Path part = Files.write(downloads.resolve(pack.id + ".part"), APPROVED);
        Path validator = Files.writeString(downloads.resolve(pack.id + ".validator"), "v1");
        Path installLock = files.resolve("model_install.lock");
        Files.delete(installLock);
        Files.createDirectory(installLock);

        ScriptedConnections offline = new ScriptedConnections();
        Result blocked = run(files, pack, offline, new AtomicBoolean());
        assertEquals("Network or storage error. Tap Download to retry.", blocked.failure,
                "installer I/O is distinct from a staged size or digest mismatch");
        assertFileBytes(part, APPROVED, "storage failure keeps all staged bytes");
        assertEquals("v1", Files.readString(validator), "storage failure keeps the validator");
        assertEquals("sk", PackSetup.remembered(files.toFile(), pack), "storage failure keeps the pending choice");
        assertEquals("original.gguf", Files.readString(files.resolve("active_model")), "the old model stays active");
        assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "the old language stays active");

        Files.delete(installLock);
        assertEquals(pack.fileName, run(files, pack, offline, new AtomicBoolean()).complete,
                "the complete part installs after private storage recovers");
        assertEquals(0, offline.openCount, "both attempts use the complete local part");
    }

    private static void aPackResumedAfterProcessDeathSavesItsLanguage() throws Exception {
        ModelDescriptor pack = pack("first", "cs", "sk");
        Path files = withLanguage("en");
        choose(files, pack, "sk");
        // The process died here: only files are left, and no callback ran.
        Path downloads = files.resolve("models/.downloads");
        Files.write(downloads.resolve(pack.id + ".part"), java.util.Arrays.copyOf(APPROVED, 8));
        Files.write(downloads.resolve(pack.id + ".validator"), "v1".getBytes(StandardCharsets.UTF_8));
        assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "process death changes no language");
        // Resuming plans again without an answer from the user.
        PackSetup resumed = PackSetup.plan(files.toFile(), pack, null, "en", PackSetup.remembered(files.toFile(), pack));
        assertEquals(PackSetup.Step.SAVE, resumed.step, "resuming does not ask again");
        resumed.remember(files.toFile(), pack);
        Result result = run(files, pack, new ScriptedConnections().add(206,
                java.util.Arrays.copyOfRange(APPROVED, 8, APPROVED.length), headers("Content-Range",
                        "bytes 8-" + (APPROVED.length - 1) + "/" + APPROVED.length, "ETag", "v1")), new AtomicBoolean());
        assertEquals(null, result.failure, "the pack resumes");
        assertFileBytes(files.resolve("active_model"), pack.fileName.getBytes(StandardCharsets.UTF_8), "pack selected");
        assertEquals("sk", SpokenLanguages.fixedHint(files.toFile()), "the installed pack saves its language");
        assertEquals(null, PackSetup.remembered(files.toFile(), pack), "nothing is left to apply twice");
    }

    private static void aLatePackCancellationPreservesTheCurrentModelAndLanguages() throws Exception {
        ModelDescriptor pack = pack("late", "cs", "sk");
        Path files = withLanguage("en");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        choose(files, pack, "sk");
        Path staged = files.resolve("models/.downloads").resolve(pack.id + ".part");
        Path destination = files.resolve("models").resolve(pack.fileName);
        Files.write(staged, APPROVED);
        try {
            ModelInstaller.installVerified(files.toFile(), staged.toFile(), pack, () -> Files.exists(destination));
            throw new AssertionError("Cancellation before activation must stop the install");
        } catch (IOException expected) {
            assertEquals("Download cancelled.", expected.getMessage(), "cancel is recognized after verification");
        }
        assertFileBytes(files.resolve("active_model"), "original.gguf".getBytes(StandardCharsets.UTF_8),
                "the original remains active after cancel");
        assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "cancel preserves the fixed language");
        assertFileBytes(staged, APPROVED, "the worker can discard the restored staging file");
        assertTrue(!Files.exists(destination), "a canceled pack is not left installed");
    }

    private static void aFailedPackActivationCanBeRetried() throws Exception {
        ModelDescriptor pack = pack("uncommitted", "cs", "sk");
        Path files = withLanguage("en");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        SpokenLanguages.write(files.toFile(), java.util.Arrays.asList("en", "de"));
        choose(files, pack, "sk");
        Path blocked = Files.createDirectory(files.resolve("active_model.tmp"));
        Result result = run(files, pack, new ScriptedConnections().add(200, APPROVED, headers("ETag", "v1")),
                new AtomicBoolean());
        assertTrue(result.failure != null && result.complete == null, "activation failure reaches the worker");
        assertFileBytes(files.resolve("active_model"), "original.gguf".getBytes(StandardCharsets.UTF_8),
                "the original remains active after failure");
        assertEquals(java.util.Arrays.asList("en", "de"), SpokenLanguages.read(files.toFile()),
                "activation failure restores the original list");
        assertEquals("", SpokenLanguages.fixedHint(files.toFile()), "activation failure preserves automatic mode");
        assertEquals("sk", PackSetup.remembered(files.toFile(), pack), "retry retains its choice");
        assertTrue(!Files.exists(files.resolve("models").resolve(pack.fileName)), "the failed pack is still staged");

        Files.delete(blocked);
        Result retry = run(files, pack, new ScriptedConnections(), new AtomicBoolean());
        assertEquals(pack.fileName, retry.complete, "retry verifies and installs the complete staged pack");
        assertEquals(java.util.Arrays.asList("en", "de", "sk"), SpokenLanguages.read(files.toFile()),
                "a successful retry saves the chosen language");
    }

    private static void aKilledPackActivationRestoresThePreviousSettings() throws Exception {
        Path files = withLanguage("en");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        long beforeCrash = SelectionRevision.read(files.toFile()).revision;
        ModelDescriptor pack = pack("crash", "cs", "sk");
        choose(files, pack, "sk");
        Path part = files.resolve("models/.downloads/crash.part");
        Files.write(part, APPROVED);

        // The child blocks opening the active pointer's temporary file, after
        // the preferences changed and the verified pack reached its destination.
        Path fifo = files.resolve("active_model.tmp");
        assertEquals(0, new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor(), "activation fixture");
        Process child = new ProcessBuilder(
                new File(System.getProperty("java.home"), "bin/java").getPath(),
                "-ea", "-cp", System.getProperty("java.class.path"),
                ModelDownloadBoundaryTest.class.getName(), files.toString()).inheritIO().start();
        try {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(25);
            while (child.isAlive() && !"sk".equals(SpokenLanguages.fixedHint(files.toFile()))
                    && System.nanoTime() < deadline) {
                Thread.sleep(25L);
            }
            assertEquals("sk", SpokenLanguages.fixedHint(files.toFile()), "the child reached the activation boundary");
            assertTrue(child.isAlive(), "the child is waiting on the pointer publication");
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "child process exited");
            Files.delete(fifo);
        }
        assertFileBytes(files.resolve("active_model"), "original.gguf".getBytes(StandardCharsets.UTF_8),
                "the process died before changing its active model");
        assertTrue(!Files.exists(part), "interrupted install left the pack at its destination");
        assertTrue(VerifiedModelProvenance.isVerified(files.toFile(), files.resolve("models")
                .resolve(pack.fileName).toFile(), pack), "the destination already has its verification receipt");

        try {
            SelectionRevision.read(files.toFile());
            throw new AssertionError("an interrupted activation cannot authorize a selection read");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("recovery is pending"), "read requires recovery");
        }
        PackActivation.recover(files.toFile());
        assertTrue(SelectionRevision.read(files.toFile()).revision > beforeCrash,
                "recovery cannot revive a reader from before the interrupted install");
        assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "startup rolls back the incomplete language edit");
        assertFileBytes(files.resolve("active_model"), "original.gguf".getBytes(StandardCharsets.UTF_8),
                "startup keeps the old model");
        SpokenLanguages.write(files.toFile(), java.util.Arrays.asList("en", "de"));
        PackActivation.recover(files.toFile());
        assertEquals(java.util.Arrays.asList("en", "de"), SpokenLanguages.read(files.toFile()),
                "later user edits survive repeated startup recovery");
        Result retry = run(files, pack, url -> { throw new AssertionError("retry touched the network"); },
                new AtomicBoolean());
        assertEquals(pack.fileName, retry.complete, "explicit Retry completes the already-verified pack");
        assertEquals(java.util.Arrays.asList("en", "de", "sk"), SpokenLanguages.read(files.toFile()),
                "retry incorporates the user's later languages");
    }

    private static void aDestinationOnlyDownloadCanBeRetriedOffline() throws Exception {
        ModelDescriptor pack = pack("destination", "hi", "ur");
        Path files = withLanguage("en");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        choose(files, pack, "hi");
        Path destination = files.resolve("models").resolve(pack.fileName);
        byte[] wrong = APPROVED.clone();
        wrong[0]++;
        Files.write(destination, wrong);
        ModelDownloadTask.ConnectionFactory offline = url -> { throw new AssertionError("retry touched the network"); };
        Result rejected = run(files, pack, offline, new AtomicBoolean());
        assertTrue(rejected.failure != null && rejected.complete == null, "retry rechecks the digest of destination bytes");
        assertFileBytes(destination, wrong, "retry preserves a conflicting destination");
        assertEquals("en", SpokenLanguages.fixedHint(files.toFile()), "digest failure cannot apply the pack's language");
        Files.write(destination, APPROVED);
        Result completed = run(files, pack, offline, new AtomicBoolean());
        assertEquals(pack.fileName, completed.complete, "locally verified bytes complete without a prior receipt");
        assertEquals("hi", SpokenLanguages.fixedHint(files.toFile()), "the successful retry applies the pack's language");
        assertTrue(VerifiedModelProvenance.isVerified(files.toFile(), destination.toFile(), pack),
                "retry writes the receipt before activation");
    }

    private static void packsDownloadedInTurnKeepEachOthersLanguages() throws Exception {
        ModelDescriptor first = pack("first", "cs", "sk");
        ModelDescriptor second = pack("second", "ur", "mr");
        Path files = withLanguage("en");
        choose(files, first, "sk");
        run(files, first, new ScriptedConnections().add(500, new byte[0], headers()), new AtomicBoolean());
        choose(files, second, "mr");
        assertEquals(null, run(files, second, new ScriptedConnections().add(200, APPROVED, headers("ETag", "v1")),
                new AtomicBoolean()).failure, "the second pack installs first");
        assertEquals("mr", SpokenLanguages.fixedHint(files.toFile()), "each pack saves its own language");
        // Both languages are wanted by the time the first one is resumed.
        SpokenLanguages.write(files.toFile(), java.util.Arrays.asList("en", "mr"));
        assertEquals(null, run(files, first, new ScriptedConnections().add(200, APPROVED, headers("ETag", "v1")),
                new AtomicBoolean()).failure, "the first pack installs second");
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList("en", "mr", "sk")),
                new java.util.HashSet<>(SpokenLanguages.read(files.toFile())), "no language is lost");
    }

    /** The detector comes first, so its failure ends the setup before the pack is requested. */
    private static void aFailedDetectorLeavesTheSavedLanguagesAlone() throws Exception {
        java.io.File files = withLanguage("fa").toFile();
        ModelDescriptor hindi = ModelCatalog.findByFileName("hi-mr-ur.tzf.gz");
        ModelDescriptor persian = ModelCatalog.findByFileName("fa.tzf.gz");
        PackSetupTest.install(files, persian);
        PackSetup setup = PackSetup.plan(files, hindi, persian, "fa", "hi");
        assertEquals(java.util.Arrays.asList("fa", "hi"), setup.languages, "both packs are wanted");
        ModelDescriptor detector = setup.missingDetector(files, hindi);
        assertEquals(ModelCatalog.tinyLanguageId(), detector, "two languages need the detector");
        Result result = run(files.toPath(), detector,
                new ScriptedConnections().add(500, new byte[0], headers()), new AtomicBoolean());
        assertTrue(result.failure != null, "the detector fails");
        assertEquals("fa", SpokenLanguages.fixedHint(files), "saved language");
        assertTrue(SpokenLanguages.read(files).isEmpty(), "no list is saved");
        assertEquals(java.util.Collections.singletonList(persian), ModelGuidance.packsInUse(files, persian),
                "the current pack stays in use");
    }

    private static Path withLanguage(String code) throws Exception {
        Path files = Files.createTempDirectory("ostt-pack-languages-test");
        SpokenLanguages.write(files.toFile(), Collections.singletonList(code));
        return files;
    }

    private static void choose(Path files, ModelDescriptor pack, String language) throws Exception {
        PackSetup.plan(files.toFile(), pack, null, "en", language).remember(files.toFile(), pack);
    }

    private static ModelDescriptor pack(String name, String... languages) throws Exception {
        return languageArtifact(name, name + ModelInstaller.PACK_EXTENSION, false, languages);
    }

    private static ModelDescriptor languageArtifact(String name, String fileName, boolean auxiliary,
                                                    String... languages) throws Exception {
        return new ModelDescriptor(name, name, ModelCatalog.TINY_ASR, "test",
                fileName, APPROVED.length, sha256(APPROVED),
                "https://huggingface.co/example/" + name, "https://huggingface.co/example", "test-license",
                "https://example.invalid/license", Collections.singleton("arm64-v8a"),
                false, false, new java.util.LinkedHashSet<>(java.util.Arrays.asList(languages)),
                ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
                ModelDescriptor.Capability.UNKNOWN, ModelDescriptor.Capability.UNKNOWN,
                1, 1, ModelDescriptor.Provenance.EXACT_PINNED, auxiliary);
    }

    private static void blossomArchiveInstallsOnlyAsAuxiliaryDownload() throws Exception {
        for (String host : new String[] {"media.primal.net", "r2a.primal.net"}) {
            verifyBlossomArchiveRedirect(host);
        }
        Result result = run(Files.createTempDirectory("ostt-archive-speech-test"), archive(APPROVED, false),
                new ScriptedConnections().add(200, APPROVED, headers("ETag", "v1")),
                new AtomicBoolean());
        assertTrue(result.failure != null && result.complete == null,
                "a speech model descriptor cannot install an archive");

        for (String host : new String[] {"https://primal.net/x", "https://evil.primal.net/x",
                "https://blossom.primal.net.evil.example/x", "http://blossom.primal.net/x",
                "https://media.primal.net.example/x", "http://media.primal.net/x"}) {
            boolean rejected = false;
            try {
                ModelDownloadTask.requireAllowedHttps(new URL(host));
            } catch (IOException expected) {
                rejected = true;
            }
            assertTrue(rejected, "only approved HTTPS hosts are trusted: " + host);
        }
        assertTrue(ModelInstaller.isSafeArchiveName("pack.zip")
                        && !ModelInstaller.isSafeArchiveName("../pack.zip")
                        && !ModelInstaller.isSafeModelName("pack.zip"),
                "archive names are separate from speech model names");
    }


    private static void verifyBlossomArchiveRedirect(String mediaHost) throws Exception {
        String sha = sha256(APPROVED);
        Path files = Files.createTempDirectory("ostt-blossom-archive-test");
        ScriptedConnections connections = new ScriptedConnections()
                .add(302, new byte[0], headers("Location",
                        "https://" + mediaHost + "/uploads2/x/" + sha))
                .add(200, APPROVED, headers("ETag", "v1"));
        Result result = run(files, archive(APPROVED, true), connections, new AtomicBoolean());
        assertEquals(null, result.failure, "a pinned Blossom archive downloads");
        assertEquals("pack.zip", result.complete, "the archive installs under its pinned name");
        assertFileBytes(files.resolve("aux-models/pack.zip"), APPROVED,
                "the archive lands in auxiliary storage, never with speech models");
        assertFalse(Files.exists(files.resolve("models/pack.zip")),
                "speech model storage stays free of archives");
        assertFalse(Files.exists(files.resolve("active_model")),
                "an auxiliary archive never becomes the active speech model");
        VerifiedModelProvenance.forget(files.toFile(), "pack.zip");
        assertFalse(Files.exists(files.resolve("model_provenance/pack.zip.verified")),
                "archive provenance markers can be removed");

    }

    private static ModelDescriptor archive(byte[] bytes, boolean auxiliary) throws Exception {
        String sha = sha256(bytes);
        return new ModelDescriptor("test-pack", "Test pack", "test", "test",
                "pack.zip", bytes.length, sha, "https://blossom.primal.net/" + sha + ".zip",
                "https://example.invalid/source", "test-license",
                "https://example.invalid/license", Collections.singleton("arm64-v8a"),
                false, false, Collections.singleton("en"),
                ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
                ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
                1, 1, ModelDescriptor.Provenance.EXACT_PINNED, auxiliary);
    }

    private static void disallowedRedirectAndRedirectLimitFailClosed() throws Exception {
        Path files = Files.createTempDirectory("ostt-redirect-test");
        ScriptedConnections disallowed = new ScriptedConnections()
                .add(302, new byte[0], headers("Location", "https://evil.example/model.gguf"));
        Result result = run(files, descriptor(APPROVED), disallowed, new AtomicBoolean());
        assertEquals("Download host is not trusted.", result.failure,
                "redirect host family is revalidated before follow");
        assertFalse(Files.exists(files.resolve("models/verified.gguf")),
                "disallowed redirect never installs");

        ScriptedConnections loop = new ScriptedConnections();
        for (int i = 0; i < 6; i++) {
            loop.add(302, new byte[0], headers("Location",
                    "https://huggingface.co/example/redirect-" + i));
        }
        result = run(Files.createTempDirectory("ostt-redirect-limit-test"),
                descriptor(APPROVED), loop, new AtomicBoolean());
        assertEquals("Too many download redirects.", result.failure,
                "redirect chain is bounded");
    }

    private static void ignoredRangeAndMismatchedValidatorRestartFromZero() throws Exception {
        String prefix = "approved ";
        Path resumed = staged("ostt-range-resume-test", prefix, "stable-tag");
        Path orphan = resumed.resolve("models/.downloads/test-model.part.replacement.part");
        Files.writeString(orphan, "unfinished replacement");
        ScriptedConnections matchingRange = new ScriptedConnections()
                .add(206, "model bytes".getBytes(StandardCharsets.UTF_8), headers(
                        "Content-Range", "bytes " + prefix.length() + "-"
                                + (APPROVED.length - 1) + "/" + APPROVED.length,
                        "ETag", "stable-tag"));
        Result result = run(resumed, descriptor(APPROVED), matchingRange, new AtomicBoolean());
        assertEquals("verified.gguf", result.complete,
                "matching validator and range append the exact tail");
        assertFalse(Files.exists(orphan), "the next download clears an abandoned replacement");
        assertEquals("bytes=" + prefix.length() + "-",
                matchingRange.firstOpened.requestHeaders.get("Range"),
                "resume emits the exact Range request");
        assertEquals("stable-tag", matchingRange.firstOpened.requestHeaders.get("If-Range"),
                "resume binds the request to the saved validator");
        assertFileBytes(resumed.resolve("models/verified.gguf"), APPROVED,
                "successful 206 resume installs the exact reconstructed artifact");

        Path ignored = staged("ostt-range-ignored-test", "prefix", "old-tag");
        ScriptedConnections ignoredRange = new ScriptedConnections()
                .add(200, APPROVED, headers("ETag", "new-tag"));
        result = run(ignored, descriptor(APPROVED), ignoredRange, new AtomicBoolean());
        assertEquals("verified.gguf", result.complete,
                "server ignoring Range restarts from zero");
        assertFileBytes(ignored.resolve("models/verified.gguf"), APPROVED,
                "ignored Range cannot append duplicate bytes");

        Path mismatch = staged("ostt-validator-mismatch-test", "prefix", "old-tag");
        ScriptedConnections validatorMismatch = new ScriptedConnections()
                .add(206, "tail".getBytes(StandardCharsets.UTF_8), headers(
                        "Content-Range", "bytes 6-19/20", "ETag", "new-tag"))
                .add(200, APPROVED, headers("ETag", "new-tag"));
        result = run(mismatch, descriptor(APPROVED), validatorMismatch, new AtomicBoolean());
        assertEquals("verified.gguf", result.complete,
                "validator mismatch retries without Range");
        assertEquals(2, validatorMismatch.openCount,
                "validator mismatch performs one clean restart");
        assertFileBytes(mismatch.resolve("models/verified.gguf"), APPROVED,
                "clean restart installs only the exact artifact");
    }

    private static void interruptedResponseResumesAutomatically() throws Exception {
        int split = 9;
        byte[] prefix = java.util.Arrays.copyOf(APPROVED, split);
        byte[] tail = java.util.Arrays.copyOfRange(APPROVED, split, APPROVED.length);
        Map<String, String> range = headers("Content-Range",
                "bytes " + split + "-" + (APPROVED.length - 1) + "/" + APPROVED.length,
                "ETag", "\"stable-tag\"");
        for (boolean timeOut : new boolean[] {false, true}) {
            Path files = Files.createTempDirectory("ostt-automatic-resume-test");
            ScriptedConnections connections = new ScriptedConnections()
                    .add(200, prefix, headers("ETag", "\"stable-tag\""), null, timeOut)
                    .add(206, tail, range);
            Result result = run(files, descriptor(APPROVED), connections, new AtomicBoolean());
            assertEquals("verified.gguf", result.complete,
                    "an interrupted response is resumed without another tap");
            assertEquals(null, result.failure, "recovery has no terminal error");
            assertEquals(2, connections.openCount, "body recovery requires one new request");
            assertEquals("bytes=" + split + "-", connections.lastOpened.requestHeaders.get("Range"),
                    "automatic retry requests only the missing suffix");
            assertEquals("\"stable-tag\"", connections.lastOpened.requestHeaders.get("If-Range"),
                    "automatic retry is bound to the initial response validator");
            assertFileBytes(files.resolve("models/verified.gguf"), APPROVED,
                    "automatic recovery installs the exact approved bytes");
            assertTrue(connections.firstOpened.disconnected && connections.lastOpened.disconnected,
                    "both connections are closed before completion");
        }
    }

    private static void interruptedResponseWithoutValidatorRestartsInOneRequest() throws Exception {
        Path files = Files.createTempDirectory("ostt-retry-no-validator-test");
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, java.util.Arrays.copyOf(APPROVED, 9), headers())
                .add(200, APPROVED, headers());
        Result result = run(files, descriptor(APPROVED), connections, new AtomicBoolean());
        assertEquals("verified.gguf", result.complete, "a response without a validator can restart");
        assertEquals(2, connections.openCount, "a restart skips the unusable Range request");
        assertEquals(null, connections.lastOpened.requestHeaders.get("Range"),
                "the retry requests a full response when the prefix lacks a validator");
        assertFileBytes(files.resolve("models/verified.gguf"), APPROVED,
                "the retry replaces the unvalidated prefix with the verified complete body");
    }

    private static void interruptedRestartPreservesPreviousBytes(boolean duringBodyOpen) throws Exception {
        Path files = Files.createTempDirectory("ostt-retry-interrupted-test");
        ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        byte[] prefix = java.util.Arrays.copyOf(APPROVED, 9);
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, prefix, headers("ETag", "\"stable-tag\""), null, true)
                .add(200, APPROVED, headers("ETag", "\"new-tag\""),
                        duringBodyOpen ? null : handle::interrupt);
        if (duringBodyOpen) connections.connections.getLast().onBodyOpen = handle::interrupt;
        Result result = new Result();
        ModelDownloadTask.runForTest(files.toFile(), descriptor(APPROVED), result, handle, connections);
        assertEquals("Download interrupted. Tap Download to resume.", result.failure,
                "an OS stop during automatic restart reports interruption");
        assertEquals(2, connections.openCount, "an OS stop ends automatic recovery");
        assertFileBytes(files.resolve("models/.downloads/test-model.part"), prefix,
                duringBodyOpen ? "a stop opening the body preserves the staged bytes"
                        : "a stop during the first replacement read preserves the staged bytes");
        assertEquals("\"stable-tag\"", Files.readString(
                        files.resolve("models/.downloads/test-model.validator")),
                "the preserved bytes still have their original validator");
    }

    private static void emptyRestartPreservesPreviousBytes() throws Exception {
        byte[] prefix = java.util.Arrays.copyOf(APPROVED, 9);
        for (boolean timeOut : new boolean[] {false, true}) {
            Path files = Files.createTempDirectory("ostt-retry-empty-test");
            ScriptedConnections connections = new ScriptedConnections()
                    .add(200, prefix, headers("ETag", "\"stable-tag\""), null, true)
                    .add(200, new byte[0], headers("ETag", "\"new-tag\""), null, timeOut);
            Result result = run(files, descriptor(APPROVED), connections, new AtomicBoolean());
            assertTrue(result.failure != null && result.complete == null,
                    "an empty replacement does not activate the model");
            assertEquals(2, connections.openCount, "an empty replacement exhausts automatic recovery");
            assertFileBytes(files.resolve("models/.downloads/test-model.part"), prefix,
                    "an empty replacement preserves the previous transfer's staged bytes");
            assertEquals("\"stable-tag\"", Files.readString(
                            files.resolve("models/.downloads/test-model.validator")),
                    "an empty replacement preserves the previous validator");
        }
    }

    private static void interruptedReplacementHandlesLongerPrefix(boolean differentBody, boolean cancel)
            throws Exception {
        Path files = Files.createTempDirectory("ostt-retry-longer-prefix-test");
        ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        int block = 1024 * 1024;
        byte[] approved = differentBody ? APPROVED : new byte[2 * block];
        byte[] prefix = java.util.Arrays.copyOf(approved, differentBody ? 9 : block + block / 2);
        if (differentBody) prefix[0] = 0;
        String oldTag = "\"stable-tag\"";
        String retryTag = differentBody ? "\"new-tag\"" : oldTag;
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, prefix, headers("ETag", oldTag), null, true)
                .add(200, approved, headers("ETag", retryTag));
        FakeConnection retry = connections.connections.getLast();
        retry.readLimit = differentBody ? 3 : block;
        retry.stopAfterBytes = differentBody ? 3 : block;
        retry.onBodyReadStop = cancel ? handle::cancel : handle::interrupt;
        Result result = new Result();
        ModelDownloadTask.runForTest(files.toFile(), descriptor(approved), result, handle, connections);
        assertEquals(2, connections.openCount, "a stopped replacement does not retry again");
        Path stage = files.resolve("models/.downloads");
        if (cancel) {
            assertEquals("Download cancelled.", result.failure, "explicit cancel wins during replacement");
            assertFalse(Files.exists(stage.resolve("test-model.part")), "cancel discards the original stage");
            assertFalse(Files.exists(stage.resolve("test-model.validator")), "cancel discards the original validator");
        } else {
            assertEquals("Download interrupted. Tap Download to resume.", result.failure,
                    "the replacement stops after it has consumed fewer bytes than the saved prefix");
            assertFileBytes(stage.resolve("test-model.part"), prefix,
                    "a stopped replacement cannot discard the longer prefix");
            assertEquals(oldTag, Files.readString(stage.resolve("test-model.validator")),
                    "the longer staged prefix retains its validator");
        }
        assertFalse(Files.exists(stage.resolve("test-model.part.replacement.part")),
                "the stopped replacement does not leave duplicate staged data");
    }

    private static void replacementCanResumeAfterCatchingUp() throws Exception {
        Path files = Files.createTempDirectory("ostt-retry-catchup-test");
        ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        byte[] prefix = java.util.Arrays.copyOf(APPROVED, 9);
        byte[] initial = prefix.clone();
        initial[0] = 0;
        String newTag = "\"new-tag\"";
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, initial, headers("ETag", "\"old-tag\""), null, true)
                .add(200, APPROVED, headers("ETag", newTag));
        FakeConnection retry = connections.connections.getLast();
        retry.readLimit = 3;
        retry.stopAfterBytes = prefix.length;
        retry.onBodyReadStop = handle::interrupt;
        Result interrupted = new Result();
        ModelDownloadTask.runForTest(files.toFile(), descriptor(APPROVED), interrupted, handle, connections);
        assertEquals("Download interrupted. Tap Download to resume.", interrupted.failure,
                "the replacement stops after it has caught up");
        Path stage = files.resolve("models/.downloads");
        assertFileBytes(stage.resolve("test-model.part"), prefix,
                "the caught-up replacement survives an interruption");
        assertEquals(newTag, Files.readString(stage.resolve("test-model.validator")),
                "the replacement bytes are bound to their own validator");
        assertFalse(Files.exists(stage.resolve("test-model.part.replacement.part")),
                "publishing the caught-up prefix removes the alternate stage");
        byte[] suffix = java.util.Arrays.copyOfRange(APPROVED, prefix.length, APPROVED.length);
        ScriptedConnections resumed = new ScriptedConnections().add(206, suffix, headers(
                "Content-Range", "bytes " + prefix.length + "-" + (APPROVED.length - 1) + "/" + APPROVED.length,
                "ETag", newTag));
        Result completed = run(files, descriptor(APPROVED), resumed, new AtomicBoolean());
        assertEquals("verified.gguf", completed.complete, "the replacement resumes with its new validator");
        assertEquals(newTag, resumed.firstOpened.requestHeaders.get("If-Range"),
                "the resumed request binds to the published replacement");
        assertFileBytes(files.resolve("models/verified.gguf"), APPROVED,
                "the resumed replacement still passes the pinned digest");
    }

    private static void retryServerErrorKeepsStaging() throws Exception {
        Path files = Files.createTempDirectory("ostt-retry-server-error-test");
        byte[] prefix = "approved ".getBytes(StandardCharsets.UTF_8);
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, prefix, headers("ETag", "\"stable-tag\""), null, true)
                .add(503, new byte[0], headers());
        Result result = run(files, descriptor(APPROVED), connections, new AtomicBoolean());
        assertEquals("Download server returned 503.", result.failure,
                "the server error ends automatic recovery");
        assertEquals(2, connections.openCount, "a server error does not send a third request");
        assertFileBytes(files.resolve("models/.downloads/test-model.part"), prefix,
                "a server error preserves the bytes from the interrupted response");
        assertTrue(connections.lastOpened.disconnected, "the error response is closed");
    }

    private static void truncatedAndOversizedBodiesNeverActivate() throws Exception {
        Path truncated = Files.createTempDirectory("ostt-truncated-test");
        byte[] prefix = "approved ".getBytes(StandardCharsets.UTF_8);
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, prefix, headers("ETag", "\"v1\""))
                .add(206, new byte[0], headers("Content-Range", "bytes " + prefix.length + "-"
                        + (APPROVED.length - 1) + "/" + APPROVED.length, "ETag", "\"v1\""));
        Result result = run(truncated, descriptor(APPROVED), connections, new AtomicBoolean());
        assertTrue(result.failure != null && result.complete == null,
                "a second short response reports a terminal error");
        assertEquals(2, connections.openCount, "automatic recovery never loops");
        assertFalse(Files.exists(truncated.resolve("models/verified.gguf")),
                "truncated artifact never activates");
        assertFileBytes(truncated.resolve("models/.downloads/test-model.part"), prefix,
                "exhausted automatic recovery preserves the available bytes for a manual retry");

        Path incorrect = Files.createTempDirectory("ostt-incorrect-retry-test");
        connections = new ScriptedConnections()
                .add(200, prefix, headers("ETag", "\"v1\""))
                .add(206, new byte[APPROVED.length - prefix.length], headers("Content-Range",
                        "bytes " + prefix.length + "-" + (APPROVED.length - 1) + "/"
                                + APPROVED.length, "ETag", "\"v1\""));
        result = run(incorrect, descriptor(APPROVED), connections, new AtomicBoolean());
        assertEquals("Downloaded file failed integrity verification.", result.failure,
                "a complete retry still requires the pinned digest");
        assertEquals(2, connections.openCount, "a digest failure does not retry");
        assertFalse(Files.exists(incorrect.resolve("models/.downloads/test-model.part")),
                "integrity failure discards staged bytes");
        assertFalse(Files.exists(incorrect.resolve("active_model")),
                "integrity failure cannot activate the artifact");

        byte[] oversized = new byte[APPROVED.length + 1];
        System.arraycopy(APPROVED, 0, oversized, 0, APPROVED.length);
        Path tooLarge = Files.createTempDirectory("ostt-oversized-test");
        result = run(tooLarge, descriptor(APPROVED), new ScriptedConnections()
                .add(200, oversized, headers("ETag", "v1")), new AtomicBoolean());
        assertEquals("Downloaded file failed integrity verification.", result.failure,
                "oversized response fails with a stable integrity error");
        assertFalse(Files.exists(tooLarge.resolve("models/.downloads/test-model.part")),
                "oversized staged bytes are discarded");
    }

    private static void midStreamCancellationDiscardsStaging() throws Exception {
        Path files = Files.createTempDirectory("ostt-midstream-cancel-test");
        AtomicBoolean cancelled = new AtomicBoolean();
        ScriptedConnections connections = new ScriptedConnections()
                .add(200, APPROVED, headers("ETag", "v1"), () -> cancelled.set(true));
        Result result = run(files, descriptor(APPROVED), connections, cancelled);
        assertEquals("Download cancelled.", result.failure,
                "mid-stream cancellation reaches a bounded terminal result");
        assertEquals(1, connections.openCount, "explicit cancellation never retries");
        assertFalse(Files.exists(files.resolve("models/.downloads/test-model.part")),
                "mid-stream cancellation discards staged bytes");
        assertFalse(Files.exists(files.resolve("models/.downloads/test-model.validator")),
                "mid-stream cancellation discards validator state");
    }

    private static void interruptionPreservesValidatedStagingForExplicitResume() throws Exception {
        String prefix = new String(APPROVED, StandardCharsets.UTF_8).substring(0, 9);
        byte[] tail = java.util.Arrays.copyOfRange(APPROVED, prefix.length(), APPROVED.length);
        Path files = staged("ostt-background-interrupt-test", prefix, "stable-tag");
        Map<String, String> range = headers("Content-Range", "bytes " + prefix.length() + "-"
                + (APPROVED.length - 1) + "/" + APPROVED.length, "ETag", "stable-tag");
        ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        Result interrupted = new Result();
        ModelDownloadTask.runForTest(files.toFile(), descriptor(APPROVED), interrupted, handle,
                new ScriptedConnections().add(206, tail, range, handle::interrupt));
        assertEquals("Download interrupted. Tap Download to resume.", interrupted.failure,
                "OS interruption gives a retryable terminal state without treating it as user cancellation");
        assertFileBytes(files.resolve("models/.downloads/test-model.part"),
                prefix.getBytes(StandardCharsets.UTF_8), "interruption retains resumable prefix");
        assertEquals("stable-tag", Files.readString(files.resolve("models/.downloads/test-model.validator")),
                "interruption retains resume validator");
        Result resumed = run(files, descriptor(APPROVED), new ScriptedConnections().add(206, tail, range),
                new AtomicBoolean());
        assertEquals("verified.gguf", resumed.complete, "explicit retry resumes and installs");
        assertFileBytes(files.resolve("models/verified.gguf"), APPROVED,
                "resumed installation still verifies the complete pinned artifact");
    }

    private static void concurrentOwnershipFailsWithoutTouchingStaging() throws Exception {
        Path files = staged("ostt-concurrent-owner-test", "resume", "etag");
        Path lockPath = files.resolve("models/.downloads/download.lock");
        try (RandomAccessFile access = new RandomAccessFile(lockPath.toFile(), "rw");
             FileChannel channel = access.getChannel();
             FileLock ignored = channel.lock()) {
            AtomicBoolean cancelled = new AtomicBoolean(true);
            Result result = run(files, descriptor(APPROVED), new ScriptedConnections(), cancelled);
            assertEquals("Download cancelled.", result.failure,
                    "a cancelled lock loser reports cancellation without taking ownership");
            assertEquals("resume", Files.readString(
                            files.resolve("models/.downloads/test-model.part")),
                    "cancelled lock loser does not delete the winning owner's staged bytes");
            assertEquals("etag", Files.readString(
                            files.resolve("models/.downloads/test-model.validator")),
                    "cancelled lock loser does not delete the winning owner's validator");
        }
    }

    private static void conflictingDestinationIsRecoverableAndAtomicActivationSucceeds()
            throws Exception {
        Path conflict = Files.createTempDirectory("ostt-destination-conflict-test");
        Files.createDirectories(conflict.resolve("models"));
        Files.writeString(conflict.resolve("models/verified.gguf"), "different");
        Result result = run(conflict, descriptor(APPROVED), new ScriptedConnections()
                .add(200, APPROVED, headers("ETag", "v1")), new AtomicBoolean());
        assertEquals("A different model already uses this filename. Remove it and retry.",
                result.failure, "destination conflict gives a recoverable instruction");
        assertFalse(Files.exists(conflict.resolve("active_model")),
                "conflicting destination is never activated");

        Path valid = Files.createTempDirectory("ostt-atomic-activation-test");
        result = run(valid, descriptor(APPROVED), new ScriptedConnections()
                .add(200, APPROVED, headers("ETag", "v1")), new AtomicBoolean());
        assertEquals("verified.gguf", result.complete, "exact artifact installs");
        assertEquals("verified.gguf", Files.readString(valid.resolve("active_model")),
                "activation pointer names the exact installed artifact");
        assertFileBytes(valid.resolve("models/verified.gguf"), APPROVED,
                "atomic activation preserves exact bytes");
    }

    private static void existingDestinationIsVerifiedEvenWithAReceipt() throws Exception {
        ModelDescriptor model = descriptor(APPROVED);
        Path files = staged("ostt-destination-digest-test", new String(APPROVED, StandardCharsets.UTF_8), "v1");
        Path destination = files.resolve("models").resolve(model.fileName);
        Path part = files.resolve("models/.downloads/test-model.part");
        ScriptedConnections offline = new ScriptedConnections();
        assertEquals(model.fileName, run(files, model, offline, new AtomicBoolean()).complete,
                "initial install leaves a verified destination and receipt");
        ImportedModelSelection.activate(files.toFile(), "original.gguf");
        byte[] wrong = new byte[APPROVED.length];
        Files.write(destination, wrong);
        Files.write(part, APPROVED);
        assertTrue(VerifiedModelProvenance.isVerified(files.toFile(), destination.toFile(), model),
                "the receipt alone still describes the expected size and catalog entry");

        Result conflict = run(files, model, offline, new AtomicBoolean());
        assertEquals("A different model already uses this filename. Remove it and retry.", conflict.failure,
                "the separate destination digest rejects a same-size conflict despite the receipt");
        assertFileBytes(destination, wrong, "a conflicting speech model stays in place");
        assertFileBytes(part, APPROVED, "the valid staged replacement is kept for retry");
        assertEquals("original.gguf", Files.readString(files.resolve("active_model")), "the old model stays active");

        Files.write(destination, APPROVED);
        Path originalFile = Files.createLink(files.resolve("original-destination"), destination);
        assertEquals(model.fileName, run(files, model, offline, new AtomicBoolean()).complete,
                "an exact destination can be reused");
        assertTrue(Files.isSameFile(originalFile, destination), "reuse preserves the installed file");
        assertFalse(Files.exists(part), "reuse clears staging");
        assertEquals(0, offline.openCount, "the complete staged part never needs a connection");
    }

    private static void staleStagingIsSweptButFreshResumeStateSurvives() throws Exception {
        Path files = staged("ostt-stale-sweep-test", "stale", "stale-tag");
        Path part = files.resolve("models/.downloads/test-model.part");
        Path validator = files.resolve("models/.downloads/test-model.validator");
        long now = 10L * 24 * 60 * 60 * 1000;
        part.toFile().setLastModified(1);
        validator.toFile().setLastModified(1);
        ModelDownloadTask.sweepStaleDownloads(files.toFile(), now);
        assertFalse(Files.exists(part), "expired staged bytes are swept");
        assertFalse(Files.exists(validator), "expired validator is swept");

        Files.writeString(part, "fresh");
        Files.writeString(validator, "fresh-tag");
        part.toFile().setLastModified(now);
        validator.toFile().setLastModified(now);
        ModelDownloadTask.sweepStaleDownloads(files.toFile(), now);
        assertTrue(Files.exists(part), "fresh resumable bytes survive the sweep");
        assertTrue(Files.exists(validator), "fresh resume validator survives the sweep");
    }

    private static Result run(Path files, ModelDescriptor descriptor,
                              ModelDownloadTask.ConnectionFactory connections, AtomicBoolean cancelled) {
        Result result = new Result();
        ModelDownloadTask.runForTest(files.toFile(), descriptor, result, cancelled, connections);
        return result;
    }

    private static Path staged(String prefix, String bytes, String validator) throws Exception {
        Path files = Files.createTempDirectory(prefix);
        Path downloads = files.resolve("models/.downloads");
        Files.createDirectories(downloads);
        Files.writeString(downloads.resolve("test-model.part"), bytes);
        Files.writeString(downloads.resolve("test-model.validator"), validator);
        return files;
    }

    private static ModelDescriptor descriptor(byte[] bytes) throws Exception {
        return new ModelDescriptor("test-model", "Test model", "test", "test",
                "verified.gguf", bytes.length, sha256(bytes),
                "https://huggingface.co/example/model.gguf",
                "https://huggingface.co/example", "test-license",
                "https://example.invalid/license", Collections.singleton("arm64-v8a"),
                false, false, Collections.singleton("en"),
                ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
                ModelDescriptor.Capability.UNKNOWN, ModelDescriptor.Capability.UNKNOWN,
                1, 1, ModelDescriptor.Provenance.EXACT_PINNED);
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder value = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            value.append(String.format("%02x", b & 0xff));
        }
        return value.toString();
    }

    private static Map<String, String> headers(String... values) {
        Map<String, String> headers = new HashMap<>();
        for (int i = 0; i < values.length; i += 2) headers.put(values[i], values[i + 1]);
        return headers;
    }

    private static final class Result implements ModelDownloadTask.Listener {
        String complete;
        String failure;
        @Override public void onStarted(ModelDownloadTask.Handle handle) {}
        @Override public void onProgress(long downloaded, long total) {}
        @Override public void onComplete(String installedName) { complete = installedName; }
        @Override public void onFailure(String reason) { failure = reason; }
    }

    private static final class StageResult implements ModelDownloadTask.StageListener {
        File part;
        String failure;
        @Override public void onProgress(long downloaded, long total) {}
        @Override public void onStaged(File verifiedPart) { part = verifiedPart; }
        @Override public void onFailure(String reason) { failure = reason; }
    }

    private static final class ScriptedConnections implements ModelDownloadTask.ConnectionFactory {
        private final ArrayDeque<FakeConnection> connections = new ArrayDeque<>();
        int openCount;
        URL firstRequested;
        FakeConnection firstOpened;
        FakeConnection lastOpened;
        ScriptedConnections add(int code, byte[] body, Map<String, String> headers) throws Exception {
            return add(code, body, headers, null);
        }
        ScriptedConnections add(int code, byte[] body, Map<String, String> headers,
                                Runnable onFirstRead) throws Exception {
            return add(code, body, headers, onFirstRead, false);
        }
        ScriptedConnections add(int code, byte[] body, Map<String, String> headers,
                                Runnable onFirstRead, boolean timeOut) throws Exception {
            connections.add(new FakeConnection(new URL("https://huggingface.co/fake"),
                    code, body, headers, onFirstRead, timeOut));
            return this;
        }
        @Override public HttpURLConnection open(URL url) throws IOException {
            if (firstRequested == null) firstRequested = url;
            openCount++;
            FakeConnection connection = connections.poll();
            if (connection == null) throw new IOException("unexpected connection");
            if (firstOpened == null) firstOpened = connection;
            lastOpened = connection;
            return connection;
        }
    }

    private static final class FakeConnection extends HttpURLConnection {
        private final int code;
        private final byte[] body;
        private final Map<String, String> headers;
        private final Map<String, String> requestHeaders = new HashMap<>();
        private final Runnable onFirstRead;
        private final boolean timeOut;
        private int readLimit = Integer.MAX_VALUE;
        private long stopAfterBytes = Long.MAX_VALUE;
        private Runnable onBodyReadStop;
        private Runnable onBodyOpen;
        private boolean disconnected;
        FakeConnection(URL url, int code, byte[] body, Map<String, String> headers,
                       Runnable onFirstRead, boolean timeOut) {
            super(url);
            this.code = code;
            this.body = body;
            this.headers = headers;
            this.onFirstRead = onFirstRead;
            this.timeOut = timeOut;
        }
        @Override public int getResponseCode() { return code; }
        @Override public String getHeaderField(String name) { return headers.get(name); }
        @Override public void setRequestProperty(String name, String value) {
            requestHeaders.put(name, value);
        }
        @Override public InputStream getInputStream() {
            if (onBodyOpen != null) onBodyOpen.run();
            return new InputStream() {
                private final ByteArrayInputStream stream = new ByteArrayInputStream(body);
                private boolean first = true;
                private long received;
                @Override public int read() throws IOException {
                    int value = stream.read();
                    if (value == -1 && timeOut) throw new SocketTimeoutException();
                    return value;
                }
                @Override public int read(byte[] target, int offset, int length) throws IOException {
                    int read = stream.read(target, offset, Math.min(length, readLimit));
                    if (read == -1 && timeOut) throw new SocketTimeoutException();
                    if (read > 0 && first) {
                        first = false;
                        if (onFirstRead != null) onFirstRead.run();
                    }
                    if (read > 0) {
                        if (received <= stopAfterBytes && received + read > stopAfterBytes) onBodyReadStop.run();
                        received += read;
                    }
                    return read;
                }
            };
        }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
    }

    private static void assertFileBytes(Path path, byte[] expected, String message) throws Exception {
        byte[] actual = Files.readAllBytes(path);
        if (!java.util.Arrays.equals(expected, actual)) throw new AssertionError(message);
    }
    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
    private static void assertTrue(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void assertFalse(boolean value, String message) {
        if (value) throw new AssertionError(message);
    }
}
