package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Works out which saved languages a TinyASR pack needs, so a user can add one from its own page.
 * The languages of a pack already in use are kept, because packs run side by side.
 */
final class PackSetup {
    static final String LANGUAGES_CHANGED = "pack_languages_changed";
    /** CHANGE_LIST: only the user can decide, on the language page. */
    enum Step { READY, SAVE, ASK, CHANGE_LIST }

    final Step step;
    /** The languages to offer; only for {@link Step#ASK}. */
    final List<String> choices;
    /** The saved languages once this pack is in use. ASK assumes the first choice. */
    final List<String> languages;

    private PackSetup(Step step, List<String> choices, List<String> languages) {
        this.step = step;
        this.choices = choices;
        this.languages = languages;
    }

    /**
     * @param active the model in use, or null
     * @param phoneLanguage picked without asking when the pack has it
     * @param picked the user's answer to an earlier ASK, or null
     */
    static PackSetup plan(File filesDir, ModelDescriptor pack, ModelDescriptor active,
                          String phoneLanguage, String picked) {
        return plan(filesDir, pack, active, phoneLanguage, picked, false);
    }

    static PackSetup forDownload(File filesDir, ModelDescriptor pack, ModelDescriptor active,
                                 String phoneLanguage, String picked) {
        return plan(filesDir, pack, active, phoneLanguage, picked, true);
    }

    private static PackSetup plan(File filesDir, ModelDescriptor pack, ModelDescriptor active,
                                  String phoneLanguage, String picked, boolean downloading) {
        ModelDescriptor current = active == pack ? null : active;
        boolean besidePacks = current != null && ModelGuidance.isLanguagePack(current);
        List<String> saved = SpokenLanguages.read(filesDir);
        String hint = SpokenLanguages.fixedHint(filesDir);
        // A stopped install may have left its verified bytes among the current pack's companions.
        List<String> inUse = besidePacks
                ? ModelGuidance.installedPackLanguages(filesDir, current, saved, hint, downloading ? pack : null)
                : Collections.emptyList();
        List<String> base = !saved.isEmpty() ? saved : !inUse.isEmpty() ? inUse
                : hint.isEmpty() ? Collections.emptyList() : Collections.singletonList(hint);

        // An installed pack is being switched to, a new one is being added for something else.
        boolean installed = !downloading && ModelGuidance.installedPacks(filesDir).contains(pack);
        if (picked != null && find(pack.languages, picked) != null && find(base, picked) != null) {
            return new PackSetup(Step.READY, Collections.emptyList(), base);
        }
        for (String code : base) {
            if (find(pack.languages, code) != null && (installed || find(inUse, code) == null)) {
                return new PackSetup(Step.READY, Collections.emptyList(), base);
            }
        }
        boolean additive = besidePacks ? !base.isEmpty() : saved.size() >= 2;
        if (!additive && pack.languages.size() == 1) {
            return new PackSetup(Step.READY, Collections.emptyList(), new ArrayList<>(pack.languages));
        }

        List<String> choices = new ArrayList<>();
        for (String own : pack.languages) {
            if (find(base, own) == null && !(additive && SpokenLanguages.NOT_DETECTED.contains(own))) choices.add(own);
        }
        String choice = picked == null ? null : find(choices, picked);
        boolean chooseNorwegian = choices.contains("no") && (base.contains("nb") || base.contains("nn"));
        if (choice == null && !chooseNorwegian) {
            choice = choices.size() == 1 ? choices.get(0) : find(choices, phonePackLanguage(phoneLanguage));
        }
        boolean ask = choice == null;
        if (ask && !choices.isEmpty()) choice = choices.get(0);

        List<String> languages = new ArrayList<>(additive ? base : Collections.emptyList());
        if (choice != null) languages.add(choice);
        // One more pack would push out another one and its languages.
        List<ModelDescriptor> currentPacks = ModelGuidance.packsInUse(filesDir, current);
        boolean packsFull = currentPacks.size() == ModelGuidance.MAX_LOADED_PACKS && !currentPacks.contains(pack);
        if (choice == null || languages.size() > SpokenLanguages.MAX || packsFull) {
            return new PackSetup(Step.CHANGE_LIST, Collections.emptyList(), base);
        }
        return ask ? new PackSetup(Step.ASK, choices, languages)
                : new PackSetup(Step.SAVE, Collections.emptyList(), languages);
    }

    /** The detector to download before the pack can choose between {@link #languages}, or null. */
    ModelDescriptor missingDetector(File filesDir, ModelDescriptor pack) {
        return SpokenLanguages.missingDetector(filesDir, pack, languages);
    }

    void save(File filesDir) throws IOException {
        if (step == Step.SAVE) SpokenLanguages.write(filesDir, languages);
    }

    /** The caller holds the model installation lock and selection gate and has verified the pack. */
    void activateWhileLocked(File filesDir, SelectionRevision.Gate gate, String packFile) throws IOException {
        if (step == Step.SAVE) {
            PackActivation.activateWhileLocked(filesDir, gate, packFile, languages);
        } else {
            PackActivation.setModelWhileLocked(filesDir, gate, packFile);
        }
    }

