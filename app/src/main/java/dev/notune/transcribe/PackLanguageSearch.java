package dev.notune.transcribe;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Finds packs by language while keeping the catalog's order. */
final class PackLanguageSearch {
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    private PackLanguageSearch() {}

    static List<ModelDescriptor> filter(List<ModelDescriptor> packs, String query, Locale locale) {
        String term = searchable(query.trim());
        if (term.isEmpty()) return packs;
        List<ModelDescriptor> matches = new ArrayList<>();
        for (ModelDescriptor pack : packs) {
            if (matchesLanguage(pack, term, locale)) matches.add(pack);
        }
        return matches;
    }

    private static boolean matchesLanguage(ModelDescriptor pack, String term, Locale locale) {
        for (String code : pack.languages) {
            Locale language = Locale.forLanguageTag(code);
            if (searchable(language.getDisplayLanguage(locale)).contains(term)
                    || searchable(language.getDisplayLanguage(Locale.ENGLISH)).contains(term)
                    || searchable(language.getDisplayLanguage(language)).contains(term)) {
                return true;
            }
        }
        return false;
    }

    private static String searchable(String value) {
        return MARKS.matcher(Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFD))
                .replaceAll("");
    }
}
