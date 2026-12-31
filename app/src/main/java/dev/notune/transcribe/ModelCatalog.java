package dev.notune.transcribe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Offline catalog for exact model artifacts supported by transcribe.cpp 0.6.0 and TinyASR.
 */
public final class ModelCatalog {
    static final String PARAKEET_V2_FILE = "parakeet-tdt-0.6b-v2-Q4_K_M.gguf";
    static final String CANARY_FLASH_FILE = "canary-180m-flash-Q4_K_M.gguf";
    private static final long MIB = 1024L * 1024L;
    private static final String RUNTIME = "transcribe.cpp 0.6.0";
    static final String WHISPER_TURBO_FILE = "whisper-large-v3-turbo-Q4_K_M.gguf";
    static final String GRANITE_5_FILE = "granite-speech-5.0-470m-turboctc-Q8_0.gguf";
    static final String COHERE_2_NANO_FILE = "cohere-transcribe-2.0-nano-Q8_0.gguf";
    static final String GIGAAM_V4_FILE = "gigaam-v4-e2e-rnnt-Q8_0.gguf";
    static final String GIGAAM_MULTILINGUAL_FILE = "gigaam-multilingual-v2-e2e-rnnt-Q8_0.gguf";
    static final String NEMOTRON_UNIFIED_FILE = "nemotron-labs-unified-asr-0.6b-Q4_K_M.gguf";
    static final String RUMBLE_2_FLASH_FILE = "rumble-2-flash-Q8_0.gguf";
    /** Filename of the pinned Granite Speech 4.1 2B download. */
    static final String GRANITE_4_1_2B_FILE = "granite-speech-4.1-2b-Q4_K_M.gguf";
    /** Family of the small language packs, which the TinyASR engine runs. */
    static final String TINY_ASR = "TinyASR";
    private static final LinkedHashSet<String> PARAKEET_V3_LANGUAGES =
            new LinkedHashSet<>(Arrays.asList(
                    "bg", "hr", "cs", "da", "nl", "en", "et", "fi", "fr", "de",
                    "el", "hu", "it", "lv", "lt", "mt", "pl", "pt", "ro", "sk",
                    "sl", "es", "sv", "ru", "uk"));
    private static final LinkedHashSet<String> COHERE_2_LANGUAGES = new LinkedHashSet<>(
            Arrays.asList("en", "fr", "de", "it", "es", "pt", "el", "nl", "pl", "zh",
                    "ja", "ko", "vi", "ar"));
    private static final LinkedHashSet<String> GIGAAM_MULTILINGUAL_LANGUAGES = new LinkedHashSet<>(
            Arrays.asList("ru", "en", "kk", "ky", "uz", "be", "fr", "es", "ba", "ka",
                    "hy", "ro", "tk", "az", "tg", "de", "it", "nl", "pl", "pt", "tt"));
    private static final LinkedHashSet<String> RUMBLE_2_LANGUAGES = new LinkedHashSet<>(
            Arrays.asList("zh", "en", "yue", "ar", "de", "fr", "es", "pt", "id", "it",
                    "ko", "ru", "th", "vi", "ja", "tr", "hi", "ms", "nl", "sv",
                    "da", "fi", "pl", "cs", "fil", "fa", "el", "ro", "hu", "mk"));
    private static final LinkedHashSet<String> WHISPER_LANGUAGES = new LinkedHashSet<>(
            Arrays.asList("en", "zh", "de", "es", "ru", "ko", "fr", "ja", "pt", "tr",
                    "pl", "ca", "nl", "ar", "sv", "it", "id", "hi", "fi", "vi",
                    "he", "uk", "el", "ms", "cs", "ro", "da", "hu", "ta", "no",
                    "th", "ur", "hr", "bg", "lt", "la", "mi", "ml", "cy", "sk",
                    "te", "fa", "lv", "bn", "sr", "az", "sl", "kn", "et", "mk",
                    "br", "eu", "is", "hy", "ne", "mn", "bs", "kk", "sq", "sw",
                    "gl", "mr", "pa", "si", "km", "sn", "yo", "so", "af", "oc",
                    "ka", "be", "tg", "sd", "gu", "am", "yi", "lo", "uz", "fo",
                    "ht", "ps", "tk", "nn", "mt", "sa", "lb", "my", "bo", "tl",
                    "mg", "as", "tt", "haw", "ln", "ha", "ba", "jw", "su"));
    private static final LinkedHashSet<String> WHISPER_V3_FILES =
            new LinkedHashSet<>(Arrays.asList(
                    "whisper-large-v3-Q4_K_M.gguf",
                    WHISPER_TURBO_FILE));
    private static final LinkedHashSet<String> WHISPER_MULTILINGUAL_FILES =
            new LinkedHashSet<>(Arrays.asList(
                    "whisper-tiny-Q4_K_M.gguf", "whisper-base-Q4_K_M.gguf",
                    "whisper-small-Q4_K_M.gguf", "whisper-medium-Q4_K_M.gguf",
                    "whisper-large-Q4_K_M.gguf", "whisper-large-v2-Q4_K_M.gguf",
                    "whisper-large-v3-Q4_K_M.gguf",
                    WHISPER_TURBO_FILE));
    private static final LinkedHashSet<String> WHISPER_TRANSLATING_FILES =
            new LinkedHashSet<>(Arrays.asList(
                    "whisper-tiny-Q4_K_M.gguf", "whisper-base-Q4_K_M.gguf",
                    "whisper-small-Q4_K_M.gguf", "whisper-medium-Q4_K_M.gguf",
                    "whisper-large-Q4_K_M.gguf", "whisper-large-v2-Q4_K_M.gguf",
                    "whisper-large-v3-Q4_K_M.gguf"));
    private static final LinkedHashSet<String> WHISPER_ENGLISH_FILES =
            new LinkedHashSet<>(Arrays.asList(
                    "whisper-tiny.en-Q4_K_M.gguf", "whisper-base.en-Q4_K_M.gguf",
                    "whisper-small.en-Q4_K_M.gguf", "whisper-medium.en-Q4_K_M.gguf"));

