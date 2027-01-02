package dev.notune.transcribe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;

/** Plans the exact checked TinyASR languages from an already verified inventory. */
final class PackCoveragePlan {
    enum Status { COVERED, EMPTY, LANGUAGE_LIMIT, UNSUPPORTED, DETECTOR_UNSUPPORTED, PACK_LIMIT }

    // Primary labels from the tinylid.bin.gz pinned in ModelCatalog. The native loader folds
    // ckb and kmr into ku; the "other" output is not a recognition language.
    private static final Set<String> TINY_LID_LANGUAGES = new HashSet<>(Arrays.asList((
            "af am ar as az ba be bg bn bs ca cs da de el en es et fa fi fr gu he hi hr hu hy id is it ja ka "
            + "kk km kn ko ku ky lo lt lv mk ml mn mr ms my ne nl no or pa pl pt ro ru si sk sl sq sr sv sw ta te tg th "
            + "tk tl tr tt uk ur uz vi yue zh").split(" ")));

    final Status status;
    final List<String> languages;
    final List<String> unavailableLanguages;
    /** The first pack can be activated. The remaining packs cover the other requested routes. */
    final List<ModelDescriptor> packs;
    /** Missing artifacts in download order, including the detector when required. */
    final List<ModelDescriptor> downloads;
    final long downloadBytes;

    private PackCoveragePlan(Status status, List<String> languages, List<String> unavailableLanguages,
                             List<ModelDescriptor> packs, List<ModelDescriptor> downloads) {
        this.status = status;
        this.languages = Collections.unmodifiableList(languages);
        this.unavailableLanguages = Collections.unmodifiableList(unavailableLanguages);
        this.packs = Collections.unmodifiableList(packs);
        this.downloads = Collections.unmodifiableList(downloads);
        long bytes = 0;
        for (ModelDescriptor download : downloads) bytes += download.byteSize;
        downloadBytes = bytes;
    }

    /**
     * Prefers fewer new bytes, then fewer packs, then retaining the current verified pack,
     * then the lexicographically first set of filenames. Without a retained primary, the
     * first selected pack for the first checked language becomes primary.
     * {@code detectorInstalled} means a verified detector that can use these languages is available.
     */
    static PackCoveragePlan plan(List<String> checkedLanguages, ModelDescriptor active,
                                 List<ModelDescriptor> verifiedPacks, List<ModelDescriptor> catalog,
                                 boolean detectorInstalled) {
        Set<String> normalized = new LinkedHashSet<>();
        Set<String> unavailable = new LinkedHashSet<>();
        for (String code : checkedLanguages) {
            String language = routeCode(code);
            if (language.isEmpty()) unavailable.add(code);
            else normalized.add(language);
        }
        List<String> languages = new ArrayList<>(normalized);
        if (languages.isEmpty()) {
            return blocked(unavailable.isEmpty() ? Status.EMPTY : Status.UNSUPPORTED, languages, unavailable);
        }
        if (languages.size() > SpokenLanguages.MAX) {
            return blocked(Status.LANGUAGE_LIMIT, languages, Collections.emptySet());
        }

        TreeMap<String, ModelDescriptor> byFilename = new TreeMap<>();
        Set<String> installed = new HashSet<>();
        for (ModelDescriptor pack : catalog) {
            if (isPinnedPack(pack)) byFilename.put(pack.fileName, pack);
        }
        for (ModelDescriptor pack : verifiedPacks) {
            if (!isPinnedPack(pack)) continue;
            byFilename.put(pack.fileName, pack);
            installed.add(pack.fileName);
        }
        List<Candidate> candidates = new ArrayList<>();
        int available = 0;
        for (ModelDescriptor pack : byFilename.values()) {
            int coverage = coverage(pack, languages);
            if (coverage == 0) continue;
            candidates.add(new Candidate(pack, coverage, installed.contains(pack.fileName)));
            available |= coverage;
        }
        for (int i = 0; i < languages.size(); i++) {
            if ((available & (1 << i)) == 0) unavailable.add(languages.get(i));
        }
        if (!unavailable.isEmpty()) return blocked(Status.UNSUPPORTED, languages, unavailable);

        boolean needsDetector = SpokenLanguages.needsDetector(languages);
        if (needsDetector && !detectorInstalled) {
            for (String language : languages) {
                if (!compactDetectorSupports(language)) unavailable.add(language);
            }
            if (!unavailable.isEmpty()) return blocked(Status.DETECTOR_UNSUPPORTED, languages, unavailable);
        }

        Search search = new Search(candidates, (1 << languages.size()) - 1,
                active != null && installed.contains(active.fileName) ? active.fileName : null);
        search.cover(0, 0, 0, false, new ArrayList<>());
        if (search.best == null) return blocked(Status.PACK_LIMIT, languages, Collections.emptySet());

        Candidate primary = search.best.stream().filter(pack -> pack.model.fileName.equals(search.activeFile))
                .findFirst().orElseGet(() -> search.best.stream().filter(pack -> (pack.coverage & 1) != 0)
                        .findFirst().orElseThrow(() -> new IllegalStateException("No primary in covering pack set")));
        List<ModelDescriptor> packs = new ArrayList<>();
        packs.add(primary.model);
        List<ModelDescriptor> downloads = new ArrayList<>();
        if (needsDetector && !detectorInstalled) downloads.add(ModelCatalog.tinyLanguageId());
        if (primary.downloadBytes != 0) downloads.add(primary.model);
        for (Candidate pack : search.best) {
            if (pack == primary) continue;
            packs.add(pack.model);
            if (pack.downloadBytes != 0) downloads.add(pack.model);
        }
        return new PackCoveragePlan(Status.COVERED, languages, Collections.emptyList(), packs, downloads);
    }

