package dev.notune.transcribe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import static dev.notune.transcribe.PackCoveragePlan.Status.*;

public final class PackCoveragePlanTest {
    private static final ModelDescriptor WESTERN = pack("en-es-it-pt.tzf.gz");
    private static final ModelDescriptor EASTERN = pack("en-ru-uk.tzf.gz");
    private static final ModelDescriptor GERMAN = pack("fr-de.tzf.gz");
    private static final ModelDescriptor ODIA = pack("gu-bn-pa-si-or-as.tzf.gz");
    private static final ModelDescriptor DETECTOR = ModelCatalog.tinyLanguageId();
    private static final List<ModelDescriptor> CATALOG = ModelCatalog.curatedDownloads();

    public static void main(String[] args) {
        plansFromCheckedLanguages();
        reusesVerifiedPacksAndChoosesPrimary();
        reportsUnsupportedSelections();
        checksCompactDetectorLabels();
        findsFourPacksWhereGreedyFails();
        System.out.println("TinyASR language coverage planning passed");
    }

    private static void plansFromCheckedLanguages() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("cs-CZ"));
            PackCoveragePlan separate = plan(false, null, Collections.emptyList(), "en-US", "de");
            assert separate.languages.equals(Arrays.asList("en", "de")) : separate.languages;
            check(separate, Arrays.asList(WESTERN, GERMAN), Arrays.asList(DETECTOR, WESTERN, GERMAN));

            PackCoveragePlan together = plan(false, null, Collections.emptyList(), "es", "en");
            assert together.languages.equals(Arrays.asList("es", "en")) : together.languages;
            check(together, Collections.singletonList(WESTERN), Arrays.asList(DETECTOR, WESTERN));

            PackCoveragePlan single = plan(false, null, Collections.emptyList(), "en");
            check(single, Collections.singletonList(WESTERN), Collections.singletonList(WESTERN));
        } finally {
            Locale.setDefault(previous);
        }
    }

    private static void reusesVerifiedPacksAndChoosesPrimary() {
        PackCoveragePlan reused = plan(true, EASTERN, Collections.singletonList(EASTERN), "en", "de");
        check(reused, Arrays.asList(EASTERN, GERMAN), Collections.singletonList(GERMAN));

        // An active file counts as installed only when it is in the caller's verified inventory.
        PackCoveragePlan unverifiedActive = plan(true, EASTERN, Collections.emptyList(), "en");
        check(unverifiedActive, Collections.singletonList(WESTERN), Collections.singletonList(WESTERN));

        PackCoveragePlan otherRoute = plan(true, EASTERN, Collections.singletonList(EASTERN), "en", "es");
        check(otherRoute, Collections.singletonList(WESTERN), Collections.singletonList(WESTERN));

        List<ModelDescriptor> bothEnglishPacks = Arrays.asList(EASTERN, WESTERN);
        PackCoveragePlan current = plan(true, EASTERN, bothEnglishPacks, "en");
        check(current, Collections.singletonList(EASTERN), Collections.emptyList());

        List<ModelDescriptor> reverseCatalog = new ArrayList<>(CATALOG);
        Collections.reverse(reverseCatalog);
        PackCoveragePlan byFilename = PackCoveragePlan.plan(Collections.singletonList("en"), null,
                bothEnglishPacks, reverseCatalog, true);
        check(byFilename, Collections.singletonList(WESTERN), Collections.emptyList());

        PackCoveragePlan keptPrimary = plan(true, GERMAN, Arrays.asList(WESTERN, GERMAN), "en", "de");
        assert keptPrimary.languages.equals(Arrays.asList("en", "de")) : keptPrimary.languages;
        check(keptPrimary, Arrays.asList(GERMAN, WESTERN), Collections.emptyList());
    }

    private static void reportsUnsupportedSelections() {
        PackCoveragePlan unsupported = plan(true, null, Collections.emptyList(), "en", "ja", "nn");
        assert unsupported.languages.equals(Arrays.asList("en", "ja", "nn")) : unsupported.languages;
        blocked(unsupported, UNSUPPORTED, "ja", "nn");
        blocked(plan(true, null, Collections.emptyList(), "---", "ja"), UNSUPPORTED, "---", "ja");
        blocked(plan(false, null, Collections.emptyList()), EMPTY);
        blocked(plan(true, null, Collections.emptyList(), "en", "de", "es", "fr", "no", "sv", "hi", "sk", "it"),
                LANGUAGE_LIMIT);

        PackCoveragePlan hebrew = plan(false, null, Collections.emptyList(), "iw-IL", "he");
        assert hebrew.languages.equals(Collections.singletonList("he")) : hebrew.languages;
        ModelDescriptor hebrewPack = pack("he.tzf.gz");
        check(hebrew, Collections.singletonList(hebrewPack), Collections.singletonList(hebrewPack));

        ModelDescriptor nordic = pack("nl-sv-no-da-is-af.tzf.gz");
        check(plan(false, null, Collections.emptyList(), "no"),
                Collections.singletonList(nordic), Collections.singletonList(nordic));
        blocked(plan(true, null, Collections.emptyList(), "en", "de", "hi", "sk", "sv"), PACK_LIMIT);
    }

    private static void checksCompactDetectorLabels() {
        PackCoveragePlan single = plan(false, WESTERN, Collections.singletonList(WESTERN), "or");
        check(single, Collections.singletonList(ODIA), Collections.singletonList(ODIA));
        // The compact detector has Odia even though the general detector lacks it.
        PackCoveragePlan together = plan(false, null, Collections.emptyList(), "en", "or");
        check(together, Arrays.asList(WESTERN, ODIA), Arrays.asList(DETECTOR, WESTERN, ODIA));

        ModelDescriptor fixture = fixture("en", "zz");
        List<String> wanted = Arrays.asList("en", "zz");
        List<ModelDescriptor> packs = Collections.singletonList(fixture);
        blocked(PackCoveragePlan.plan(wanted, null, Collections.emptyList(), packs, false),
                DETECTOR_UNSUPPORTED, "zz");
    }

    private static void findsFourPacksWhereGreedyFails() {
        ModelDescriptor first = fixture("en", "de");
        ModelDescriptor second = fixture("es", "fr");
        ModelDescriptor third = fixture("it", "pt");
        ModelDescriptor fourth = fixture("nl", "sv");
        // The largest pack leaves four separate uncovered languages and cannot fit the pack cap.
        ModelDescriptor decoy = fixture("en", "es", "it", "nl");
        List<String> wanted = Arrays.asList("en", "de", "es", "fr", "it", "pt", "nl", "sv");
        List<ModelDescriptor> solution = Arrays.asList(first, second, third, fourth);
        PackCoveragePlan result = PackCoveragePlan.plan(wanted, decoy, Collections.singletonList(decoy),
                Arrays.asList(decoy, fourth, third, second, first), true);
        assert result.languages.equals(wanted) : result.languages;
        check(result, solution, solution);

        // A complete set can also use an installed pinned pack absent from the current catalog.
        PackCoveragePlan reused = PackCoveragePlan.plan(wanted, first, Collections.singletonList(first),
                Arrays.asList(decoy, fourth, third, second), true);
        check(reused, solution, Arrays.asList(second, third, fourth));
    }

    private static PackCoveragePlan plan(boolean detector, ModelDescriptor active,
                                         List<ModelDescriptor> installed, String... languages) {
        return PackCoveragePlan.plan(Arrays.asList(languages), active, installed, CATALOG, detector);
    }

    private static void check(PackCoveragePlan plan, List<ModelDescriptor> packs, List<ModelDescriptor> downloads) {
        assert plan.status == COVERED : plan.status;
        assert plan.unavailableLanguages.isEmpty() : plan.unavailableLanguages;
        assert plan.packs.equals(packs) : plan.packs;
        assert plan.downloads.equals(downloads) : plan.downloads;
        assert plan.downloadBytes == downloads.stream().mapToLong(download -> download.byteSize).sum()
                : plan.downloadBytes;
    }

    private static void blocked(PackCoveragePlan plan, PackCoveragePlan.Status status, String... unavailable) {
        assert plan.status == status : plan.status;
        assert plan.unavailableLanguages.equals(Arrays.asList(unavailable)) : plan.unavailableLanguages;
        assert plan.packs.isEmpty() : plan.packs;
        assert plan.downloads.isEmpty() && plan.downloadBytes == 0 : plan.downloads;
    }

    private static ModelDescriptor fixture(String... languages) {
        String fileName = String.join("-", languages) + ModelInstaller.PACK_EXTENSION;
        String source = "https://example.test/";
        ModelDescriptor.Capability unsupported = ModelDescriptor.Capability.UNSUPPORTED;
        return new ModelDescriptor(fileName, fileName, ModelCatalog.TINY_ASR, ModelCatalog.TINY_ASR, fileName,
                100, String.join("", Collections.nCopies(64, "a")), source + fileName, source, "", "",
                Collections.emptySet(), false, false, new LinkedHashSet<>(Arrays.asList(languages)),
                unsupported, unsupported, unsupported, unsupported, 0, 0, ModelDescriptor.Provenance.EXACT_PINNED);
    }

    private static ModelDescriptor pack(String fileName) {
        return ModelCatalog.findByFileName(fileName);
    }
}
