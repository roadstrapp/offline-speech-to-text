package dev.notune.transcribe;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static dev.notune.transcribe.PackSetup.Step.*;

public final class PackSetupTest {
    private static final ModelDescriptor PERSIAN = pack("fa.tzf.gz");
    private static final ModelDescriptor HINDI = pack("hi-mr-ur.tzf.gz");
    private static final ModelDescriptor SLOVAK = pack("pl-cs-sk.tzf.gz");
    private static final ModelDescriptor NORDIC = pack("nl-sv-no-da-is-af.tzf.gz");
    private static final ModelDescriptor WESTERN = pack("en-es-it-pt.tzf.gz");
    private static final ModelDescriptor EASTERN = pack("en-ru-uk.tzf.gz");
    private static final ModelDescriptor PARAKEET = ModelCatalog.verifiedDefault();
    private static final ModelDescriptor GRANITE = ModelCatalog.findByFileName(ModelCatalog.GRANITE_5_FILE);
    private static final ModelDescriptor WHISPER = ModelCatalog.findByFileName("whisper-small-Q4_K_M.gguf");

    public static void main(String[] args) throws Exception {
        freshInstall();
        savedNorwegianVarietiesRequireAChoice();
        besideAnotherModel();
        besideAnotherPack();
        fifthPack();
        installedPack();
        unfinishedDownload();
        changesDuringAReadyDownloadAreRechecked();
        installedDownloadKeepsTheExplicitLanguage();
        retryKeepsLanguagesWhenThePendingPackBecomesACompanion();
        pageOrder();
        missingLanguages();
        afterDeletion();
        System.out.println("Language pack setup passed");
    }

    private static void freshInstall() throws Exception {
        File root = root();
        check(plan(root, PERSIAN, null, "de", null), READY, "fa");
        check(plan(root, SLOVAK, null, "sk", null), SAVE, "sk");
        check(plan(root, NORDIC, null, "nb", null), SAVE, "no");
        check(plan(root, NORDIC, null, "nn", null), SAVE, "no");
        check(plan(root, pack("he.tzf.gz"), null, "iw", null), READY, "he");
        PackSetup ask = plan(root, SLOVAK, null, "de", null);
        check(ask, ASK, "pl");
        assert ask.choices.equals(Arrays.asList("pl", "cs", "sk")) : ask.choices;
        PackSetup answered = plan(root, SLOVAK, null, "de", "cs");
        check(answered, SAVE, "cs");
        assert answered.missingDetector(root, SLOVAK) == null;
        answered.save(root);
        assert SpokenLanguages.fixedHint(root).equals("cs");
        // The same answer again, for example after a failed download.
        check(plan(root, SLOVAK, null, "de", null), READY, "cs");
    }

    private static void savedNorwegianVarietiesRequireAChoice() throws Exception {
        for (String saved : Arrays.asList("nb", "nn")) {
            File root = root();
            install(root, NORDIC);
            ImportedModelSelection.activate(root, WHISPER.fileName);
            SpokenLanguages.write(root, Arrays.asList(saved));

            PackSetup prompt = plan(root, NORDIC, WHISPER, saved, null);
            assert prompt.step == ASK && prompt.choices.contains("no") : prompt.step;
            assert PackSetup.forDownload(root, NORDIC, WHISPER, saved, null).step == ASK;
            assert SpokenLanguages.fixedHint(root).equals(saved);
            assert ModelGuidance.needsLanguageChoice(root, NORDIC, SpokenLanguages.read(root), saved);

            PackSetup accepted = plan(root, NORDIC, WHISPER, saved, "no");
            check(accepted, SAVE, "no");
            ImportedModelSelection.activate(root, NORDIC.fileName, accepted);
            assert SpokenLanguages.fixedHint(root).equals("no");
            assert ModelGuidance.packLanguages(NORDIC, SpokenLanguages.read(root),
                    SpokenLanguages.fixedHint(root)).equals(Arrays.asList("no"));
        }
        File root = root();
        SpokenLanguages.write(root, Arrays.asList("en", "nn"));
        PackSetup accepted = plan(root, NORDIC, WHISPER, "nn", "no");
        check(accepted, SAVE, "en", "nn", "no");
    }

