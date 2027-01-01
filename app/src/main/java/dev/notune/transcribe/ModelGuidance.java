package dev.notune.transcribe;

import java.util.List;

/** Version-specific behavior exposed by the app and conservative device guidance. */
final class ModelGuidance {
    enum DeviceFit { GOOD, DEMANDING, UNSUPPORTED, NOT_ENOUGH_RAM, NOT_ENOUGH_STORAGE }

    enum PreferredWords { AUDIO_CHECK, TEXT_HINTS, WORD_BOOST, TEXT_ONLY, UNKNOWN }
    enum Speed { BELOW_REALTIME, X3, X5, X6, X8, X10, X30, UNKNOWN }

    private ModelGuidance() {}

    static boolean isEnglishOnly(ModelDescriptor model) {
        return model.languages.size() == 1 && model.languages.contains("en");
    }

    // Match language_selection::model_policy. A saved list restricts the languages
    // a single-language model may use, even when it cannot switch between them.
    static boolean excludesEnglish(ModelDescriptor model, List<String> spoken) {
        return isEnglishOnly(model) && spoken.size() >= 2 && !spoken.contains("en");
    }

    static boolean isAutomaticGranite(ModelDescriptor model) {
        return ModelCatalog.GRANITE_5_FILE.equals(model.fileName)
                || ModelCatalog.GRANITE_4_1_2B_FILE.equals(model.fileName);
    }

    static boolean isLanguagePack(ModelDescriptor model) {
        return ModelCatalog.TINY_ASR.equals(model.architecture);
    }

    /** Matches language_selection::MAX_LOADED_PACKS. */
    static final int MAX_LOADED_PACKS = 4;

    /**
     * The languages a pack would use, matching language_selection::pack_languages. Empty means the
     * user has to change the language choice first; the detector picks among several.
     */
    static List<String> packLanguages(ModelDescriptor pack, List<String> spoken, String hint) {
        java.util.Set<String> chosen = new java.util.LinkedHashSet<>();
        for (String code : spoken.isEmpty() ? java.util.Collections.singletonList(hint) : spoken) {
            for (String own : pack.languages) {
                if (new java.util.Locale(own).getLanguage().equals(new java.util.Locale(code).getLanguage())) {
                    chosen.add(own);
                }
            }
        }
        if (chosen.isEmpty() && spoken.size() < 2 && pack.languages.size() == 1) chosen.addAll(pack.languages);
        return new java.util.ArrayList<>(chosen);
    }

    /**
     * The languages covered by the active TinyASR pack plus any verified companion packs installed
     * in {@code models/}, matching {@code language_selection::plan_pack_routes}.
     */
    static List<String> installedPackLanguages(
            java.io.File filesDir, ModelDescriptor activePack, List<String> spoken, String hint) {
        return installedPackLanguages(filesDir, activePack, spoken, hint, null);
    }

    static List<String> installedPackLanguages(java.io.File filesDir, ModelDescriptor activePack,
                                               List<String> spoken, String hint, ModelDescriptor pendingPack) {
        return coveredPackLanguages(packsInUse(filesDir, activePack, spoken, pendingPack), spoken, hint);
    }

    /** The requested languages covered by the active pack and its chosen companions. */
    static List<String> coveredPackLanguages(List<ModelDescriptor> selected, List<String> spoken, String hint) {
        if (selected.isEmpty()) return java.util.Collections.emptyList();
        if (spoken.size() < 2) return packLanguages(selected.get(0), spoken, hint);
        java.util.Set<String> chosen = new java.util.LinkedHashSet<>();
        for (String code : spoken) {
            String wantedLang = new java.util.Locale(code).getLanguage();
            for (ModelDescriptor pack : selected) {
                String match = matchPackLanguage(pack, wantedLang);
                if (match != null) {
                    chosen.add(match);
                    break;
                }
            }
        }
        return new java.util.ArrayList<>(chosen);
    }

    /** The packs the engine loads together: the active one and its companions. Empty for other models. */
    static List<ModelDescriptor> packsInUse(java.io.File filesDir, ModelDescriptor active) {
        if (active == null || !isLanguagePack(active)) return java.util.Collections.emptyList();
        return packsInUse(filesDir, active, SpokenLanguages.read(filesDir));
    }

    static List<ModelDescriptor> packsInUse(java.io.File filesDir, ModelDescriptor active, List<String> spoken) {
        if (active == null || !isLanguagePack(active)) return java.util.Collections.emptyList();
        return packsInUse(filesDir, active, spoken, null);
    }

    private static List<ModelDescriptor> packsInUse(
            java.io.File filesDir, ModelDescriptor active, List<String> spoken, ModelDescriptor pendingPack) {
        return spoken.size() < 2 ? java.util.Collections.singletonList(active)
                : selectInstalledPacks(filesDir, active, spoken, pendingPack);
    }