    private static final ModelDescriptor PARAKEET = new ModelDescriptor(
            "parakeet-tdt-0.6b-v3-q4km", "Parakeet TDT 0.6B v3 · Q4", "Parakeet",
            RUNTIME, DefaultModelContract.FILE_NAME,
            DefaultModelContract.BYTE_SIZE, DefaultModelContract.SHA256,
            DefaultModelContract.DOWNLOAD_URL,
            "https://huggingface.co/handy-computer/parakeet-tdt-0.6b-v3-gguf",
            "CC-BY-4.0", "https://creativecommons.org/licenses/by/4.0/",
            Collections.singleton("arm64-v8a"), false, false,
            PARAKEET_V3_LANGUAGES,
            ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNKNOWN, ModelDescriptor.Capability.UNSUPPORTED,
            2L * 1024L * MIB, DefaultModelContract.BYTE_SIZE + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED,
            false, ModelDescriptor.Capability.UNSUPPORTED);

    private static final ModelDescriptor PARAKEET_Q8 = new ModelDescriptor(
            "parakeet-tdt-0.6b-v3-q8", "Parakeet v3 Q8", "Parakeet",
            RUNTIME, "parakeet-tdt-0.6b-v3-Q8_0.gguf",
            739508576L, "5859f77944efcd8eafa23a6350731960b2b55b2203df51f319665c807d802cc7",
            "https://huggingface.co/handy-computer/parakeet-tdt-0.6b-v3-gguf/resolve/"
                    + "d8d8c32cb2017c57e5307767343e97870f8a7f53/parakeet-tdt-0.6b-v3-Q8_0.gguf?download=true",
            "https://huggingface.co/handy-computer/parakeet-tdt-0.6b-v3-gguf",
            "CC-BY-4.0", "https://creativecommons.org/licenses/by/4.0/",
            Collections.singleton("arm64-v8a"), false, false,
            PARAKEET_V3_LANGUAGES,
            ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNKNOWN, ModelDescriptor.Capability.UNSUPPORTED,
            2L * 1024L * MIB, 739508576L + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED,
            false, ModelDescriptor.Capability.UNSUPPORTED);

    private static final ModelDescriptor PARAKEET_PRIMELINE = new ModelDescriptor(
            "parakeet-primeline-q4km", "Parakeet primeLine · Q4", "Parakeet",
            RUNTIME, "parakeet-primeline-Q4_K_M.gguf", 485425568L,
            "8b01f1893fa1db166d8b08375f8300c140fc7f110af7e9b68480a27b145dad7d",
            "https://huggingface.co/handy-computer/parakeet-primeline-gguf/resolve/"
                    + "7c63545b352e5d410ccc1ea1eb49aa751e65780b/"
                    + "parakeet-primeline-Q4_K_M.gguf?download=true",
            "https://huggingface.co/handy-computer/parakeet-primeline-gguf",
            "CC-BY-4.0", "https://creativecommons.org/licenses/by/4.0/",
            Collections.singleton("arm64-v8a"), false, false,
            PARAKEET_V3_LANGUAGES,
            ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNKNOWN, ModelDescriptor.Capability.UNSUPPORTED,
            2L * 1024L * MIB, 485425568L + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED,
            false, ModelDescriptor.Capability.UNSUPPORTED);

    /**
     * IBM Granite Speech 5.0 470M TurboCTC, multilingual release, as converted for
     * transcribe.cpp in a community repository (the transcribe.cpp model collection only
     * has the earlier English-only build). It transcribes each of its seven languages
     * without a language hint, so it ignores the single-language choice but still accepts
     * a "Languages I speak" list it covers. Q8 rather than Q4: on phones without i8mm the
     * Q4_K build measured slower.
     */
    private static final ModelDescriptor GRANITE_5 = new ModelDescriptor(
            "granite-speech-5-0-470m-turboctc-q8-0", "Granite Speech 5 · Q8", "Granite",
            RUNTIME, GRANITE_5_FILE, 505663136L,
            "fc34cbe71f979a6aeb8bea08bfac88d5c62c1736c0bc845827e37c90f28e336c",
            "https://huggingface.co/vladers/granite-speech-5.0-470m-turboctc-GGUF/resolve/"
                    + "88845afaa7beadca4b9ec545df0dd7332349ab88/" + GRANITE_5_FILE + "?download=true",
            "https://huggingface.co/vladers/granite-speech-5.0-470m-turboctc-GGUF",
            "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0",
            Collections.singleton("arm64-v8a"), false, false,
            new LinkedHashSet<>(Arrays.asList("en", "fr", "de", "es", "pt", "it", "ja")),
            ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            Math.max(1024L * MIB, 505663136L * 2L + 512L * MIB), 505663136L + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED,
            false, ModelDescriptor.Capability.UNKNOWN);

    /**
     * IBM Granite Speech 4.1 2B (Q4_K_M), a multilingual speech LLM. The pinned
     * GGUF uses the dictionary during text cleanup. It handles six languages in Auto mode.
     */
    private static final ModelDescriptor GRANITE_4_1_2B = new ModelDescriptor(
            "granite-speech-4-1-2b-q4-k-m-gguf", "Granite speech 4.1 2b · Q4", "Granite",
            RUNTIME, GRANITE_4_1_2B_FILE, 1602904800L,
            "3171de08a99315481f0eac1979cbc0684911631d59907b2fe1e189dbcdce135f",
            "https://huggingface.co/handy-computer/granite-speech-4.1-2b-gguf/resolve/"
                    + "8636dae5eebb011a3d9b56215944ed0925a0d035/" + GRANITE_4_1_2B_FILE + "?download=true",
            "https://huggingface.co/handy-computer/granite-speech-4.1-2b-gguf",
            "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0",
            Collections.singleton("arm64-v8a"), false, false,
            new LinkedHashSet<>(Arrays.asList("en", "fr", "de", "es", "pt", "ja")),
            ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.SUPPORTED,
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            Math.max(1024L * MIB, 1602904800L * 2L + 512L * MIB), 1602904800L + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED,
            false, ModelDescriptor.Capability.UNKNOWN);