    private static void besideAnotherModel() throws Exception {
        File root = root();
        check(plan(root, HINDI, PARAKEET, "hi", null), SAVE, "hi");
        check(plan(root, HINDI, WHISPER, "hi", null), SAVE, "hi");
        SpokenLanguages.write(root, Arrays.asList("en"));
        check(plan(root, HINDI, PARAKEET, "en", "ur"), SAVE, "ur");
        SpokenLanguages.write(root, Arrays.asList("en", "fr"));
        check(plan(root, HINDI, PARAKEET, "en", "ur"), SAVE, "en", "fr", "ur");
        // Granite refuses Urdu, but it is no longer in use when the languages are saved.
        check(plan(root, HINDI, GRANITE, "en", "ur"), SAVE, "en", "fr", "ur");
        check(plan(root, HINDI, WHISPER, "en", "ur"), SAVE, "en", "fr", "ur");
    }

    private static void besideAnotherPack() throws Exception {
        File root = root();
        install(root, PERSIAN);
        PackSetup added = plan(root, HINDI, PERSIAN, "fa", "hi");
        check(added, SAVE, "fa", "hi");
        assert added.missingDetector(root, HINDI) == ModelCatalog.tinyLanguageId();
        added.save(root);
        assert SpokenLanguages.read(root).equals(Arrays.asList("fa", "hi"));
        install(root, HINDI);
        assert ModelGuidance.packsInUse(root, HINDI).equals(Arrays.asList(HINDI, PERSIAN));
        check(plan(root, SLOVAK, HINDI, "sk", null), SAVE, "fa", "hi", "sk");

        root = root();
        install(root, WESTERN);
        SpokenLanguages.write(root, Arrays.asList("en"));
        // English already works, so the second pack is for one of its other languages.
        PackSetup ask = plan(root, EASTERN, WESTERN, "en", null);
        check(ask, ASK, "en", "ru");
        assert ask.choices.equals(Arrays.asList("ru", "uk")) : ask.choices;
        PackSetup odia = plan(root, pack("gu-bn-pa-si-or-as.tzf.gz"), WESTERN, "en", null);
        assert !odia.choices.contains("or") : "the detector cannot tell Odia apart";
        SpokenLanguages.write(root, Arrays.asList("en", "de", "fr", "es", "it", "pt", "nl", "sv"));
        check(plan(root, SLOVAK, WESTERN, "sk", null), CHANGE_LIST,
                "en", "de", "fr", "es", "it", "pt", "nl", "sv");
    }

    private static void fifthPack() throws Exception {
        File root = root();
        install(root, WESTERN);
        install(root, SLOVAK);
        install(root, HINDI);
        SpokenLanguages.write(root, Arrays.asList("es", "sk", "hi"));
        check(plan(root, PERSIAN, HINDI, "fa", null), SAVE, "es", "sk", "hi", "fa");
        install(root, NORDIC);
        SpokenLanguages.write(root, Arrays.asList("es", "sk", "hi", "sv"));
        check(plan(root, PERSIAN, HINDI, "fa", null), CHANGE_LIST, "es", "sk", "hi", "sv");
    }

    private static void installedPack() throws Exception {
        File root = root();
        install(root, WESTERN);
        install(root, EASTERN);
        SpokenLanguages.write(root, Arrays.asList("en"));
        // Switching to an installed pack that has the saved language asks nothing.
        check(plan(root, EASTERN, WESTERN, "en", null), READY, "en");
        assert ModelGuidance.packsInUse(root, WESTERN).equals(Arrays.asList(WESTERN));
        assert ModelGuidance.packsInUse(root, GRANITE).isEmpty();
        assert ModelGuidance.packsInUse(root, null).isEmpty();
    }