    /** Keeps the chosen language with the download. The saved languages change only with {@link #atInstall}. */
    void remember(File filesDir, ModelDescriptor pack) throws IOException {
        File file = choiceFile(filesDir, pack);
        String choice = step == Step.SAVE ? languages.get(languages.size() - 1) : "";
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), choice.getBytes(StandardCharsets.UTF_8));
    }

    /** The language chosen for an unfinished download, or null. */
    static String remembered(File filesDir, ModelDescriptor pack) {
        try {
            String choice = new String(Files.readAllBytes(choiceFile(filesDir, pack).toPath()), StandardCharsets.UTF_8);
            return choice.isEmpty() ? null : choice;
        } catch (IOException none) {
            return null;
        }
    }

    static void forget(File filesDir, ModelDescriptor pack) throws IOException {
        Files.deleteIfExists(choiceFile(filesDir, pack).toPath());
    }

    /**
     * The languages to save once {@code pack} is selected, or null. Call it before installing the pack.
     * It starts from the languages saved now, because they can change during a download.
     */
    static PackSetup atInstall(File filesDir, ModelDescriptor pack) throws IOException {
        if (pack.auxiliary || !ModelGuidance.isLanguagePack(pack)) return null;
        // Downloads started by earlier versions do not have a language record.
        if (!choiceFile(filesDir, pack).isFile()) return null;
        String choice = remembered(filesDir, pack);
        PackSetup setup = forDownload(filesDir, pack, activeModel(filesDir), null, choice);
        if ((setup.step != Step.READY && !(setup.step == Step.SAVE && setup.languages.contains(choice)))
                || setup.missingDetector(filesDir, pack) != null) {
            throw new IOException(LANGUAGES_CHANGED);
        }
        return setup;
    }

    private static ModelDescriptor activeModel(File filesDir) {
        try {
            return ModelCatalog.findByFileName(new String(Files.readAllBytes(
                    new File(filesDir, "active_model").toPath()), StandardCharsets.UTF_8).trim());
        } catch (IOException none) {
            return null;
        }
    }

    private static File choiceFile(File filesDir, ModelDescriptor pack) {
        return new File(filesDir, "models/.downloads/" + pack.id + ".language");
    }

    /** Installed packs first, then packs for {@code wanted} languages, then the rest by name. */
    static List<ModelDescriptor> sorted(List<ModelDescriptor> packs, Predicate<ModelDescriptor> installed,
                                        List<String> wanted) {
        List<ModelDescriptor> sorted = new ArrayList<>(packs);
        sorted.sort(Comparator.<ModelDescriptor>comparingInt(pack -> installed.test(pack) ? 0
                        : count(pack, wanted) > 0 ? 1 : 2)
                .thenComparing(ModelPresentation::languageList, java.text.Collator.getInstance()));
        return sorted;
    }

    /** The languages the user chose, or the phone's language before any choice. */
    static List<String> wanted(File filesDir, String phoneLanguage) {
        List<String> chosen = chosen(filesDir);
        return chosen.isEmpty() ? Collections.singletonList(phonePackLanguage(phoneLanguage)) : chosen;
    }

    /** The pack for chosen languages the active model cannot recognize, or null. */
    static ModelDescriptor forMissingLanguages(File filesDir, ModelDescriptor active) {
        if (active == null) return null;
        List<String> missing = new ArrayList<>(chosen(filesDir));
        if (ModelGuidance.isLanguagePack(active)) {
            List<String> inUse = ModelGuidance.installedPackLanguages(filesDir, active,
                    SpokenLanguages.read(filesDir), SpokenLanguages.fixedHint(filesDir));
            missing.removeIf(code -> find(inUse, code) != null);
        } else {
            missing.removeIf(active::supportsLanguage);
        }
        List<ModelDescriptor> packs = new ArrayList<>(ModelCatalog.curatedDownloads());
        packs.removeIf(model -> !ModelGuidance.isLanguagePack(model) || model == active);
        return best(packs, missing);
    }

    /** The installed pack to use after the active one is deleted, or null. */
    static ModelDescriptor replacement(File filesDir) {
        List<String> spoken = SpokenLanguages.read(filesDir);
        List<ModelDescriptor> packs = ModelGuidance.installedPacks(filesDir);
        packs.removeIf(pack -> SpokenLanguages.missingDetector(filesDir, pack, spoken) != null);
        return best(packs, chosen(filesDir));
    }

    private static ModelDescriptor best(List<ModelDescriptor> packs, List<String> languages) {
        ModelDescriptor best = null;
        for (ModelDescriptor pack : packs) {
            if (count(pack, languages) > (best == null ? 0 : count(best, languages))) best = pack;
        }
        return best;
    }

    private static List<String> chosen(File filesDir) {
        List<String> spoken = SpokenLanguages.read(filesDir);
        String hint = SpokenLanguages.fixedHint(filesDir);
        return !spoken.isEmpty() || hint.isEmpty() ? spoken : Collections.singletonList(hint);
    }

    private static int count(ModelDescriptor pack, List<String> languages) {
        int count = 0;
        for (String code : languages) if (find(pack.languages, code) != null) count++;
        return count;
    }

    /** The entry of {@code codes} for the same language, or null. */
    private static String find(Iterable<String> codes, String code) {
        for (String candidate : codes) if (language(candidate).equals(language(code))) return candidate;
        return null;
    }

    /** A phone locale suggests a pack. A saved speech language must match a supported route. */
    private static String phonePackLanguage(String code) {
        String language = language(code);
        return "nb".equals(language) || "nn".equals(language) ? "no" : language;
    }

    private static String language(String code) {
        return new Locale(code == null ? "" : code).getLanguage();
    }
}
