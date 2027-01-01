package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static dev.notune.transcribe.RecognitionModelReadiness.State.*;

public final class RecognitionModelReadinessTest {
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("recognition-readiness").toFile();
        ModelDescriptor whisper = ModelCatalog.findByFileName("whisper-base-Q4_K_M.gguf");
        ModelDescriptor parakeet = ModelCatalog.verifiedDefault();

        check(root, null, null, SETUP_REQUIRED);
        check(root, whisper, "de-DE", PENDING);
        check(root, whisper, null, PENDING);
        check(root, parakeet, "de-DE", SETUP_REQUIRED);
        check(root, null, "qaa", UNSUPPORTED);
        check(root, null, "en--US", INVALID);
        check(root, null, "", INVALID);
        checkAdvisoryDefault(root, whisper, "qaa", PENDING);

        File active = select(root, whisper, true);
        RecognitionModelReadiness german = check(root, null, "DE_de", READY);
        assert german.languageTag.equals("de-DE");
        assert german.modelFile.equals(active);
        assert check(root, null, null, READY).languageTag == null;
        RecognitionModelReadiness defaultRequest = check(root, null, "und", READY);
        assert defaultRequest.languageTag == null && defaultRequest.modelFile == null;
        check(root, null, "qaa", UNSUPPORTED);
        SpokenLanguages.write(root, Arrays.asList("en", "de"));
        check(root, null, null, SETUP_REQUIRED);
        check(root, ModelCatalog.languageId(), "de", PENDING);
        checkAdvisoryDefault(root, ModelCatalog.languageId(), "de", PENDING);
        checkAdvisoryDefault(root, null, "en--US", SETUP_REQUIRED);
        Files.delete(new File(root, SpokenLanguages.LIST_FILE).toPath());

        try (RandomAccessFile damaged = new RandomAccessFile(active, "rw")) {
            damaged.writeInt(0);
        }
        check(root, null, "de", SETUP_REQUIRED);

        select(root, parakeet, true);
        check(root, null, null, READY);
        check(root, null, "de-DE", UNSUPPORTED);
        check(root, whisper, "de-DE", PENDING);
        RecognitionModelReadiness advisory = evaluateLegacy(
                root, false, whisper, "de-DE", false);
        assert advisory.state == READY && advisory.languageTag == null;
        assert advisory.modelFile == null;
        assert evaluateLegacy(
                root, false, whisper, "de-DE", true).state == PENDING;

