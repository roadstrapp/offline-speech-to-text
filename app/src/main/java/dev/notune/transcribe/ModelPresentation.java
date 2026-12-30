package dev.notune.transcribe;

/** Human-readable labels. File names and descriptor IDs remain the storage identity. */
public final class ModelPresentation {
    private ModelPresentation() { }

    public static String nameForFile(String fileName) {
        if (fileName == null || fileName.isEmpty()) return "Parakeet v3";
        ModelDescriptor descriptor = ModelCatalog.findByFileName(fileName);
        return descriptor == null ? importedName(fileName) : shortName(descriptor);
    }

    public static String shortName(ModelDescriptor descriptor) {
        if (descriptor == null) return "Model";
        if ("parakeet-tdt-0.6b-v3-q4km".equals(descriptor.id)) return "Parakeet v3";
        if ("parakeet-primeline-q4km".equals(descriptor.id)) return "Parakeet primeLine";
        switch (descriptor.fileName) {
            case ModelCatalog.GRANITE_4_1_2B_FILE: return "Granite 4.1 2B";
            case ModelCatalog.CANARY_FLASH_FILE: return "Canary 180M Flash";
            case "canary-1b-v2-Q4_K_M.gguf": return "Canary 1B v2";
            case ModelCatalog.PARAKEET_V2_FILE: return "Parakeet TDT v2";
            case "parakeet-ultra-Q4_K_M.gguf": return "Parakeet Ultra";
            case "whisper-tiny.en-Q4_K_M.gguf": return "Whisper Tiny.en";
            case "whisper-tiny-Q4_K_M.gguf": return "Whisper Tiny";
            case "whisper-base-Q4_K_M.gguf": return "Whisper Base";
            case "whisper-small-Q4_K_M.gguf": return "Whisper Small";
            case "whisper-medium-Q4_K_M.gguf": return "Whisper Medium";
            case ModelCatalog.WHISPER_TURBO_FILE: return "Whisper Large v3 Turbo";
            case "whisper-large-v3-Q4_K_M.gguf": return "Whisper Large v3";
            case ModelCatalog.COHERE_2_NANO_FILE: return "Cohere Transcribe 2 Nano";
            case ModelCatalog.GIGAAM_V4_FILE: return "GigaAM v4";
            case ModelCatalog.GIGAAM_MULTILINGUAL_FILE: return "GigaAM Multilingual v2";
            case ModelCatalog.NEMOTRON_UNIFIED_FILE: return "Nemotron Unified";
            case ModelCatalog.RUMBLE_2_FLASH_FILE: return "Rumble 2 Flash";
        }
        if (ModelGuidance.isLanguagePack(descriptor)) return packName(descriptor);
        String label = descriptor.displayName.replaceAll("\\s*·\\s*Q[0-9][A-Za-z0-9_]*$", "");
        return label.trim();
    }

    /** A pack is known by its languages, in the device's language; long lists are shortened. */
    private static String packName(ModelDescriptor pack) {
        java.util.List<String> names = languageNames(pack.languages);
        String shown = String.join(", ", names.size() <= 3 ? names : names.subList(0, 2));
        return pack.architecture + " " + shown + (names.size() <= 3 ? "" : " +" + (names.size() - 2));
    }

    /** The languages, for a pack whose name had to leave some out; otherwise null. */
    static String languageList(ModelDescriptor pack) {
        java.util.List<String> names = languageNames(pack.languages);
        return names.size() <= 3 ? null : String.join(", ", names);
    }

    static java.util.List<String> languageNames(java.util.Collection<String> tags) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String tag : tags) names.add(java.util.Locale.forLanguageTag(tag).getDisplayLanguage());
        return names;
    }

    public static String importedName(String fileName) {
        String label = fileName.replaceAll("(?i)\\.gguf$", "")
                .replace('_', ' ').replace('-', ' ').trim();
        if (label.isEmpty() || label.matches("(?i)[0-9a-f]{24,}")) return "Imported model";
        if (label.codePointCount(0, label.length()) > 48)
            label = label.substring(0, label.offsetByCodePoints(0, 48)).trim() + "…";
        return label;
    }
}
