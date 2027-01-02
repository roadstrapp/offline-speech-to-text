package dev.notune.transcribe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class PackLanguageSearchTest {
    public static void main(String[] args) {
        List<ModelDescriptor> packs = new ArrayList<>();
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            if (ModelGuidance.isLanguagePack(model)) packs.add(model);
        }
        if (packs.size() != 16) throw new AssertionError("Expected all 16 language packs");
        assertMatches(packs, "English", Locale.ENGLISH, "en-es-it-pt", "en-ru-uk");
        assertMatches(packs, " Español ", Locale.ENGLISH, "en-es-it-pt");
        assertMatches(packs, "ESPANOL", Locale.GERMAN, "en-es-it-pt");
        assertMatches(packs, "Deutsch", Locale.ENGLISH, "fr-de");
        assertMatches(packs, "deutsch", Locale.GERMAN, "fr-de");
        assertMatches(packs, "German", Locale.GERMAN, "fr-de");
        assertMatches(packs, "alemán", Locale.forLanguageTag("es"), "fr-de");
        assertMatches(packs, "Afrikaans", Locale.ENGLISH, "nl-sv-no-da-is-af");
        assertMatches(packs, "Japan", Locale.ENGLISH);
        if (!PackLanguageSearch.filter(packs, " ", Locale.ENGLISH).equals(packs)) {
            throw new AssertionError("Clearing the query must restore all packs in order");
        }
    }

    private static void assertMatches(List<ModelDescriptor> packs, String query, Locale locale,
                                      String... expected) {
        List<String> ids = new ArrayList<>();
        for (ModelDescriptor model : PackLanguageSearch.filter(packs, query, locale)) {
            ids.add(model.id.substring("tinyasr-".length()));
        }
        if (!ids.equals(Arrays.asList(expected))) {
            throw new AssertionError(query + " matched " + ids + " instead of " + Arrays.toString(expected));
        }
    }
}