    private static void unfinishedDownload() throws Exception {
        File root = root();
        SpokenLanguages.write(root, Arrays.asList("en"));
        plan(root, SLOVAK, PARAKEET, "en", "cs").remember(root, SLOVAK);
        plan(root, HINDI, PARAKEET, "en", "ur").remember(root, HINDI);
        assert SpokenLanguages.fixedHint(root).equals("en") : "only an installed pack changes the languages";
        // Each pack keeps its own answer, so a restarted app does not ask again.
        assert PackSetup.remembered(root, SLOVAK).equals("cs");
        assert PackSetup.remembered(root, HINDI).equals("ur");
        assert PackSetup.atInstall(root, HINDI).languages.equals(Arrays.asList("ur"));
        ModelDownloadTask.discardStagedDownload(root, SLOVAK);
        assert PackSetup.remembered(root, SLOVAK) == null : "a cancelled download forgets its answer";
        assert PackSetup.atInstall(root, SLOVAK) == null;
        // A list saved during the download is kept.
        SpokenLanguages.write(root, Arrays.asList("en", "fr"));
        assert PackSetup.atInstall(root, HINDI).languages.equals(Arrays.asList("en", "fr", "ur"));
        File fresh = root();
        plan(fresh, PERSIAN, null, "fa", null).remember(fresh, PERSIAN);
        assert PackSetup.remembered(fresh, PERSIAN) == null : "a pack with one language needs no choice";
    }

    private static void pageOrder() throws Exception {
        List<ModelDescriptor> packs = new ArrayList<>(ModelCatalog.curatedDownloads());
        packs.removeIf(model -> !ModelGuidance.isLanguagePack(model));
        List<ModelDescriptor> sorted = PackSetup.sorted(packs, HINDI::equals, Arrays.asList("sk"));
        assert sorted.size() == packs.size();
        assert sorted.get(0) == HINDI && sorted.get(1) == SLOVAK : sorted.get(1).fileName;
        assert PackSetup.sorted(packs, model -> false, PackSetup.wanted(root(), "nb")).get(0) == NORDIC;
    }

    private static void changesDuringAReadyDownloadAreRechecked() throws Exception {
        File root = root();
        SpokenLanguages.write(root, Arrays.asList("sk"));
        PackSetup setup = plan(root, SLOVAK, null, "en", null);
        check(setup, READY, "sk");
        setup.remember(root, SLOVAK);
        assert PackSetup.remembered(root, SLOVAK) == null;
        check(PackSetup.atInstall(root, SLOVAK), READY, "sk");
        SpokenLanguages.write(root, Arrays.asList("en"));
        try {
            PackSetup.atInstall(root, SLOVAK);
            throw new AssertionError("A pack must not activate after its ready plan becomes invalid");
        } catch (java.io.IOException expected) {
            assert PackSetup.LANGUAGES_CHANGED.equals(expected.getMessage());
        }
        assert SpokenLanguages.fixedHint(root).equals("en");
    }

    private static void installedDownloadKeepsTheExplicitLanguage() throws Exception {
        File root = root();
        install(root, WESTERN);
        SpokenLanguages.write(root, Arrays.asList("en"));
        PackSetup setup = PackSetup.forDownload(root, EASTERN, WESTERN, "en", "ru");
        check(setup, SAVE, "en", "ru");
        setup.remember(root, EASTERN);

        install(root, EASTERN);
        ImportedModelSelection.activate(root, WESTERN.fileName);
        String remembered = PackSetup.remembered(root, EASTERN);
        check(PackSetup.forDownload(root, EASTERN, WESTERN, "en", remembered), SAVE, "en", "ru");
    }

