package dev.notune.transcribe;

/** Shared copy for setup, model lists and comparison. */
final class ModelGuidanceText {
    private ModelGuidanceText() {}

    static int speed(ModelDescriptor model) {
        switch (ModelGuidance.speed(model)) {
            case X8: return R.string.guidance_speed_8;
            case X10: return R.string.guidance_speed_10;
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

    static int dictionaryDetail(ModelDescriptor model) {
        switch (ModelGuidance.preferredWords(model)) {
            case AUDIO_CHECK: return R.string.guidance_audio_detail;
            case TEXT_HINTS: return R.string.guidance_hints_detail;
            case WORD_BOOST: return R.string.guidance_boost_detail;
            case TEXT_ONLY: return R.string.guidance_text_detail;
            default: return R.string.guidance_unknown;
        }
    }

    static int subtitle(ModelDescriptor model) {
        switch (model.fileName) {
            case ModelCatalog.GRANITE_5_FILE: return R.string.guidance_granite_5;
            case ModelCatalog.GRANITE_4_1_2B_FILE: return R.string.guidance_granite_4;
            case ModelCatalog.CANARY_FLASH_FILE:
            case "canary-1b-v2-Q4_K_M.gguf": return R.string.guidance_choose_language;
            case "parakeet-primeline-Q4_K_M.gguf": return R.string.guidance_german;
            case ModelCatalog.WHISPER_TURBO_FILE: return R.string.guidance_turbo;
        }
        if ("Parakeet".equals(model.architecture) && model.languages.size() == 25) {
            return R.string.guidance_parakeet;
        }
        if (ModelGuidance.translation(model) == ModelDescriptor.Capability.SUPPORTED) {
            return R.string.guidance_translation;
        }
        if (model.languages.size() == 1 && model.languages.contains("en")) {
            return R.string.guidance_english;
        }
        return R.string.guidance_unknown;
    }
}
