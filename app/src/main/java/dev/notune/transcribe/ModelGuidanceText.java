package dev.notune.transcribe;

/** Shared copy for setup, model lists and comparison. */
final class ModelGuidanceText {
    private ModelGuidanceText() {}

    static int speed(ModelDescriptor model) {
        switch (ModelGuidance.speed(model)) {
            case X8: return R.string.guidance_speed_8;
            case X10: return R.string.guidance_speed_10;
            case X30: return R.string.guidance_speed_30;
            case X6: return R.string.guidance_speed_6;
            case X5: return R.string.guidance_speed_5;
            case X3: return R.string.guidance_speed_3;
            case BELOW_REALTIME: return R.string.guidance_speed_below_one;
            default: return R.string.guidance_speed_unknown;
        }
    }

    static int dictionary(ModelDescriptor model) {
        switch (ModelGuidance.preferredWords(model)) {
            case AUDIO_CHECK: return R.string.guidance_audio;
            case TEXT_HINTS: return R.string.guidance_hints;
            case WORD_BOOST: return R.string.guidance_boost;
            case TEXT_ONLY: return R.string.guidance_text;
            default: return R.string.guidance_unknown;
        }
    }

    static int subtitle(ModelDescriptor model) {
        if (ModelGuidance.isLanguagePack(model)) return R.string.guidance_language_pack;
        switch (model.fileName) {
            case ModelCatalog.GRANITE_5_FILE: return R.string.guidance_granite_5;
            case ModelCatalog.GRANITE_4_1_2B_FILE: return R.string.guidance_granite_4;
            case ModelCatalog.CANARY_FLASH_FILE:
            case "canary-1b-v2-Q4_K_M.gguf": return R.string.guidance_choose_language;
            case "parakeet-primeline-Q4_K_M.gguf": return R.string.guidance_german;
            case ModelCatalog.WHISPER_TURBO_FILE: return R.string.guidance_turbo;
            case ModelCatalog.GIGAAM_V4_FILE: return R.string.guidance_russian_english;
            case ModelCatalog.GIGAAM_MULTILINGUAL_FILE: return R.string.guidance_gigaam_multilingual;
            case ModelCatalog.RUMBLE_2_FLASH_FILE: return R.string.guidance_rumble_2;
        }
        if (model.fileName.startsWith("cohere-transcribe-2.0")) return R.string.guidance_cohere_2;
        if (("Parakeet".equals(model.architecture) || "Nemotron".equals(model.architecture))
                && model.languages.size() == 25) {
            return R.string.guidance_parakeet;
        }
        if (ModelGuidance.translation(model) == ModelDescriptor.Capability.SUPPORTED) {
            return R.string.guidance_translation;
        }
        if (ModelGuidance.isEnglishOnly(model)) {
            return R.string.guidance_english;
        }
        return R.string.guidance_unknown;
    }

    static int familyIcon(String family) {
        switch (family) {
            case "Granite": return R.drawable.models_granite;
            case "Cohere":
            case "Parakeet": return R.drawable.ostt_globe;
            case "Whisper": return R.drawable.models_feather;
            case "Canary": return R.drawable.models_translate;
            case ModelCatalog.TINY_ASR: return R.drawable.models_audio;
            default: return R.drawable.ostt_layers;
        }
    }

    static int familyDescription(String family, boolean full) {
        switch (family) {
            case "Granite": return full ? R.string.models_granite_intro : R.string.models_granite_summary;
            case "Parakeet": return full ? R.string.models_parakeet_intro : R.string.models_parakeet_summary;
            case "Whisper": return full ? R.string.models_whisper_intro : R.string.models_whisper_summary;
            case "Canary": return full ? R.string.models_canary_intro : R.string.models_canary_summary;
            case "Cohere": return R.string.models_cohere_summary;
            case "GigaAM": return R.string.models_gigaam_summary;
            case "Nemotron": return R.string.models_nemotron_summary;
            case ModelCatalog.TINY_ASR: return R.string.guidance_language_pack;
            default: return R.string.models_family_specialist;
        }
    }
}
