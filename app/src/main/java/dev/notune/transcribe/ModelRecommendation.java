package dev.notune.transcribe;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Pure deterministic hard-filter for verified catalog entries. */
public final class ModelRecommendation {
    public enum Status { RECOMMENDED, NO_SAFE_MATCH }
    public enum Goal { BALANCED, COMPACT, MULTILINGUAL, TRANSLATE, QUALITY }
    public enum Reason {
        ABI_UNSUPPORTED,
        CPU_FEATURE_MISSING,
        INSUFFICIENT_RAM,
        INSUFFICIENT_STORAGE,
        LANGUAGE_UNSUPPORTED,
        FEATURE_UNSUPPORTED,
        NO_SAFE_MATCH
    }

    public static final class DeviceProfile {
        public final boolean arm64;
        public final boolean dotProduct;
        public final boolean fp16;
        public final long totalRamBytes;
        public final long freeStorageBytes;
        public final Double benchmarkRealtimeFactor;

        public DeviceProfile(boolean arm64, boolean dotProduct, boolean fp16,
                             long totalRamBytes, long freeStorageBytes,
                             Double benchmarkRealtimeFactor) {
            this.arm64 = arm64;
            this.dotProduct = dotProduct;
            this.fp16 = fp16;
            this.totalRamBytes = totalRamBytes;
            this.freeStorageBytes = freeStorageBytes;
            this.benchmarkRealtimeFactor = benchmarkRealtimeFactor;
        }
    }

    public static final class Request {
        public final String languageTag;
        private final List<String> spokenLanguages;
        public final boolean translation;
        public final Goal goal;

        public Request(String languageTag, boolean translation) {
            this(languageTag, translation, translation ? Goal.TRANSLATE : Goal.BALANCED);
        }

        public Request(String languageTag, boolean translation, Goal goal) {
            this(languageTag, Collections.emptyList(), translation, goal);
        }

        /** A saved multi-language selection supersedes the single hint, as in the engine. */
        public static Request forLanguages(String languageTag, List<String> spokenLanguages,
                                           boolean translation, Goal goal) {
            return new Request(languageTag, spokenLanguages, translation, goal);
        }

        private Request(String languageTag, List<String> spokenLanguages,
                        boolean translation, Goal goal) {
            this.spokenLanguages = spokenLanguages.size() < 2
                    ? Collections.emptyList() : new ArrayList<>(spokenLanguages);
            this.languageTag = !this.spokenLanguages.isEmpty() || languageTag == null
                    || languageTag.trim().equalsIgnoreCase("auto") ? "" : languageTag.trim();
            this.translation = translation || goal == Goal.TRANSLATE;
            this.goal = goal == null ? Goal.BALANCED : goal;
        }

        boolean matchesLanguages(ModelDescriptor model) {
            if (spokenLanguages.isEmpty()) return model.supportsLanguage(languageTag);
            // Parakeet ignores lists. Granite recognizes its supported languages
            // automatically. Other models need to follow the detector's hint.
            if (!ModelGuidance.isAutomaticGranite(model)
                    && ModelGuidance.languageLock(model) != ModelDescriptor.Capability.SUPPORTED) {
                return false;
            }
            for (String tag : spokenLanguages) {
                if (!model.supportsLanguage(tag)) return false;
            }
            return true;
        }
    }

    public static final class Result {
        public final Status status;
        public final ModelDescriptor model;
        public final List<Reason> reasons;

        Result(Status status, ModelDescriptor model, List<Reason> reasons) {
            this.status = status;
            this.model = model;
            this.reasons = Collections.unmodifiableList(new ArrayList<>(reasons));
        }
    }

    private ModelRecommendation() {}

    public static Result recommend(DeviceProfile device, Request request) {
        ModelDescriptor model = candidateFor(request, device);
        if (model == null) {
            return new Result(Status.NO_SAFE_MATCH, null,
                    Collections.singletonList(Reason.NO_SAFE_MATCH));
        }
        List<Reason> reasons = new ArrayList<>();
        if (model.abis.contains("arm64-v8a") && !device.arm64) {
            reasons.add(Reason.ABI_UNSUPPORTED);
        }
        if ((model.requiresDotProduct && !device.dotProduct)
                || (model.requiresFp16 && !device.fp16)) {
            reasons.add(Reason.CPU_FEATURE_MISSING);
        }
        if (device.totalRamBytes < model.minimumRamBytes) reasons.add(Reason.INSUFFICIENT_RAM);
        if (device.freeStorageBytes < model.minimumFreeBytes) reasons.add(Reason.INSUFFICIENT_STORAGE);
        if (!request.matchesLanguages(model)) reasons.add(Reason.LANGUAGE_UNSUPPORTED);
        if (request.translation && ModelGuidance.translation(model) != ModelDescriptor.Capability.SUPPORTED) {
            reasons.add(Reason.FEATURE_UNSUPPORTED);
        }
        if (reasons.isEmpty()) {
            return new Result(Status.RECOMMENDED, model, reasons);
        }
        reasons.add(Reason.NO_SAFE_MATCH);
        return new Result(Status.NO_SAFE_MATCH, null, reasons);
    }

