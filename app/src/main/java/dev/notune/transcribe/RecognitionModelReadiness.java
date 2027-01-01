package dev.notune.transcribe;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;

/** Evaluates the active model for one Android recognition request, without loading it. */
final class RecognitionModelReadiness {
    enum State { READY, PENDING, SETUP_REQUIRED, COMMITTED_FILE_MISSING, UNSUPPORTED, UNKNOWN, INVALID }

    static final String DEFAULT_LANGUAGE = "und";

    @FunctionalInterface
    interface TinyAsrRoutes {
        String[] read() throws IOException;
    }

    final State state;
    final String languageTag;
    final File modelFile;

    private RecognitionModelReadiness(State state, String languageTag, File modelFile) {
        this.state = state;
        this.languageTag = languageTag;
        this.modelFile = modelFile;
    }

    static RecognitionModelReadiness evaluateRequest(File filesDir, boolean bundled,
            ModelDescriptor transfer, String requested, boolean requireLanguage, TinyAsrRoutes activeRoutes)
            throws IOException {
        boolean providerLanguage = requested == null || DEFAULT_LANGUAGE.equalsIgnoreCase(requested.trim());
        String tag = providerLanguage ? null : normalize(requested);
        if (requireLanguage && !providerLanguage && tag == null) return result(State.INVALID, null);
        String requiredTag = requireLanguage ? tag : null;
        String[] exact = activeRoutes.read();
        if (exact != null) {
            if (exact.length == 0) return result(State.COMMITTED_FILE_MISSING, requiredTag);
            List<ModelDescriptor> packs = exactPacks(exact);
            ModelDescriptor primary = packs.get(0);
            File file = new File(new File(filesDir, "models"), primary.fileName);
            if (!hasModelHeader(file)) return result(State.SETUP_REQUIRED, requiredTag);
            return withModel(filesDir, file, primary, tag, requiredTag, transfer, packs, exact[exact.length - 1]);
        }
        File selected = SpeechModelInventory.selectedModel(filesDir);
        if (selected != null) {
            ModelDescriptor model = ModelCatalog.findByFileName(selected.getName());
            if (!hasModelHeader(selected)) {
                if (!bundled && !SpeechModelInventory.hasRetainedBuiltInModel(filesDir)) {
                    return withoutModel(requiredTag, transfer);
                }
            } else if (VerifiedModelProvenance.isVerified(filesDir, selected, model)) {
                return withModel(filesDir, selected, model, tag, requiredTag, transfer, null, null);
            } else {
                // A user import can use a catalog filename. Its capabilities are still unknown.
                return result(State.UNKNOWN, requiredTag);
            }
        }
        File retained = new File(new File(filesDir, "builtin-model"), DefaultModelContract.FILE_NAME);
        if (bundled || (SpeechModelInventory.hasRetainedBuiltInModel(filesDir)
                && hasGgufHeader(retained))) {
            return withModel(filesDir, retained, ModelCatalog.verifiedDefault(), tag, requiredTag, transfer,
                    null, null);
        }
        return withoutModel(requiredTag, transfer);
    }

    /** Keeps BCP 47 matching strict and permits the locale syntax used by older Android callers. */
    private static String normalize(String requested) {
        try {
            Locale locale = new Locale.Builder()
                    .setLanguageTag(requested.trim().replace('_', '-')).build();
            return locale.getLanguage().isEmpty() ? null : locale.toLanguageTag();
        } catch (IllformedLocaleException malformed) {
            return null;
        }
    }