    private static void retryKeepsLanguagesWhenThePendingPackBecomesACompanion() throws Exception {
        File root = root();
        install(root, HINDI);
        install(root, ModelCatalog.tinyLanguageId());
        SpokenLanguages.write(root, Arrays.asList("hi", "sk"));
        PackSetup setup = PackSetup.forDownload(root, SLOVAK, HINDI, "cs", null);
        check(setup, READY, "hi", "sk");
        setup.remember(root, SLOVAK);
        check(PackSetup.atInstall(root, SLOVAK), READY, "hi", "sk");

        // The app stopped after verifying the destination and before selecting the new pack.
        install(root, SLOVAK);
        ImportedModelSelection.activate(root, HINDI.fileName);
        assert ModelGuidance.packsInUse(root, HINDI).equals(Arrays.asList(HINDI, SLOVAK));
        PackSetup retry = PackSetup.forDownload(root, SLOVAK, HINDI, "cs", PackSetup.remembered(root, SLOVAK));
        check(retry, READY, "hi", "sk");
        retry.remember(root, SLOVAK);
        PackSetup atInstall = PackSetup.atInstall(root, SLOVAK);
        check(atInstall, READY, "hi", "sk");
        ImportedModelSelection.activate(root, SLOVAK.fileName, atInstall);
        assert SpokenLanguages.read(root).equals(Arrays.asList("hi", "sk"));
    }

    private static void missingLanguages() throws Exception {
        File root = root();
        assert PackSetup.forMissingLanguages(root, PARAKEET) == null;
        SpokenLanguages.write(root, Arrays.asList("fa"));
        assert PackSetup.forMissingLanguages(root, PARAKEET) == PERSIAN;
        assert PackSetup.forMissingLanguages(root, WHISPER) == null;
        SpokenLanguages.write(root, Arrays.asList("en", "sk", "cs", "fa"));
        assert PackSetup.forMissingLanguages(root, GRANITE) == SLOVAK;
        install(root, WESTERN);
        install(root, SLOVAK);
        assert PackSetup.forMissingLanguages(root, WESTERN) == PERSIAN;
        SpokenLanguages.write(root, Arrays.asList("en", "ja"));
        assert PackSetup.forMissingLanguages(root, WESTERN) == null;
    }

    private static void afterDeletion() throws Exception {
        File root = root();
        assert PackSetup.replacement(root) == null;
        install(root, HINDI);
        assert PackSetup.replacement(root) == null : "nothing says the user speaks its languages";
        SpokenLanguages.write(root, Arrays.asList("fa", "hi"));
        assert PackSetup.replacement(root) == HINDI;
        SpokenLanguages.write(root, Arrays.asList("fa", "sk"));
        assert PackSetup.replacement(root) == null;
        SpokenLanguages.write(root, Arrays.asList("hi", "ur"));
        assert PackSetup.replacement(root) == null : "it cannot run without a detector";
    }

    private static PackSetup plan(File root, ModelDescriptor pack, ModelDescriptor active,
                                  String phone, String picked) {
        return PackSetup.plan(root, pack, active, phone, picked);
    }

    private static void check(PackSetup setup, PackSetup.Step step, String... languages) {
        assert setup.step == step : "Expected " + step + ", got " + setup.step;
        assert setup.languages.equals(Arrays.asList(languages)) : setup.languages;
        assert step == ASK || setup.choices.equals(Collections.emptyList());
    }

    private static ModelDescriptor pack(String file) {
        return ModelCatalog.findByFileName(file);
    }

    private static File root() throws Exception {
        return Files.createTempDirectory("pack-setup").toFile();
    }

    static void install(File root, ModelDescriptor model) throws Exception {
        File dir = new File(root, model.auxiliary ? ModelInstaller.AUXILIARY_DIRECTORY : "models");
        Files.createDirectories(dir.toPath());
        File path = new File(dir, model.fileName);
        try (RandomAccessFile file = new RandomAccessFile(path, "rw")) {
            file.setLength(model.byteSize);
            file.write(new byte[] {0x1f, (byte) 0x8b});
        }
        VerifiedModelProvenance.markVerified(root, path, model);
        if (!model.auxiliary) ImportedModelSelection.activate(root, model.fileName);
    }
}