    private static ModelDescriptor candidateFor(Request request, DeviceProfile device) {
        String language = java.util.Locale.forLanguageTag(request.languageTag).getLanguage();
        boolean english = "en".equals(language);
        String preferredFile;
        switch (request.goal) {
            case COMPACT:
                if (!request.translation && (english || "de".equals(language))) {
                    ModelDescriptor canary = ModelCatalog.findByFileName(ModelCatalog.CANARY_FLASH_FILE);
                    if (canary != null && hardCompatible(canary, device)) return canary;
                }
                preferredFile = english
                        ? "whisper-tiny.en-Q4_K_M.gguf" : "whisper-tiny-Q4_K_M.gguf";
                break;
            case MULTILINGUAL:
                // A saved list defines the coverage the user needs. With no list,
                // keep the broadest language choice, even on a supported locale.
                if (!request.spokenLanguages.isEmpty()) {
                    ModelDescriptor nano = ModelCatalog.findByFileName(ModelCatalog.COHERE_2_NANO_FILE);
                    if (hardCompatible(nano, device) && languageCompatible(nano, request)) return nano;
                }
                preferredFile = "whisper-small-Q4_K_M.gguf";
                break;
            case TRANSLATE:
                preferredFile = "whisper-small-Q4_K_M.gguf";
                break;
            case QUALITY:
                preferredFile = "whisper-large-v3-Q4_K_M.gguf";
                break;
            case BALANCED:
            default:
                if (!request.translation) {
                    ModelDescriptor granite = ModelCatalog.findByFileName(ModelCatalog.GRANITE_5_FILE);
                    if (hardCompatible(granite, device) && request.matchesLanguages(granite)) {
                        return granite;
                    }
                    ModelDescriptor localePreferred =
                            ModelCatalog.localePreferredBalanced(request.languageTag);
                    if (localePreferred != null && hardCompatible(localePreferred, device)
                            && request.matchesLanguages(localePreferred)) {
                        return localePreferred;
                    }
                }
                ModelDescriptor defaultModel = ModelCatalog.verifiedDefault();
                if (!request.translation && hardCompatible(defaultModel, device)
                        && request.matchesLanguages(defaultModel)) {
                    return defaultModel;
                }
                preferredFile = "whisper-small-Q4_K_M.gguf";
                break;
        }
        ModelDescriptor preferred = ModelCatalog.findByFileName(preferredFile);
        if (preferred != null && hardCompatible(preferred, device)
                && languageCompatible(preferred, request)) {
            return preferred;
        }
        String[] fallbacks;
        switch (request.goal) {
            case QUALITY:
                fallbacks = new String[] {
                        "whisper-medium-Q4_K_M.gguf", "whisper-small-Q4_K_M.gguf",
                        "whisper-base-Q4_K_M.gguf", "whisper-tiny-Q4_K_M.gguf"};
                break;
            case COMPACT:
                fallbacks = new String[] {
                        "whisper-tiny-Q4_K_M.gguf", "whisper-base-Q4_K_M.gguf",
                        "whisper-small-Q4_K_M.gguf", "whisper-medium-Q4_K_M.gguf",
                        "whisper-large-v3-turbo-Q4_K_M.gguf", "whisper-large-v3-Q4_K_M.gguf"};
                break;
            case MULTILINGUAL:
            case TRANSLATE:
            case BALANCED:
            default:
                fallbacks = new String[] {
                        "whisper-small-Q4_K_M.gguf", "whisper-medium-Q4_K_M.gguf",
                        "whisper-large-v3-turbo-Q4_K_M.gguf", "whisper-large-v3-Q4_K_M.gguf",
                        "whisper-base-Q4_K_M.gguf", "whisper-tiny-Q4_K_M.gguf"};
                break;
        }
        for (String fallback : fallbacks) {
            ModelDescriptor candidate = ModelCatalog.findByFileName(fallback);
            if (candidate != null && hardCompatible(candidate, device)
                    && languageCompatible(candidate, request)) return candidate;
        }
        // Return the goal's preferred model so recommend() can expose the exact
        // incompatibility reasons instead of collapsing every miss into a generic error.
        return preferred;
    }

    private static boolean hardCompatible(ModelDescriptor model, DeviceProfile device) {
        return (!model.abis.contains("arm64-v8a") || device.arm64)
                && (!model.requiresDotProduct || device.dotProduct)
                && (!model.requiresFp16 || device.fp16)
                && device.totalRamBytes >= model.minimumRamBytes
                && device.freeStorageBytes >= model.minimumFreeBytes;
    }

    private static boolean languageCompatible(ModelDescriptor model, Request request) {
        return request.matchesLanguages(model)
                && (!request.translation
                    || ModelGuidance.translation(model) == ModelDescriptor.Capability.SUPPORTED);
    }
}