    private static PackCoveragePlan blocked(Status status, List<String> languages, Set<String> unavailable) {
        return new PackCoveragePlan(status, languages, new ArrayList<>(unavailable),
                Collections.emptyList(), Collections.emptyList());
    }

    private static boolean isPinnedPack(ModelDescriptor pack) {
        return !pack.auxiliary && ModelGuidance.isLanguagePack(pack) && pack.isVerifiedDownload()
                && ModelInstaller.isSafeSpeechModelName(pack.fileName)
                && pack.fileName.endsWith(ModelInstaller.PACK_EXTENSION);
    }

    private static int coverage(ModelDescriptor pack, List<String> languages) {
        int coverage = 0;
        for (String code : pack.languages) {
            int index = languages.indexOf(routeCode(code));
            if (index >= 0) coverage |= 1 << index;
        }
        return coverage;
    }

    static boolean compactDetectorSupports(String language) {
        return TINY_LID_LANGUAGES.contains(language);
    }

    static String routeCode(String code) {
        if (code == null) return "";
        String primary = code.trim().split("[-_]", 2)[0].toLowerCase(Locale.ROOT);
        if (!primary.matches("[a-z]{2,3}")) return "";
        // Match native recognition_code. Norwegian varieties are distinct routes.
        return "iw".equals(primary) ? "he" : primary;
    }

    private static final class Candidate {
        final ModelDescriptor model;
        final int coverage;
        final long downloadBytes;

        Candidate(ModelDescriptor model, int coverage, boolean installed) {
            this.model = model;
            this.coverage = coverage;
            downloadBytes = installed ? 0 : model.byteSize;
        }
    }

    /** Enumerates combinations in filename order, so an exact tie keeps the first set. */
    private static final class Search {
        private final List<Candidate> candidates;
        private final int desired;
        private final String activeFile;
        List<Candidate> best;
        private long bestBytes = Long.MAX_VALUE;
        private boolean bestKeepsActive;

        Search(List<Candidate> candidates, int desired, String activeFile) {
            this.candidates = candidates;
            this.desired = desired;
            this.activeFile = activeFile;
        }

        void cover(int from, int covered, long bytes, boolean keepsActive, List<Candidate> picked) {
            if (bytes > bestBytes) return;
            if (covered == desired) {
                if (best == null || bytes < bestBytes || picked.size() < best.size()
                        || (picked.size() == best.size() && keepsActive && !bestKeepsActive)) {
                    best = new ArrayList<>(picked);
                    bestBytes = bytes;
                    bestKeepsActive = keepsActive;
                }
                return;
            }
            if (picked.size() == ModelGuidance.MAX_LOADED_PACKS) return;
            for (int i = from; i < candidates.size(); i++) {
                Candidate next = candidates.get(i);
                int combined = covered | next.coverage;
                if (combined == covered) continue;
                picked.add(next);
                cover(i + 1, combined, bytes + next.downloadBytes,
                        keepsActive || next.model.fileName.equals(activeFile), picked);
                picked.remove(picked.size() - 1);
            }
        }
    }
}