    /** Verified packs in {@code models/}, by file name. */
    static List<ModelDescriptor> installedPacks(java.io.File filesDir) {
        List<ModelDescriptor> packs = new java.util.ArrayList<>();
        java.io.File[] files = new java.io.File(filesDir, "models").listFiles();
        if (files == null) return packs;
        for (java.io.File file : files) {
            if (!file.isFile() || !file.getName().endsWith(ModelInstaller.PACK_EXTENSION)) continue;
            ModelDescriptor pack = ModelCatalog.findByFileName(file.getName());
            if (pack != null && isLanguagePack(pack)
                    && VerifiedModelProvenance.isVerified(filesDir, file, pack)) {
                packs.add(pack);
            }
        }
        packs.sort(java.util.Comparator.comparing(pack -> pack.fileName));
        return packs;
    }

    private static List<ModelDescriptor> selectInstalledPacks(
            java.io.File filesDir, ModelDescriptor activePack, List<String> spoken, ModelDescriptor pendingPack) {
        List<ModelDescriptor> selected = new java.util.ArrayList<>();
        selected.add(activePack);
        List<ModelDescriptor> companions = installedPacks(filesDir);
        companions.remove(activePack);
        companions.remove(pendingPack);

        boolean[] covered = new boolean[spoken.size()];
        for (int i = 0; i < spoken.size(); i++) {
            String wantedLang = new java.util.Locale(spoken.get(i)).getLanguage();
            covered[i] = matchPackLanguage(activePack, wantedLang) != null;
        }
        boolean[] used = new boolean[companions.size()];
        while (selected.size() < MAX_LOADED_PACKS) {
            int bestIdx = -1;
            int bestCount = 0;
            int bestFirst = Integer.MAX_VALUE;
            for (int c = 0; c < companions.size(); c++) {
                if (used[c]) continue;
                int count = 0;
                int first = Integer.MAX_VALUE;
                for (int i = 0; i < spoken.size(); i++) {
                    if (covered[i]) continue;
                    String wantedLang = new java.util.Locale(spoken.get(i)).getLanguage();
                    if (matchPackLanguage(companions.get(c), wantedLang) != null) {
                        count++;
                        if (first == Integer.MAX_VALUE) first = i;
                    }
                }
                if (count > bestCount || (count > 0 && count == bestCount && first < bestFirst)) {
                    bestIdx = c;
                    bestCount = count;
                    bestFirst = first;
                }
            }
            if (bestIdx < 0) break;
            used[bestIdx] = true;
            ModelDescriptor chosenPack = companions.get(bestIdx);
            selected.add(chosenPack);
            for (int i = 0; i < spoken.size(); i++) {
                if (!covered[i]) {
                    String wantedLang = new java.util.Locale(spoken.get(i)).getLanguage();
                    if (matchPackLanguage(chosenPack, wantedLang) != null) covered[i] = true;
                }
            }
        }
        return selected;
    }

    private static String matchPackLanguage(ModelDescriptor pack, String wantedLang) {
        for (String own : pack.languages) {
            if (new java.util.Locale(own).getLanguage().equals(wantedLang)) return own;
        }
        return null;
    }

    /** Whether the saved languages rule this model out until the user changes them. */
    static boolean needsLanguageChoice(
            java.io.File filesDir, ModelDescriptor model, List<String> spoken, String hint) {
        return isLanguagePack(model) ? installedPackLanguages(filesDir, model, spoken, hint).isEmpty()
                : excludesEnglish(model, spoken);
    }

    static ModelDescriptor.Capability detection(ModelDescriptor model) {
        return model.languageDetection;
    }

    static ModelDescriptor.Capability languageLock(ModelDescriptor model) {
        // Both Granite versions can accept a supported list, yet model_policy in
        // language_selection.rs deliberately drops a fixed hint for either one.
        return isAutomaticGranite(model) ? ModelDescriptor.Capability.UNSUPPORTED
                : model.languageChoice;
    }

    static ModelDescriptor.Capability translation(ModelDescriptor model) {
        return model.translation;
    }

    /** Personal corrections apply to every final transcript, independent of these preferences. */
    static PreferredWords preferredWords(ModelDescriptor model) {
        if (model.prompt == ModelDescriptor.Capability.SUPPORTED) return PreferredWords.TEXT_HINTS;
        if (isLanguagePack(model)) return PreferredWords.WORD_BOOST;
        switch (model.fileName) {
            case ModelCatalog.GRANITE_5_FILE:
            case ModelCatalog.COHERE_2_NANO_FILE:
            case "cohere-transcribe-2.0-nano-Q4_K_M.gguf":
            case "cohere-transcribe-2.0-Q4_K_M.gguf":
                return PreferredWords.AUDIO_CHECK;
            case DefaultModelContract.FILE_NAME:
            case "parakeet-tdt-0.6b-v3-Q8_0.gguf":
            case ModelCatalog.PARAKEET_V2_FILE:
            case "parakeet-primeline-Q4_K_M.gguf":
            case "parakeet-ultra-Q4_K_M.gguf":
            case ModelCatalog.NEMOTRON_UNIFIED_FILE:
                return PreferredWords.WORD_BOOST;
            case ModelCatalog.GRANITE_4_1_2B_FILE:
            case ModelCatalog.CANARY_FLASH_FILE:
            case "canary-1b-v2-Q4_K_M.gguf":
            case ModelCatalog.GIGAAM_V4_FILE:
            case ModelCatalog.GIGAAM_MULTILINGUAL_FILE:
            case ModelCatalog.RUMBLE_2_FLASH_FILE:
                return PreferredWords.TEXT_ONLY;
            default:
                return PreferredWords.UNKNOWN;
        }
    }

