package dev.notune.transcribe;

/** Checks that the compact UI label never changes the exact artifact identity. */
public final class ModelPresentationTest {
    public static void main(String[] args) {
        ModelDescriptor standard = ModelCatalog.verifiedDefault();
        ModelDescriptor prime = ModelCatalog.findById("parakeet-primeline-q4km");
        assert prime != null;
        assert "Parakeet v3".equals(ModelPresentation.nameForFile(standard.fileName));
        assert "Parakeet primeLine".equals(ModelPresentation.nameForFile(prime.fileName));
        assert !ModelPresentation.shortName(standard).equals(ModelPresentation.shortName(prime));
        assert "Whisper Small".equals(ModelPresentation.nameForFile(
                "whisper-small-Q4_K_M.gguf"));
        assert "Granite Speech 5".equals(ModelPresentation.nameForFile(ModelCatalog.GRANITE_5_FILE));
        assert "Granite 4.1 2B".equals(ModelPresentation.nameForFile(ModelCatalog.GRANITE_4_1_2B_FILE));
        assert "Canary 1B v2".equals(ModelPresentation.nameForFile("canary-1b-v2-Q4_K_M.gguf"));
        assert "Whisper Base".equals(ModelPresentation.nameForFile("whisper-base-Q4_K_M.gguf"));
        java.util.Set<String> names = new java.util.HashSet<>();
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            assert names.add(ModelPresentation.shortName(model)) : model.fileName;
            assert ModelGuidance.preferredWords(model) != ModelGuidance.PreferredWords.UNKNOWN;
        }
        ModelDescriptor v2 = ModelCatalog.findByFileName(ModelCatalog.PARAKEET_V2_FILE);
        assert "Parakeet TDT v2".equals(ModelPresentation.nameForFile(v2.fileName));
        assert ModelGuidance.isEnglishOnly(v2) && !ModelGuidance.isEnglishOnly(standard);
        assert ModelGuidance.excludesEnglish(v2, java.util.Arrays.asList("fr", "de"));
        assert !ModelGuidance.excludesEnglish(v2, java.util.Arrays.asList("fr", "en"));
        assert !ModelGuidance.excludesEnglish(v2, java.util.Collections.emptyList());
        assert !ModelGuidance.excludesEnglish(standard, java.util.Arrays.asList("fr", "de"));
        assert ModelGuidance.languageLock(v2) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.detection(v2) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.translation(v2) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.preferredWords(v2) == ModelGuidance.PreferredWords.WORD_BOOST;
        checkComparisonRows();
        checkLanguagePacks();
        String imported = ModelPresentation.nameForFile("my_local_recording_model.gguf");
        assert "my local recording model".equals(imported);
        assert !imported.contains(".gguf");
        assert ModelPresentation.importedName("a".repeat(70) + ".gguf").length() <= 49;
    }

    private static void checkLanguagePacks() {
        java.util.Locale device = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.ENGLISH);
        assert "TinyASR Persian".equals(ModelPresentation.nameForFile("fa.tzf.gz"));
        assert "TinyASR Turkish, Azerbaijani".equals(ModelPresentation.nameForFile("tr-az.tzf.gz"));
        assert "TinyASR Tamil, Telugu +2".equals(ModelPresentation.nameForFile("ta-te-kn-ml.tzf.gz"));
        assert "Polish, Czech, Slovak".equals(
                ModelPresentation.languageList(ModelCatalog.findByFileName("pl-cs-sk.tzf.gz")));
        assert "Tamil, Telugu, Kannada, Malayalam".equals(
                ModelPresentation.languageList(ModelCatalog.findByFileName("ta-te-kn-ml.tzf.gz")));
        java.util.Locale.setDefault(device);
        for (ModelDescriptor pack : ModelCatalog.verifiedDownloads()) {
            if (!ModelGuidance.isLanguagePack(pack)) continue;
            assert pack.isVerifiedDownload() && ModelInstaller.isSafeSpeechModelName(pack.fileName);
            assert !ModelInstaller.isSafeModelName(pack.fileName) : "packs cannot be imported";
            assert pack.fileName.equals(String.join("-", pack.languages) + ".tzf.gz");
            assert ModelGuidance.detection(pack) == ModelDescriptor.Capability.UNSUPPORTED;
            assert ModelGuidance.languageLock(pack) == ModelDescriptor.Capability.SUPPORTED;
        }
    }

    private static void checkComparisonRows() {
        ModelDescriptor granite = ModelCatalog.findByFileName(ModelCatalog.GRANITE_5_FILE);
        ModelDescriptor granite2b = ModelCatalog.findByFileName(ModelCatalog.GRANITE_4_1_2B_FILE);
        ModelDescriptor base = ModelCatalog.findByFileName("whisper-base-Q4_K_M.gguf");
        ModelDescriptor turbo = ModelCatalog.findByFileName(ModelCatalog.WHISPER_TURBO_FILE);
        ModelDescriptor english = ModelCatalog.findByFileName("whisper-tiny.en-Q4_K_M.gguf");
        ModelDescriptor canary = ModelCatalog.findByFileName("canary-1b-v2-Q4_K_M.gguf");
        ModelDescriptor flash = ModelCatalog.findByFileName(ModelCatalog.CANARY_FLASH_FILE);
        ModelDescriptor parakeet = ModelCatalog.verifiedDefault();
        for (ModelDescriptor automatic : new ModelDescriptor[]{granite, granite2b, parakeet}) {
            assert ModelGuidance.detection(automatic) == ModelDescriptor.Capability.SUPPORTED;
            assert ModelGuidance.languageLock(automatic) == ModelDescriptor.Capability.UNSUPPORTED;
        }
        assert ModelGuidance.translation(granite2b) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.translation(granite) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.translation(base) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.translation(turbo) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.translation(english) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.translation(parakeet) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.translation(canary) == ModelDescriptor.Capability.UNKNOWN;
        assert ModelGuidance.translation(flash) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.languageLock(base) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.languageLock(english) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.languageLock(canary) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.detection(canary) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.preferredWords(granite) == ModelGuidance.PreferredWords.AUDIO_CHECK;
        assert ModelGuidance.preferredWords(granite2b) == ModelGuidance.PreferredWords.TEXT_ONLY;
        assert ModelGuidance.preferredWords(base) == ModelGuidance.PreferredWords.TEXT_HINTS;
        assert ModelGuidance.preferredWords(parakeet) == ModelGuidance.PreferredWords.WORD_BOOST;
        assert ModelGuidance.speed(canary) == ModelGuidance.Speed.UNKNOWN;
        assert ModelGuidance.speed(granite) == ModelGuidance.Speed.X10;
        assert ModelGuidance.speed(base) == ModelGuidance.Speed.X5;
        assert ModelGuidance.speed(granite2b) == ModelGuidance.Speed.BELOW_REALTIME;
        assert ModelGuidance.speed(flash) == ModelGuidance.Speed.X8;
        assert ModelGuidance.speed(parakeet) == ModelGuidance.Speed.X3;
        assert ModelGuidance.speed(turbo) == ModelGuidance.Speed.BELOW_REALTIME;
        assert ModelGuidance.speed(english) == ModelGuidance.Speed.UNKNOWN;
        ModelDescriptor nano = ModelCatalog.findByFileName(ModelCatalog.COHERE_2_NANO_FILE);
        ModelDescriptor gigaam = ModelCatalog.findByFileName(ModelCatalog.GIGAAM_V4_FILE);
        ModelDescriptor gigaamMultilingual = ModelCatalog.findByFileName(ModelCatalog.GIGAAM_MULTILINGUAL_FILE);
        assert "Cohere Transcribe 2 Nano".equals(ModelPresentation.nameForFile(nano.fileName));
        assert "GigaAM v4".equals(ModelPresentation.nameForFile(gigaam.fileName));
        assert "GigaAM Multilingual v2".equals(ModelPresentation.nameForFile(gigaamMultilingual.fileName));
        for (ModelDescriptor model : new ModelDescriptor[]{nano, gigaam, gigaamMultilingual}) {
            assert ModelGuidance.preferredWords(model) == (model == nano
                    ? ModelGuidance.PreferredWords.AUDIO_CHECK : ModelGuidance.PreferredWords.TEXT_ONLY);
            assert ModelGuidance.translation(model) == ModelDescriptor.Capability.UNSUPPORTED;
        }
        assert ModelGuidance.speed(nano) == ModelGuidance.Speed.X6;
        assert ModelGuidance.languageLock(nano) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.detection(nano) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.speed(gigaam) == ModelGuidance.Speed.X10;
        assert ModelGuidance.speed(gigaamMultilingual) == ModelGuidance.Speed.X3;
        ModelDescriptor nemotron = ModelCatalog.findByFileName(ModelCatalog.NEMOTRON_UNIFIED_FILE);
        assert "Nemotron Unified".equals(ModelPresentation.nameForFile(nemotron.fileName));
        assert ModelGuidance.preferredWords(nemotron) == ModelGuidance.PreferredWords.WORD_BOOST;
        assert ModelGuidance.speed(nemotron) == ModelGuidance.Speed.X3;
        ModelDescriptor rumble = ModelCatalog.findByFileName(ModelCatalog.RUMBLE_2_FLASH_FILE);
        assert "Rumble 2 Flash".equals(ModelPresentation.nameForFile(rumble.fileName));
        assert ModelGuidance.preferredWords(rumble) == ModelGuidance.PreferredWords.TEXT_ONLY;
        assert ModelGuidance.languageLock(rumble) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.detection(rumble) == ModelDescriptor.Capability.SUPPORTED;
        assert ModelGuidance.translation(rumble) == ModelDescriptor.Capability.UNSUPPORTED;
        assert ModelGuidance.speed(rumble) == ModelGuidance.Speed.UNKNOWN;
    }
}