    /**
     * Reson8 Rumble 2 Flash (Q8_0), 30-language Qwen3-ASR family model with
     * automatic language detection and forced language hints.
     */
    private static final ModelDescriptor RUMBLE_2_FLASH = new ModelDescriptor(
            "rumble-2-flash-q8-0", "Rumble 2 Flash · Q8", "Rumble",
            RUNTIME, RUMBLE_2_FLASH_FILE, 557328064L,
            "d809f8a914df163104f2ea20c08fa3fa0dc84d8ae578cf4372206fabe1a07c0c",
            "https://huggingface.co/TalkMate/rumble-2-flash-gguf/resolve/"
                    + "6a3c0435743af7d01bc2111a1698f4c73b194ab5/" + RUMBLE_2_FLASH_FILE + "?download=true",
            "https://huggingface.co/TalkMate/rumble-2-flash-gguf",
            "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0",
            Collections.singleton("arm64-v8a"), false, false,
            RUMBLE_2_LANGUAGES,
            ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            Math.max(1024L * MIB, 557328064L * 2L + 512L * MIB), 557328064L + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED,
            false, ModelDescriptor.Capability.SUPPORTED);

    /**
     * Picks which of the user's languages is being spoken (VoxLingua107 ECAPA-TDNN, 107
     * languages). Auxiliary: downloaded on request, kept out of the speech-model list.
     */
    private static final ModelDescriptor LANGUAGE_ID = new ModelDescriptor(
            "lang-id-voxlingua107-ecapa-q8", "Language detector · Q8",
            "ECAPA-TDNN", RUNTIME, "lang-id-voxlingua107-ecapa-Q8_0.gguf",
            26693632L, "063e6cb0af3d53085fc7d68356dfde5ecee2ffa7bc79855f7e4ff930081bfe3a",
            "https://huggingface.co/handy-computer/lang-id-voxlingua107-ecapa-gguf/resolve/"
                    + "e59f0f3847e77723b7d58447ef9456fa0c7e9436/"
                    + "lang-id-voxlingua107-ecapa-Q8_0.gguf?download=true",
            "https://huggingface.co/handy-computer/lang-id-voxlingua107-ecapa-gguf",
            "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0",
            Collections.singleton("arm64-v8a"), false, false,
            Collections.<String>emptySet(),
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            512L * MIB, 26693632L + 64L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED, true);

    /**
     * TinyASR's compact spoken-language identifier (tinylid, ~3.9 MB, Apache-2.0),
     * with candidate-set restriction and sister-language probability folding.
     * Auxiliary: downloaded on request for TinyASR language packs.
     */
    private static final ModelDescriptor TINY_LANGUAGE_ID = new ModelDescriptor(
            "tinyasr-tinylid", "TinyASR language detector",
            TINY_ASR, TINY_ASR, "tinylid.bin.gz",
            3877996L, "40237963d6012b31ac8a62a3efe887f0a1a1a07ed6dd99bf0b3e48b739029876",
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/"
                    + "0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239/models/tinylid.bin.gz?download=true",
            "https://huggingface.co/TelegramMessenger/TinyASR",
            "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0",
            Collections.singleton("arm64-v8a"), false, false,
            Collections.<String>emptySet(),
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            ModelDescriptor.Capability.UNSUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
            256L * MIB, 3877996L + 32L * MIB,
            ModelDescriptor.Provenance.EXACT_PINNED, true);

    private static final List<ModelDescriptor> DOWNLOADS;