        select(root, whisper, false);
        check(root, null, null, UNKNOWN);
        check(root, null, "de-DE", UNKNOWN);
        advisory = evaluateLegacy(root, false, null, "de", false);
        assert advisory.state == UNKNOWN && advisory.languageTag == null;
        RecognitionModelReadiness required = evaluateLegacy(
                root, false, null, "de", true);
        assert required.state == UNKNOWN && required.languageTag.equals("de");
        checkLanguagePacks();
        checkCommittedRoutes();
        System.out.println("Recognition model readiness passed");
    }

    /** Same cases as language_selection::a_pack_uses_only_languages_it_has. */
    private static void checkLanguagePacks() throws Exception {
        File root = Files.createTempDirectory("pack-readiness").toFile();
        File active = select(root, ModelCatalog.findByFileName("fa.tzf.gz"), true);
        check(root, null, null, READY);
        assert active.equals(check(root, null, "fa-IR", READY).modelFile);
        check(root, null, "en", UNSUPPORTED);
        SpokenLanguages.write(root, Arrays.asList("en", "fa"));
        check(root, null, null, READY);
        SpokenLanguages.write(root, Arrays.asList("en", "de"));
        check(root, null, null, SETUP_REQUIRED);
        Files.delete(new File(root, SpokenLanguages.LIST_FILE).toPath());
        try (RandomAccessFile damaged = new RandomAccessFile(active, "rw")) {
            damaged.writeBytes("GGUF");
        }
        check(root, null, null, SETUP_REQUIRED);

        select(root, ModelCatalog.findByFileName("tr-az.tzf.gz"), true);
        check(root, null, null, SETUP_REQUIRED);
        SpokenLanguages.write(root, Arrays.asList("en"));
        check(root, null, null, SETUP_REQUIRED);
        SpokenLanguages.write(root, Arrays.asList("tr"));
        check(root, null, null, READY);
        SpokenLanguages.write(root, Arrays.asList("en", "tr"));
        check(root, null, null, READY);
        SpokenLanguages.write(root, Arrays.asList("az", "tr"));
        check(root, null, null, SETUP_REQUIRED);
        check(root, ModelCatalog.languageId(), null, PENDING);

        // Android can report Hebrew by its older code.
        SpokenLanguages.write(root, Arrays.asList("iw", "en"));
        select(root, ModelCatalog.findByFileName("he.tzf.gz"), true);
        check(root, null, "iw", READY);
        check(root, null, null, READY);

        // Multi-pack routing: active pl-cs-sk + companion en-es-it-pt + companion fr-de (3 packs).
        File multi = Files.createTempDirectory("multi-pack-readiness").toFile();
        ModelDescriptor plCsSk = ModelCatalog.findByFileName("pl-cs-sk.tzf.gz");
        ModelDescriptor enEsItPt = ModelCatalog.findByFileName("en-es-it-pt.tzf.gz");
        ModelDescriptor frDe = ModelCatalog.findByFileName("fr-de.tzf.gz");
        List<String> skEn = Arrays.asList("sk", "en"), csSk = Arrays.asList("cs", "sk");
        select(multi, plCsSk, true);
        // A single usable language needs no detector.
        assert SpokenLanguages.missingDetector(multi, plCsSk, skEn) == null;
        // A pack without the saved languages can still be chosen beside one that has them.
        assert !ModelGuidance.needsLanguageChoice(multi, enEsItPt, csSk, "");
        assert ModelGuidance.needsLanguageChoice(multi, enEsItPt, Arrays.asList("ja", "fa"), "");
        assert ModelGuidance.needsLanguageChoice(multi, enEsItPt, Arrays.asList(), "sk");
        installPack(multi, enEsItPt, true);
        assert SpokenLanguages.missingDetector(multi, plCsSk, skEn) == ModelCatalog.tinyLanguageId();
        SpokenLanguages.write(multi, Arrays.asList("sk", "en"));
        assert Arrays.asList("sk", "en").equals(
                ModelGuidance.installedPackLanguages(multi, plCsSk, Arrays.asList("sk", "en"), ""));
        // Two covered languages require a language detector (compact tinylid or GGUF).
        check(multi, null, null, SETUP_REQUIRED);
        check(multi, ModelCatalog.tinyLanguageId(), null, PENDING);
        check(multi, ModelCatalog.languageId(), null, PENDING);
        checkAdvisoryDefault(multi, ModelCatalog.tinyLanguageId(), "en-US", PENDING);
        checkAdvisoryDefault(multi, null, "ru", SETUP_REQUIRED);
        installAux(multi, ModelCatalog.tinyLanguageId());
        check(multi, null, null, READY);
        check(multi, null, "sk", READY);
        check(multi, null, "en-US", READY);
        check(multi, null, "de", UNSUPPORTED);
        RecognitionModelReadiness advisory = evaluateLegacy(
                multi, false, null, "en-US", false);
        assert advisory.state == READY && "en-US".equals(advisory.languageTag);
        assert advisory.modelFile.getName().equals(plCsSk.fileName);
        checkAdvisoryDefault(multi, null, "de", READY);

        // Adding a third installed pack covers a third language automatically.
        installPack(multi, frDe, true);
        SpokenLanguages.write(multi, Arrays.asList("sk", "en", "de"));
        assert Arrays.asList("sk", "en", "de").equals(
                ModelGuidance.installedPackLanguages(multi, plCsSk, Arrays.asList("sk", "en", "de"), ""));
        check(multi, null, null, READY);
        check(multi, null, "de-DE", READY);
        check(multi, null, "ja", UNSUPPORTED);

        // The compact detector serves only packs. Whisper also writes languages it doesn't know.
        ModelDescriptor whisper = ModelCatalog.findByFileName("whisper-small-Q4_K_M.gguf");
        assert SpokenLanguages.detectorInstalled(multi, plCsSk);
        assert !SpokenLanguages.detectorInstalled(multi, whisper);
        assert SpokenLanguages.missingDetector(multi, plCsSk, skEn) == null;
        assert SpokenLanguages.missingDetector(multi, whisper, skEn) == ModelCatalog.languageId();
        assert SpokenLanguages.missingDetector(multi, whisper, Arrays.asList("sk")) == null;
        // Nano doesn't write Slovak, so the detector would not make it usable.
        assert SpokenLanguages.missingDetector(multi, ModelCatalog.findByFileName(ModelCatalog.COHERE_2_NANO_FILE), skEn) == null;
        assert SpokenLanguages.missingDetector(multi, ModelCatalog.findByFileName(ModelCatalog.COHERE_2_NANO_FILE),
                Arrays.asList("de", "en")) == ModelCatalog.languageId();
        assert SpokenLanguages.missingDetector(multi, whisper, Arrays.asList("iw", "en")) == ModelCatalog.languageId();
        for (String none : new String[] {ModelCatalog.GRANITE_5_FILE, ModelCatalog.PARAKEET_V2_FILE,
                "parakeet-tdt-0.6b-v3-Q8_0.gguf", "whisper-tiny.en-Q4_K_M.gguf"}) {
            assert SpokenLanguages.missingDetector(multi, ModelCatalog.findByFileName(none), skEn) == null : none;
        }
        select(multi, whisper, true);
        check(multi, null, null, SETUP_REQUIRED);
        check(multi, ModelCatalog.tinyLanguageId(), null, SETUP_REQUIRED);
        check(multi, ModelCatalog.languageId(), null, PENDING);
        installAux(multi, ModelCatalog.languageId());
        check(multi, null, null, READY);

        // Without its companion packs, the active pack still writes its own language.
        select(multi, plCsSk, true);
        for (ModelDescriptor removed : new ModelDescriptor[] {enEsItPt, frDe}) {
            assert new File(new File(multi, "models"), removed.fileName).delete();
        }
        assert Arrays.asList("sk").equals(
                ModelGuidance.installedPackLanguages(multi, plCsSk, Arrays.asList("sk", "en", "de"), ""));
        check(multi, null, null, READY);
        check(multi, null, "de", UNSUPPORTED);
    }

    private static void checkCommittedRoutes() throws Exception {
        File root = Files.createTempDirectory("recognition-committed-routes").toFile();
        ModelDescriptor german = ModelCatalog.findByFileName("fr-de.tzf.gz");
        ModelDescriptor english = ModelCatalog.findByFileName("en-ru-uk.tzf.gz");
        ModelDescriptor alternative = ModelCatalog.findByFileName("en-es-it-pt.tzf.gz");
        File primary = select(root, german, true);
        installPack(root, english, true);
        installPack(root, alternative, true);
        ModelDescriptor detector = ModelCatalog.tinyLanguageId();
        installAux(root, detector);
        SpokenLanguages.write(root, Arrays.asList("de", "en"));

        // The extra verified companion wins legacy planning but is outside the committed selection.
        check(root, null, "es", READY);
        check(root, null, "ru", UNSUPPORTED);
        RecognitionModelReadiness.TinyAsrRoutes committed = () ->
                new String[] {german.fileName, english.fileName, detector.fileName};
        RecognitionModelReadiness exactRussian = RecognitionModelReadiness.evaluateRequest(
                root, false, null, "ru-RU", true, committed);
        assert exactRussian.state == READY && primary.equals(exactRussian.modelFile);
        RecognitionModelReadiness exactSpanish = RecognitionModelReadiness.evaluateRequest(
                root, false, null, "es", true, committed);
        assert exactSpanish.state == UNSUPPORTED : exactSpanish.state;
        RecognitionModelReadiness advisory = RecognitionModelReadiness.evaluateRequest(
                root, false, null, "es", false, committed);
        assert advisory.state == READY && advisory.languageTag == null && advisory.modelFile == null;

        // A missing file in a valid selection needs setup even with an alternative cached.
        RecognitionModelReadiness.TinyAsrRoutes missingFile = () -> new String[0];
        RecognitionModelReadiness missing = RecognitionModelReadiness.evaluateRequest(
                root, true, null, null, true, missingFile);
        assert missing.state == COMMITTED_FILE_MISSING && missing.modelFile == null;
        RecognitionModelReadiness downloading = RecognitionModelReadiness.evaluateRequest(
                root, true, alternative, null, true, missingFile);
        assert downloading.state == COMMITTED_FILE_MISSING && downloading.modelFile == null;

        // An unreadable selection still fails without substituting a cached cohort.
        RecognitionModelReadiness.TinyAsrRoutes unavailable = () -> {
            throw new IOException("Selected companion is unavailable");
        };
        try {
            RecognitionModelReadiness.evaluateRequest(root, true, null, null, false, unavailable);
            throw new AssertionError("an invalid exact selection cannot fall back to another model");
        } catch (IOException expected) {
            assert expected.getMessage().contains("companion");
        }
        RecognitionModelReadiness invalid = RecognitionModelReadiness.evaluateRequest(
                root, false, null, "en--US", true, unavailable);
        assert invalid.state == INVALID;
    }

    private static RecognitionModelReadiness evaluateLegacy(File filesDir, boolean bundled,
            ModelDescriptor transfer, String requested, boolean requireLanguage) throws IOException {
        return RecognitionModelReadiness.evaluateRequest(
                filesDir, bundled, transfer, requested, requireLanguage, () -> null);
    }

    private static void checkAdvisoryDefault(File root, ModelDescriptor transfer, String language,
            RecognitionModelReadiness.State expected) throws IOException {
        RecognitionModelReadiness result = evaluateLegacy(
                root, false, transfer, language, false);
        assert result.state == expected : language + ": " + result.state + " != " + expected;
        assert result.languageTag == null && result.modelFile == null : language;
    }

    private static File installPack(File root, ModelDescriptor model, boolean verified) throws Exception {
        File dir = new File(root, "models");
        Files.createDirectories(dir.toPath());
        File path = new File(dir, model.fileName);
        try (RandomAccessFile modelFile = new RandomAccessFile(path, "rw")) {
            modelFile.setLength(model.byteSize);
            modelFile.write(new byte[] {0x1f, (byte) 0x8b});
        }
        if (verified) VerifiedModelProvenance.markVerified(root, path, model);
        else VerifiedModelProvenance.forget(root, model.fileName);
        return path;
    }

    private static File installAux(File root, ModelDescriptor detector) throws Exception {
        File dir = new File(root, ModelInstaller.AUXILIARY_DIRECTORY);
        Files.createDirectories(dir.toPath());
        File path = new File(dir, detector.fileName);
        try (RandomAccessFile file = new RandomAccessFile(path, "rw")) {
            file.setLength(detector.byteSize);
            if (detector.fileName.endsWith(".gz")) file.write(new byte[] {0x1f, (byte) 0x8b});
            else file.writeBytes("GGUF");
        }
        VerifiedModelProvenance.markVerified(root, path, detector);
        return path;
    }

    private static File select(File root, ModelDescriptor model, boolean verified) throws Exception {
        File dir = new File(root, "models");
        Files.createDirectories(dir.toPath());
        File path = new File(dir, model.fileName);
        try (RandomAccessFile modelFile = new RandomAccessFile(path, "rw")) {
            modelFile.setLength(model.byteSize);
            if (model.fileName.endsWith(".gz")) modelFile.write(new byte[] {0x1f, (byte) 0x8b});
            else modelFile.writeBytes("GGUF");
        }
        if (verified) VerifiedModelProvenance.markVerified(root, path, model);
        else VerifiedModelProvenance.forget(root, model.fileName);
        Files.write(new File(root, "active_model").toPath(),
                model.fileName.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    private static RecognitionModelReadiness check(File dir, ModelDescriptor transfer,
            String language, RecognitionModelReadiness.State expected) throws IOException {
        RecognitionModelReadiness result = evaluateLegacy(
                dir, false, transfer, language, true);
        assert result.state == expected : "Expected " + expected + ", got " + result.state;
        return result;
    }
}