    /**
     * Rough speech seconds per processing second for individual pinned files.
     * Pixel 6a, two CPU threads. Three repeats of the same six short English/German
     * FLEURS clips after warmup gave median decode / audio ratios of 0.12
     * (Flash), 0.21 (v3 Q8) and 0.28–0.30 (Ultra and v3 Q4).
     * On 0.33 CPU kernels, four warm runs of the 11 s English benchmark
     * had medians of 1.03 s (Granite 5) and 2.37 s (Whisper Base). Turbo
     * took over 25 s on warm 10–11 s clips. In the app, already-loaded
     * Granite 4.1 took over 23 s for the same 11 s English recording.
     * On 0.6.0, warm repeats of the supported clips among five English and five
     * German FLEURS clips and four Russian LibriSpeech clips gave decode / audio
     * ratios of 0.21 (Cohere 2 Nano Q4), 0.10 (GigaAM v4 Q8), 0.34 (GigaAM
     * Multilingual v2 Q8) and 0.30 (Nemotron Unified).
     * Nano Q8 took 17.35 s for 112.8 s of English speech in 23 short clips.
     * Each of the 12 language packs ran four FLEURS clips in its own languages twice.
     * The ratios were 0.025 (Hindi, Polish and Turkish packs) to 0.037 (Hebrew),
     * with a median of 0.031. Loading took 0.22-0.27 s and peak memory was 99-122 MB.
     * Leave untested versions unrated even when a sibling has similar size.
     */
    static Speed speed(ModelDescriptor model) {
        if (isLanguagePack(model)) return Speed.X30;
        switch (model.fileName) {
            case ModelCatalog.CANARY_FLASH_FILE:
                return Speed.X8;
            case ModelCatalog.GRANITE_5_FILE:
            case ModelCatalog.GIGAAM_V4_FILE:
                return Speed.X10;
            case "whisper-base-Q4_K_M.gguf":
            case "parakeet-tdt-0.6b-v3-Q8_0.gguf":
            case "cohere-transcribe-2.0-nano-Q4_K_M.gguf":
                return Speed.X5;
            case ModelCatalog.COHERE_2_NANO_FILE:
                return Speed.X6;
            case DefaultModelContract.FILE_NAME:
            case ModelCatalog.GIGAAM_MULTILINGUAL_FILE:
            case ModelCatalog.NEMOTRON_UNIFIED_FILE:
            case "parakeet-ultra-Q4_K_M.gguf":
                return Speed.X3;
            case ModelCatalog.GRANITE_4_1_2B_FILE:
            case ModelCatalog.WHISPER_TURBO_FILE:
                return Speed.BELOW_REALTIME;
            default:
                return Speed.UNKNOWN;
        }
    }

    static DeviceFit fit(ModelDescriptor model, ModelRecommendation.DeviceProfile device) {
        if (!device.arm64 || (model.requiresDotProduct && !device.dotProduct)
                || (model.requiresFp16 && !device.fp16)) return DeviceFit.UNSUPPORTED;
        if (device.totalRamBytes < model.minimumRamBytes) return DeviceFit.NOT_ENOUGH_RAM;
        if (device.freeStorageBytes < model.minimumFreeBytes) return DeviceFit.NOT_ENOUGH_STORAGE;
        // Download size understates the work for short recordings. Even a
        // brief Turbo request goes through the full 30-second encoder.
        if (ModelCatalog.WHISPER_TURBO_FILE.equals(model.fileName)
                || ModelCatalog.GRANITE_4_1_2B_FILE.equals(model.fileName)
                || model.sizeTier() == ModelDescriptor.SizeTier.VERY_LARGE
                || (model.sizeTier() == ModelDescriptor.SizeTier.LARGE
                        && device.totalRamBytes < (8L << 30))
                || model.minimumRamBytes > device.totalRamBytes / 100L * 55L) {
            return DeviceFit.DEMANDING;
        }
        return DeviceFit.GOOD;
    }

    /** Largest option in one family that remains a conservative good fit. */
    static ModelDescriptor largestComfortableInFamily(
            List<ModelDescriptor> models, String family,
            ModelRecommendation.DeviceProfile device) {
        ModelDescriptor best = null;
        for (ModelDescriptor model : models) {
            if (!model.architecture.equals(family) || fit(model, device) != DeviceFit.GOOD) {
                continue;
            }
            if (!ModelCatalog.isGeneralFamilyChoice(model)) continue;
            if (best == null || model.byteSize > best.byteSize) best = model;
        }
        return best;
    }
}