    static {
        List<ModelDescriptor> models = new ArrayList<>();
        models.add(PARAKEET);
        models.add(PARAKEET_Q8);
        models.add(PARAKEET_PRIMELINE);
        // One mobile-oriented quantization for every model variant in the
        // pinned runtime's model documentation. Larger variants remain visible
        // with their exact size instead of being silently hidden.
        add(models, "Parakeet", "parakeet-ultra-gguf", "a1539be1b849ea7463b88343e5277b373d0c4ea9", "parakeet-ultra-Q4_K_M.gguf", 486280096L, "c69b7a5f9071a7afd8a1818ef7ae542c386c4b01ed0cac380c19a99947646bf9");
        add(models, "Canary", "canary-180m-flash-gguf", "456e6049062ecf06f1a0f4607f2ee3dc80ebbf8a", CANARY_FLASH_FILE, 139223744L, "c8ae5758d7d4dc59c48d816474a33544e362ca52c635f96ee0b4b95e1b48f90c");
        add(models, "Canary", "canary-1b-flash-gguf", "ea436b4968b6a4e5b34fbe9a51a961388f1bda71", "canary-1b-flash-Q4_K_M.gguf", 677141280L, "2521a615a2b04ab11900d894e1f5c5a70405d85aa74be0806b569b9cc311a707");
        add(models, "Canary", "canary-1b-gguf", "a44e9c7596fe5e37040bbad8c54fba47f14c992f", "canary-1b-Q4_K_M.gguf", 729686848L, "ded40db7f9d25e992bf35a0c3c3743e1a7c85d0c30bdbbabd46bca932a47353d");
        add(models, "Canary", "canary-1b-v2-gguf", "692af661b140183b60e44f55ad03c59e1e77d078", "canary-1b-v2-Q4_K_M.gguf", 735476448L, "49e0a67e219bec95a254c2348460b6350e75a7ac6f93a131e48244b4c7cb53b9");
        add(models, "Canary", "canary-qwen-2.5b-gguf", "a4480da236b7d99d7a12186868de021ef4ff5ced", "canary-qwen-2.5b-Q4_K_M.gguf", 1737575808L, "db5162229d6fa22597d06a613bd9b543eddb3ee02e6afc5e759120fde02bebf7");
        add(models, "Cohere", "cohere-transcribe-03-2026-gguf", "7353b6040bdc1be9e5a3823d99d5fe12afe88264", "cohere-transcribe-03-2026-Q4_K_M.gguf", 1558162944L, "0ea56826d8bd5d74b7143a4a04e022dc1bb75452cfae49d98b6acb0c1d16a1fb");
        add(models, "Cohere", "cohere-transcribe-2.0-nano-gguf", "e964315c3683c5c767418452ccce0819f455ac11", COHERE_2_NANO_FILE, 527797280L, "2afb16bce03e75f2c25aefc3dbc0eaba8734a98a6ddb3bba50147d6b6fcbcd89");
        add(models, "Cohere", "cohere-transcribe-2.0-nano-gguf", "e964315c3683c5c767418452ccce0819f455ac11", "cohere-transcribe-2.0-nano-Q4_K_M.gguf", 334728224L, "96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81");
        add(models, "Cohere", "cohere-transcribe-2.0-gguf", "c5ee570b152bafdede71a08da15a10526d889209", "cohere-transcribe-2.0-Q4_K_M.gguf", 1404711296L, "27ce7f9d9a69bf00353e8d69a17a4a79f070fad993a3e836ab76514589da8890");
        add(models, "Fun-ASR", "Fun-ASR-MLT-Nano-2512-gguf", "5db7c5bcebbc70d6c372e825399c3019f6089af7", "Fun-ASR-MLT-Nano-2512-Q4_K_M.gguf", 556975168L, "9232584a27a7dcbcaf13640de8f9c2e7375178ea11e587f90a5328ecf06d58a1");
        add(models, "Fun-ASR", "Fun-ASR-Nano-2512-gguf", "b0637e253b8805ce23e7e815a6673bed7ed6914b", "Fun-ASR-Nano-2512-Q4_K_M.gguf", 556974848L, "444885fb7a16211a721e265dfe08c31b31e81fb9e2c4f21ab1079210cd038408");
        add(models, "GigaAM", "gigaam-v3-ctc-gguf", "53ac479633748119e11b049cf28bc801f0440f10", "gigaam-v3-ctc-Q4_K_M.gguf", 182150080L, "16b329fed3eaa197f2191506ac3cad72f46502297ed6a0f915c79d2ac08c404e");
        add(models, "GigaAM", "gigaam-v3-e2e-ctc-gguf", "59717de63d50dd9dd93b3249da6ad3f2f1c4ad6b", "gigaam-v3-e2e-ctc-Q4_K_M.gguf", 182497888L, "35581e11e048eef785657cff07e5fced794bba6d9c75143257f6452c8aeea655");
        add(models, "GigaAM", "gigaam-v3-e2e-rnnt-gguf", "3efd5b39882ceadca5570a8fb9fa1a2c801d6d6d", "gigaam-v3-e2e-rnnt-Q4_K_M.gguf", 183948704L, "7d69952fb431a8d7800ed9910dc61fea37d8406bfe96d10bf24c8bd4b7c68623");
        add(models, "GigaAM", "gigaam-v3-rnnt-gguf", "93cba3cdf21d66ca7a746718c849419c2946d6bb", "gigaam-v3-rnnt-Q4_K_M.gguf", 183246752L, "33b09558330ccfdc5c156e6d6b57c89759a0ac3b653bcdfcd5f1e13f20fc1e76");
        add(models, "GigaAM", "gigaam-v4-e2e-rnnt-gguf", "442d9ac7b0e71f6db48ad8021600a51bf48509c8", GIGAAM_V4_FILE, 255076352L, "debd6179b9948beba5c60c0944285e577f732610dd50dee1233884e4b46e3e29");
        add(models, "GigaAM", "gigaam-multilingual-v2-e2e-rnnt-gguf", "900498822f139362454a97a487a9e9778ca57b01", GIGAAM_MULTILINGUAL_FILE, 827548800L, "7918692c4479aef98a73df426df7d0487919676880f5ce667d8c484413cfaf03");
        models.add(GRANITE_5);
        add(models, "Granite", "granite-4.0-1b-speech-gguf", "9f243e662e448e8bcc64c3b1195413e106002334", "granite-4.0-1b-speech-Q4_K_M.gguf", 1602904800L, "eacd9bc06063a3fdb6bf904a2a82c2646d504922c6e4e5eb1988d61e780884d1");
        models.add(GRANITE_4_1_2B);
        add(models, "Granite", "granite-speech-4.1-2b-nar-gguf", "97fd42ae95532f13f119f78e048f46b5f5f1eee3", "granite-speech-4.1-2b-nar-Q4_K_M.gguf", 1560008832L, "68537a51d4d6d5a6be6e50f735a08af16646afba70fe8ab80dfe60ba7623325f");
        add(models, "Granite", "granite-speech-4.1-2b-plus-gguf", "fc98d5c650f77eaa6210f0d70aac73c3c567f38c", "granite-speech-4.1-2b-plus-Q4_K_M.gguf", 1489663424L, "5d52b6bb9bc2b504120448b4da61aeb383da3c1bcfe88b22c6ed667f2520206f");
        add(models, "MedASR", "medasr-gguf", "f17cb2ed8e1fe7943a3108b2fa43b289893b4427", "medasr-Q4_K_M.gguf", 83082432L, "b23b52db7e1e17a5a21c24f3b78add04e1055bbe026b7c7196324c34ab6f3e2f");
        add(models, "Moonshine", "moonshine-base-gguf", "124f8cf8d3c1c56ad0f6ebc44aaafc0622e62d97", "moonshine-base-Q8_0.gguf", 77476480L, "7f0027dfd857d310b63a85ef57cadf183da712cc374f85a648f8bc18aaa2efc8");
        add(models, "Moonshine", "moonshine-streaming-medium-gguf", "56302cde2ae162d1357a833d91775bcd06e91e1b", "moonshine-streaming-medium-Q8_0.gguf", 295793568L, "f7c9564249b508f6012927ec4f9e536087da53a7047f858ca9975bea5f75299e");
        add(models, "Moonshine", "moonshine-streaming-small-gguf", "e53f28b0cb90308390c852068b950a1aadd238b0", "moonshine-streaming-small-Q8_0.gguf", 198506848L, "d03670f69629b649085d0f44a63d97668b4119117cc9611a4e4ad94341713dfc");
        add(models, "Moonshine", "moonshine-streaming-tiny-gguf", "4125c28c22a76494162094ab3566387cd92fb2f5", "moonshine-streaming-tiny-Q8_0.gguf", 50462816L, "930e4622ad3a24158b91406c30c977fa6a26b34cb32d6ac3e57cfb23383a869e");
        add(models, "Moonshine", "moonshine-tiny-gguf", "c71a93b8f1cb2b7f7336f31bb54bc96960c16f41", "moonshine-tiny-Q8_0.gguf", 35466912L, "2fd348d7b38f97d309cc3ec6848f3f57f537b80244950f07d2637e463f95a3a1");
        add(models, "Nemotron", "nemotron-3.5-asr-streaming-0.6b-gguf", "53ce288f69326b415aeef030cfcb02a08a8096dd", "nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf", 495831520L, "41c99fa5fb6f3d35f68e79adc3e755eca2232a8d921178bd647b71194792b8fd");
        add(models, "Nemotron", "nemotron-speech-streaming-en-0.6b-gguf", "7df420cc3fb915a3b334560dac712af44fc41ef5", "nemotron-speech-streaming-en-0.6b-Q4_K_M.gguf", 475436032L, "dc959ca31499b114e395c44eb4f0778968f20e5cfb03305a08a39925b2da8e1e");
        add(models, "Nemotron", "nemotron-labs-unified-asr-0.6b-gguf", "b4e9896606dea32ab54d35ad8751e54864fb1af2", NEMOTRON_UNIFIED_FILE, 485229440L, "60135c7fea8cfcce6df60da3edfc2de7cd372238b6dc32f8308d1e1b78eb3e21");
        add(models, "Parakeet", "parakeet-ctc-0.6b-gguf", "437fa3bded0ca9bb67cae801964396c913256c16", "parakeet-ctc-0.6b-Q4_K_M.gguf", 469302464L, "2a0dc545d06184b30cd3441a38811f09867a1d6b7b89f008f16bd75c1030ccdb");
        add(models, "Parakeet", "parakeet-ctc-1.1b-gguf", "93c267c7c5c97dddc7ce98648b086422419e948b", "parakeet-ctc-1.1b-Q4_K_M.gguf", 818156576L, "9e4c104086067ee3afefbf7d41929024261682926cf0a57cc5a1f557fc5b69e5");
        add(models, "Parakeet", "parakeet-rnnt-0.6b-gguf", "3373d1aeee5a5257c94c2fa6c4b12302ce7be2aa", "parakeet-rnnt-0.6b-Q4_K_M.gguf", 476390816L, "70b32229e2b576a3be66176ebc484476f3d715d911c11a4e17167790ce378cf7");
        add(models, "Parakeet", "parakeet-rnnt-1.1b-gguf", "ed23dc01082573cc3d220a4bf12f31797f55eaf6", "parakeet-rnnt-1.1b-Q4_K_M.gguf", 825244928L, "9e8636f491867751ca5b5c18ca91adf52014b1ae406b46516a9a8680ba1049a1");
        add(models, "Parakeet", "parakeet-tdt-0.6b-v2-gguf", "58239cf6d0ecb0af921e7936c1e5e0a8dba91dbb", PARAKEET_V2_FILE, 475491840L, "4853f9653f641d376e6f7de65d73c7a34a73677704a606727bf51acc83f999f3");
        add(models, "Parakeet", "parakeet-tdt-1.1b-gguf", "bc3855fb729e7d925e1e19c99f7b4f0fe195fb44", "parakeet-tdt-1.1b-Q4_K_M.gguf", 825248416L, "38e85773763afe7b79c8538fbd091367b4644123358ea209eeb665879e3fcb13");
        add(models, "Parakeet", "parakeet-tdt_ctc-1.1b-gguf", "3c3c2d921217597c4b3027e4012b524bad9c8bdc", "parakeet-tdt_ctc-1.1b-Q4_K_M.gguf", 825248000L, "5c27d9289e23019c459b1cef87baa5b672343733ccd3762796e68aec447169cd");
        add(models, "Parakeet", "parakeet-tdt_ctc-110m-gguf", "1c3f0d5378fdd358905cc410a93ed9e64f52d170", "parakeet-tdt_ctc-110m-Q4_K_M.gguf", 89989600L, "486414fd90185a8c8a4ced7c123cfb133ff4f7958426c6b8bd9049946b56b448");
        add(models, "Parakeet", "parakeet-unified-en-0.6b-gguf", "843b1b175ace04f5a89d379c79e2518c0d065b25", "parakeet-unified-en-0.6b-Q4_K_M.gguf", 477274496L, "a8bf3de2b393bd14ead5a858c3748d5e3b07a20fdeabdd3b498fba4f463fa929");
        add(models, "Qwen3-ASR", "Qwen3-ASR-0.6B-gguf", "7e7c69a577fa2725dfedbe34b5e999336e30a19b", "Qwen3-ASR-0.6B-Q4_K_M.gguf", 589560480L, "5b58f32a58ffa2c8783e0b0963485623e286e6272d953dfc9e28bc3447dee0c0");
        add(models, "Qwen3-ASR", "Qwen3-ASR-1.7B-gguf", "0e0a596e3959c3f3f2ab7d443a5b6f0f4a4bba6f", "Qwen3-ASR-1.7B-Q4_K_M.gguf", 1319830496L, "b7afe3674f653fa84f712ed2440353c6e7cf7f93697fef76b05a26538b24844e");
        models.add(RUMBLE_2_FLASH);
        add(models, "SenseVoice", "SenseVoiceSmall-gguf", "ff8f085a8fa2e5ccae0e849ef19ebc6dc18e608b", "SenseVoiceSmall-Q4_K_M.gguf", 145738304L, "9d775303e6b4e793d049ef226214c400b2b1746c734ed017146a1a085b13d02b");
        add(models, "Voxtral", "Voxtral-Mini-3B-2507-gguf", "3d4e8e74a2ada47b400b2957575b2a9c058efe80", "Voxtral-Mini-3B-2507-Q4_K_M.gguf", 2984721056L, "3a6717aa8f8989108d260cbd237584289eec43cc987e10133c33643515936205");
        add(models, "Voxtral", "Voxtral-Mini-4B-Realtime-2602-gguf", "7fd3d424fc558edca2c53808578b0541ef52a81a", "Voxtral-Mini-4B-Realtime-2602-Q4_K_M.gguf", 2830493984L, "39dc1f65539373a406edea7490505822d77c12edff521744678717eef4da4723");
        add(models, "Voxtral", "Voxtral-Small-24B-2507-gguf", "a90f97f24e3d4252647d79f6046ef19d04ad1c5d", "Voxtral-Small-24B-2507-Q4_K_M.gguf", 14302261728L, "0da1b866c0eb2ce805678c18a7fb1e413320e4ad3ccbef7160707b65bae937a3");
        add(models, "Whisper", "whisper-tiny-gguf", "1bd61cda36bbd22c88fc5a33842498a6e1d30f45", "whisper-tiny-Q4_K_M.gguf", 43621792L, "86e1100470df173fa9079f941e33e4d52d11c03923407dd1ec51fd1937d8e609");
        add(models, "Whisper", "whisper-tiny.en-gguf", "9dd46e00ef0577e354e658c07b3ac5580e9cd211", "whisper-tiny.en-Q4_K_M.gguf", 43545248L, "3bfa6200aa12a21409445401f7871b5c733546dc45a29eb4871fcb3c7954e08b");
        add(models, "Whisper", "whisper-base-gguf", "42fcd2077de47c36d779309e0e91b76ec620f56d", "whisper-base-Q4_K_M.gguf", 58870848L, "78bc9a8cb7e16a3354b262a4c71c0ed4892f6a66b681068f474dfada0729c0ae");
        add(models, "Whisper", "whisper-base.en-gguf", "0dd374130837de419035c77d76440aad61ca135c", "whisper-base.en-Q4_K_M.gguf", 58794272L, "fd19959ff81f96c2b66f26fad97aada090ed6b3af681cf5b569bef3d7a073da5");
        add(models, "Whisper", "whisper-small-gguf", "4afdc7942ecf1997f359deae48a63506b062eac4", "whisper-small-Q4_K_M.gguf", 171630656L, "b204d2005a3e5d4fe6153bd61e5e8b32e757ff7b017ac8f61c6f051c2f80e939");
        add(models, "Whisper", "whisper-small.en-gguf", "ab86448a84fcc15a96a9a2216d93a8dac8427da3", "whisper-small.en-Q4_K_M.gguf", 171553856L, "7bf9ebce1e6332b3d18d4c27032e3097148fc124befed3e70022e0d70539a365");
        add(models, "Whisper", "whisper-medium-gguf", "60cfb00405a9a5bb85ee347ef93b68df7a311dc5", "whisper-medium-Q4_K_M.gguf", 504102848L, "6c9cad9c41d1fa0fcc624898f7ee3485b66127627878081a5655c6f6f3ce20ab");
        add(models, "Whisper", "whisper-medium.en-gguf", "e6370f41cfa6d73e2a89969f4f5055f8c7e4dbb6", "whisper-medium.en-Q4_K_M.gguf", 504025856L, "8a0eb0bb20019af88fc0ccda06d97dc949a6a0cdf35d3f2c316b967e76cd4077");
        add(models, "Whisper", "whisper-large-gguf", "3fd31d8c72ee5fd06ecc6b4a74f85a951c106173", "whisper-large-Q4_K_M.gguf", 996526048L, "7d7693afc06096de46f2a41309ac479909e131824e78dae4e205f35463aaec09");
        add(models, "Whisper", "whisper-large-v2-gguf", "86dd8fbcd7324624f86d826e7fc241f4922ee987", "whisper-large-v2-Q4_K_M.gguf", 996526080L, "76aa37b205abc1fb7a9e7aaf0655b8747995b81e6bb72c18f4b1acf59e222f79");
        add(models, "Whisper", "whisper-large-v3-gguf", "274ad1d1cf680b7ee53cc70f78461394cd3a344b", "whisper-large-v3-Q4_K_M.gguf", 997303008L, "6fe933811cec4cd3159debc46520ecd3aac6c7e322ece2ac61fcfdab184e1fe0");
        add(models, "Whisper", "whisper-large-v3-turbo-gguf", "ceea6c8a94a21ab85be244d311e874a39344dbf5", WHISPER_TURBO_FILE, 536069728L, "ecfe9b6beb4ab18fef49187cc968cc74b5168b94629c8830e2ca6b794c6e25ed");
        addPack(models, "en-es-it-pt.tzf.gz", 32201841L, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20", "en", "es", "it", "pt");
        addPack(models, "en-ru-uk.tzf.gz", 33400935L, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53", "en", "ru", "uk");
        addPack(models, "fr-de.tzf.gz", 32274593L, "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226", "fr", "de");
        addPack(models, "nl-sv-no-da-is-af.tzf.gz", 38278216L, "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234", "nl", "sv", "no", "da", "is", "af");
        addPack(models, "fa.tzf.gz", 35815690L, "88dce8f9af55e337f325834222808017fe5764a35e5a8ac52375b4779808e71f", "fa");
        addPack(models, "he.tzf.gz", 37799563L, "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365", "he");
        addPack(models, "tr-az.tzf.gz", 31313496L, "8c24de3262e4615cb0734a32be7ebf9e48eaddf60d9a9bfd4f95d16bb0691a78", "tr", "az");
        addPack(models, "hi-mr-ur.tzf.gz", 31845582L, "e3e961db0dfb0fc7508b70015280a1e7aae97d5a458840ca08b7d475e59a94ed", "hi", "mr", "ur");
        addPack(models, "ta-te-kn-ml.tzf.gz", 38749394L, "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853", "ta", "te", "kn", "ml");
        addPack(models, "gu-bn-pa-si-or-as.tzf.gz", 38290793L, "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d", "gu", "bn", "pa", "si", "or", "as");
        addPack(models, "el.tzf.gz", 35845004L, "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361", "el");
        addPack(models, "bg-sr-hr-bs-sl-mk.tzf.gz", 36792910L, "5a0818f88129b4ca15a6e5684901329a056661d9b8b8025d69ac8bb242d9d189", "bg", "sr", "hr", "bs", "sl", "mk");
        addPack(models, "pl-cs-sk.tzf.gz", 31813763L, "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd", "pl", "cs", "sk");
        addPack(models, "hu-fi-et.tzf.gz", 37774766L, "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353", "hu", "fi", "et");
        addPack(models, "lt-lv.tzf.gz", 36807639L, "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991", "lt", "lv");
        addPack(models, "ro-sq.tzf.gz", 36809390L, "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91", "ro", "sq");
        DOWNLOADS = Collections.unmodifiableList(models);
    }

    private ModelCatalog() {}

    public static ModelDescriptor verifiedDefault() { return PARAKEET; }

    public static ModelDescriptor languageId() { return LANGUAGE_ID; }

    public static ModelDescriptor tinyLanguageId() { return TINY_LANGUAGE_ID; }

    /** Returns a specialized balanced model only when one matches the locale. */
    static ModelDescriptor localePreferredBalanced(String languageTag) {
        String language = Locale.forLanguageTag(languageTag == null ? "" : languageTag)
                .getLanguage();
        switch (language) {
            case "de": return PARAKEET_PRIMELINE;
            // Word error rate at least 5 points below the general suggestion on the same clips:
            // Whisper Small for Persian, Hebrew, Hindi and Serbian, Parakeet for the others.
            case "fa": return findByFileName("fa.tzf.gz");
            case "he":
            case "iw": return findByFileName("he.tzf.gz");
            case "hi": return findByFileName("hi-mr-ur.tzf.gz");
            case "sr":
            case "sl": return findByFileName("bg-sr-hr-bs-sl-mk.tzf.gz");
            case "el": return findByFileName("el.tzf.gz");
            case "lt":
            case "lv": return findByFileName("lt-lv.tzf.gz");
            default: return null;
        }
    }

    /** Specialized locale variants should not become generic family highlights. */
    static boolean isGeneralFamilyChoice(ModelDescriptor model) {
        return model != null && model != PARAKEET_PRIMELINE;
    }

    public static List<ModelDescriptor> verifiedDownloads() { return DOWNLOADS; }

    /** Curated picker; keep full metadata lookup for existing and manual imports. */
    public static List<ModelDescriptor> curatedDownloads() {
        java.util.Set<String> choices = new LinkedHashSet<>(Arrays.asList(
                DefaultModelContract.FILE_NAME, PARAKEET_V2_FILE, "parakeet-tdt-0.6b-v3-Q8_0.gguf",
                "parakeet-primeline-Q4_K_M.gguf", "parakeet-ultra-Q4_K_M.gguf",
                CANARY_FLASH_FILE, "canary-1b-v2-Q4_K_M.gguf", GRANITE_5_FILE, GRANITE_4_1_2B_FILE,
                "whisper-tiny.en-Q4_K_M.gguf",
                "whisper-tiny-Q4_K_M.gguf", "whisper-base-Q4_K_M.gguf",
                "whisper-small-Q4_K_M.gguf", "whisper-medium-Q4_K_M.gguf",
                WHISPER_TURBO_FILE, "whisper-large-v3-Q4_K_M.gguf",
                COHERE_2_NANO_FILE, GIGAAM_V4_FILE, GIGAAM_MULTILINGUAL_FILE, NEMOTRON_UNIFIED_FILE,
                RUMBLE_2_FLASH_FILE));
        List<ModelDescriptor> result = new ArrayList<>();
        for (ModelDescriptor model : DOWNLOADS) {
            if (choices.contains(model.fileName) || ModelGuidance.isLanguagePack(model)) result.add(model);
        }
        return Collections.unmodifiableList(result);
    }


    public static ModelDescriptor findByFileName(String fileName) {
        if (fileName == null) return null;
        for (ModelDescriptor model : DOWNLOADS) {
            if (fileName.equals(model.fileName)) return model;
        }
        return null;
    }

    public static ModelDescriptor findById(String id) {
        if (id == null) return null;
        for (ModelDescriptor model : DOWNLOADS) {
            if (id.equals(model.id)) return model;
        }
        return null;
    }

    private static void add(List<ModelDescriptor> models, String family, String repository, String revision,
                            String fileName, long bytes, String sha256) {
        models.add(pinned(family, repository, revision, fileName, bytes, sha256));
    }

    /**
     * One gzipped TinyASR pack, installed as published. It covers only its own languages and
     * writes in the one it is told, so a pack with several needs a choice or the detector.
     */
    private static void addPack(List<ModelDescriptor> models, String fileName, long bytes, String sha256,
                                String... languages) {
        String codes = fileName.substring(0, fileName.length() - ModelInstaller.PACK_EXTENSION.length());
        String source = "https://huggingface.co/TelegramMessenger/TinyASR";
        ModelDescriptor.Capability unsupported = ModelDescriptor.Capability.UNSUPPORTED;
        models.add(new ModelDescriptor(
                "tinyasr-" + codes, TINY_ASR + " " + codes, TINY_ASR, TINY_ASR, fileName, bytes, sha256,
                source + "/resolve/0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239/models/" + fileName + "?download=true",
                source, "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0",
                Collections.singleton("arm64-v8a"), false, false,
                new LinkedHashSet<>(Arrays.asList(languages)), unsupported, unsupported, unsupported, unsupported,
                1024L * MIB, bytes + 64L * MIB, ModelDescriptor.Provenance.EXACT_PINNED, false,
                ModelDescriptor.Capability.SUPPORTED));
    }

    private static ModelDescriptor pinned(String family, String repository, String revision, String fileName,
                                          long bytes, String sha256) {
        String base = fileName.substring(0, fileName.length() - ".gguf".length())
                .replace("-Q4_K_M", " · Q4").replace("-Q5_K_M", " · Q5")
                .replace("-Q8_0", " · Q8").replace('_', ' ').replace('-', ' ');
        String display = base.substring(0, 1).toUpperCase(Locale.ROOT) + base.substring(1);
        String id = fileName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-|-$)", "");
        String source = "https://huggingface.co/handy-computer/" + repository;
        LinkedHashSet<String> languages = new LinkedHashSet<>();
        ModelDescriptor.Capability detection = ModelDescriptor.Capability.UNKNOWN;
        ModelDescriptor.Capability translation = ModelDescriptor.Capability.UNKNOWN;
        ModelDescriptor.Capability streaming = ModelDescriptor.Capability.UNKNOWN;
        String licenseId = "See source";
        String licenseUrl = source;
        ModelDescriptor.Capability prompt = "Whisper".equals(family)
                ? ModelDescriptor.Capability.SUPPORTED
                : ModelDescriptor.Capability.UNSUPPORTED;
        if (WHISPER_MULTILINGUAL_FILES.contains(fileName)) {
            languages.addAll(WHISPER_LANGUAGES);
            if (WHISPER_V3_FILES.contains(fileName)) languages.add("yue");
            detection = ModelDescriptor.Capability.SUPPORTED;
            translation = WHISPER_TRANSLATING_FILES.contains(fileName)
                    ? ModelDescriptor.Capability.SUPPORTED
                    : ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
        } else if (WHISPER_ENGLISH_FILES.contains(fileName) || PARAKEET_V2_FILE.equals(fileName)) {
            languages.add("en");
            detection = ModelDescriptor.Capability.UNSUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
        } else if ("parakeet-unified-en-0.6b-Q4_K_M.gguf".equals(fileName)) {
            languages.add("en");
            streaming = ModelDescriptor.Capability.SUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
        } else if ("parakeet-ultra-Q4_K_M.gguf".equals(fileName)) {
            languages.addAll(PARAKEET_V3_LANGUAGES);
            detection = ModelDescriptor.Capability.SUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
        } else if (CANARY_FLASH_FILE.equals(fileName)) {
            languages.addAll(Arrays.asList("en", "de", "es", "fr"));
            detection = ModelDescriptor.Capability.UNSUPPORTED;
            // This exact Flash GGUF declares stt.capability.translate and lists
            // de>en, es>en and fr>en in stt.translation.pairs. Other Canary files
            // may override the runtime's family default.
            translation = ModelDescriptor.Capability.SUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
        } else if ("canary-1b-v2-Q4_K_M.gguf".equals(fileName)) {
            // Same 25 European languages as Parakeet v3 (read from the GGUF's own language
            // list). It has no language detection: the language must be chosen, and without a
            // choice it transcribes English.
            languages.addAll(PARAKEET_V3_LANGUAGES);
            detection = ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
        } else if ("Moonshine".equals(family)) {
            languages.add("en");
            streaming = fileName.contains("streaming")
                    ? ModelDescriptor.Capability.SUPPORTED
                    : ModelDescriptor.Capability.UNSUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
        } else if (fileName.startsWith("cohere-transcribe-2.0")) {
            // Without a hint it runs in auto mode but does not report the language.
            languages.addAll(COHERE_2_LANGUAGES);
            detection = ModelDescriptor.Capability.SUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
            licenseId = "Apache-2.0";
            licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0";
        } else if (GIGAAM_V4_FILE.equals(fileName)) {
            // Russian and English without language conditioning: a hint is accepted and ignored.
            languages.addAll(Arrays.asList("ru", "en"));
            detection = ModelDescriptor.Capability.SUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
            licenseId = "MIT";
            licenseUrl = "https://opensource.org/license/mit";
        } else if (GIGAAM_MULTILINGUAL_FILE.equals(fileName)) {
            // Conditioned on a language embedding; the hint is optional.
            languages.addAll(GIGAAM_MULTILINGUAL_LANGUAGES);
            detection = ModelDescriptor.Capability.SUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.UNSUPPORTED;
            licenseId = "MIT";
            licenseUrl = "https://opensource.org/license/mit";
        } else if (NEMOTRON_UNIFIED_FILE.equals(fileName)) {
            // Parakeet v3's 25 languages with a language prompt; no hint selects its auto prompt.
            languages.addAll(PARAKEET_V3_LANGUAGES);
            detection = ModelDescriptor.Capability.SUPPORTED;
            translation = ModelDescriptor.Capability.UNSUPPORTED;
            streaming = ModelDescriptor.Capability.SUPPORTED;
            licenseId = "OpenMDW-1.1";
            licenseUrl = "https://github.com/OpenMDW/OpenMDW/blob/main/1.1/LICENSE.OpenMDW-1.1";
        } else if ("GigaAM".equals(family)) {
            languages.add("ru");
            translation = ModelDescriptor.Capability.UNSUPPORTED;
        } else if ("MedASR".equals(family)) {
            languages.add("en");
            translation = ModelDescriptor.Capability.UNSUPPORTED;
        }
        // Models whose weights act on a chosen language. Parakeet v3 (no prompt table in its
        // GGUF) is marked UNSUPPORTED where it is declared; everything else stays UNKNOWN.
        ModelDescriptor.Capability languageChoice =
                WHISPER_MULTILINGUAL_FILES.contains(fileName)
                        || ("Canary".equals(family) && !fileName.contains("qwen"))
                        || fileName.startsWith("nemotron-3.5")
                        || fileName.startsWith("cohere-transcribe-2.0")
                        || GIGAAM_MULTILINGUAL_FILE.equals(fileName)
                        || NEMOTRON_UNIFIED_FILE.equals(fileName)
                ? ModelDescriptor.Capability.SUPPORTED
                : (languages.size() == 1 || "parakeet-ultra-Q4_K_M.gguf".equals(fileName))
                ? ModelDescriptor.Capability.UNSUPPORTED
                : ModelDescriptor.Capability.UNKNOWN;
        return new ModelDescriptor(
                id, display, family, RUNTIME, fileName, bytes, sha256,
                source + "/resolve/" + revision + "/" + fileName + "?download=true", source,
                licenseId, licenseUrl, Collections.singleton("arm64-v8a"), false, false,
                languages, detection, translation, streaming,
                prompt,
                Math.max(1024L * MIB, bytes * 2L + 512L * MIB), bytes + 64L * MIB,
                ModelDescriptor.Provenance.EXACT_PINNED, false, languageChoice);
    }
}