    private static RecognitionModelReadiness withModel(File filesDir, File modelFile, ModelDescriptor model,
            String tag, String requiredTag, ModelDescriptor transfer, List<ModelDescriptor> exactPacks,
            String exactDetector) {
        if (model.languages.isEmpty()) return result(State.UNKNOWN, requiredTag);
        List<String> spoken = SpokenLanguages.read(filesDir);
        List<ModelDescriptor> packs = exactPacks == null
                ? ModelGuidance.packsInUse(filesDir, model, spoken) : exactPacks;
        if (tag != null && !canChoose(model, tag) && !packsSupportLanguage(packs, tag)) {
            if (requiredTag != null) {
                return result(canChoose(transfer, tag) ? State.PENDING : State.UNSUPPORTED, requiredTag);
            }
            // Existing callers may supply a locale without expecting it to override the provider.
            tag = null;
        }
        // Keep this aligned with language_selection::model_policy. The shared engine
        // still needs to load the user's configuration before applying a request hint.
        if (!packs.isEmpty()) {
            // Keep this aligned with language_selection::plan_pack_routes.
            int languages = ModelGuidance.coveredPackLanguages(packs, spoken,
                    spoken.size() < 2 ? SpokenLanguages.fixedHint(filesDir) : "").size();
            if (languages == 0) return result(State.SETUP_REQUIRED, requiredTag);
            if (languages > 1 && exactDetector == null && !SpokenLanguages.detectorInstalled(filesDir, model)) {
                return withoutDetector(filesDir, model, requiredTag, transfer);
            }
            if (languages > 1 && "".equals(exactDetector)) return result(State.SETUP_REQUIRED, requiredTag);
        } else if (SpokenLanguages.needsDetector(spoken)) {
            if (ModelGuidance.isEnglishOnly(model)) {
                if (ModelGuidance.excludesEnglish(model, spoken)) return result(State.SETUP_REQUIRED, requiredTag);
            } else if (ModelGuidance.isAutomaticGranite(model)) {
                if (!model.languages.containsAll(spoken)) return result(State.SETUP_REQUIRED, requiredTag);
            } else if (!"Parakeet".equals(model.architecture)) {
                for (String code : spoken) {
                    if (!model.supportsLanguage(code)) return result(State.SETUP_REQUIRED, requiredTag);
                }
                if (!SpokenLanguages.detectorInstalled(filesDir, model)) {
                    return withoutDetector(filesDir, model, requiredTag, transfer);
                }
            }
        } else if (ModelCatalog.CANARY_FLASH_FILE.equals(model.fileName)
                && !model.supportsLanguage(SpokenLanguages.fixedHint(filesDir))) {
            return result(State.SETUP_REQUIRED, requiredTag);
        }
        return new RecognitionModelReadiness(State.READY, tag, tag == null ? null : modelFile);
    }

    private static List<ModelDescriptor> exactPacks(String[] exact) throws IOException {
        if (exact.length < 2) throw new IOException("Incomplete TinyASR selection");
        List<ModelDescriptor> packs = new ArrayList<>();
        for (int i = 0; i < exact.length - 1; i++) {
            ModelDescriptor pack = ModelCatalog.findByFileName(exact[i]);
            if (pack == null || !ModelGuidance.isLanguagePack(pack)) {
                throw new IOException("Unknown pack in the TinyASR selection");
            }
            packs.add(pack);
        }
        return packs;
    }

    private static boolean packsSupportLanguage(List<ModelDescriptor> packs, String tag) {
        for (ModelDescriptor pack : packs) {
            if (pack.supportsLanguage(tag)) return true;
        }
        return false;
    }

    private static RecognitionModelReadiness withoutDetector(
            File filesDir, ModelDescriptor model, String tag, ModelDescriptor transfer) {
        File auxDir = new File(filesDir, ModelInstaller.AUXILIARY_DIRECTORY);
        File ggufDetector = new File(auxDir, ModelCatalog.languageId().fileName);
        File tinyDetector = new File(auxDir, ModelCatalog.tinyLanguageId().fileName);
        // The native loader can still use an older detector without a receipt.
        if (hasGgufHeader(ggufDetector)
                || (ModelGuidance.isLanguagePack(model) && hasGzipHeader(tinyDetector))) {
            return result(State.UNKNOWN, tag);
        }
        return result(transfer == ModelCatalog.languageId() || transfer == SpokenLanguages.detectorFor(model)
                ? State.PENDING : State.SETUP_REQUIRED, tag);
    }

    private static RecognitionModelReadiness withoutModel(String tag, ModelDescriptor transfer) {
        if (tag == null || canChoose(transfer, tag)) {
            boolean pending = transfer != null && !transfer.auxiliary;
            return result(pending ? State.PENDING : State.SETUP_REQUIRED, tag);
        }
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            if (canChoose(model, tag)) return result(State.SETUP_REQUIRED, tag);
        }
        return result(State.UNSUPPORTED, tag);
    }

    private static boolean canChoose(ModelDescriptor model, String tag) {
        return model != null && model.supportsLanguage(tag)
                && (model.languages.size() == 1
                    || ModelGuidance.languageLock(model) == ModelDescriptor.Capability.SUPPORTED);
    }

    private static RecognitionModelReadiness result(State state, String tag) {
        return new RecognitionModelReadiness(state, tag, null);
    }

    private static boolean hasModelHeader(File file) {
        if (!file.getName().endsWith(ModelInstaller.PACK_EXTENSION)) return hasGgufHeader(file);
        return hasGzipHeader(file);
    }

    private static boolean hasGzipHeader(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            return in.read() == 0x1f && in.read() == 0x8b;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static boolean hasGgufHeader(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            return in.read() == 'G' && in.read() == 'G' && in.read() == 'U' && in.read() == 'F';
        } catch (IOException unavailable) {
            return false;
        }
    }
}
