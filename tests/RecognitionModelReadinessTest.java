package dev.notune.transcribe;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static dev.notune.transcribe.RecognitionModelReadiness.State.*;

public final class RecognitionModelReadinessTest {
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("recognition-readiness").toFile();
        ModelDescriptor whisper = ModelCatalog.findByFileName("whisper-base-Q4_K_M.gguf");
        ModelDescriptor parakeet = ModelCatalog.verifiedDefault();

        check(root, null, null, SETUP_REQUIRED);
        check(root, whisper, "de-DE", PENDING);
        check(root, whisper, null, PENDING);
        check(root, parakeet, "de-DE", SETUP_REQUIRED);
        check(root, null, "qaa", UNSUPPORTED);
        check(root, null, "en--US", INVALID);
        check(root, null, "", INVALID);

        File active = select(root, whisper, true);
        RecognitionModelReadiness german = check(root, null, "DE_de", READY);
        assert german.languageTag.equals("de-DE");
        assert german.modelFile.equals(active);
        assert check(root, null, null, READY).languageTag == null;
        RecognitionModelReadiness defaultRequest = check(root, null, "und", READY);
        assert defaultRequest.languageTag == null && defaultRequest.modelFile == null;
        check(root, null, "qaa", UNSUPPORTED);
        SpokenLanguages.write(root, Arrays.asList("en", "de"));
        check(root, null, null, SETUP_REQUIRED);
        check(root, ModelCatalog.languageId(), "de", PENDING);
        Files.delete(new File(root, SpokenLanguages.LIST_FILE).toPath());

        try (RandomAccessFile damaged = new RandomAccessFile(active, "rw")) {
            damaged.writeInt(0);
        }
        check(root, null, "de", SETUP_REQUIRED);

        select(root, parakeet, true);
        check(root, null, null, READY);
        check(root, null, "de-DE", UNSUPPORTED);
        check(root, whisper, "de-DE", PENDING);
        RecognitionModelReadiness advisory = RecognitionModelReadiness.evaluateRequest(
                root, false, whisper, "de-DE", false);
        assert advisory.state == READY && advisory.languageTag == null;
        assert advisory.modelFile == null;
        assert RecognitionModelReadiness.evaluateRequest(
                root, false, whisper, "de-DE", true).state == PENDING;

        select(root, whisper, false);
        check(root, null, null, UNKNOWN);
        check(root, null, "de-DE", UNKNOWN);
        advisory = RecognitionModelReadiness.evaluateRequest(root, false, null, "de", false);
        assert advisory.state == UNKNOWN && advisory.languageTag == null;
        RecognitionModelReadiness required = RecognitionModelReadiness.evaluateRequest(
                root, false, null, "de", true);
        assert required.state == UNKNOWN && required.languageTag.equals("de");
        System.out.println("Recognition model readiness passed");
    }

    private static File select(File root, ModelDescriptor model, boolean verified) throws Exception {
        File dir = new File(root, "models");
        Files.createDirectories(dir.toPath());
        File path = new File(dir, model.fileName);
        try (RandomAccessFile modelFile = new RandomAccessFile(path, "rw")) {
            modelFile.setLength(model.byteSize);
            modelFile.writeBytes("GGUF");
        }
        if (verified) VerifiedModelProvenance.markVerified(root, path, model);
        else VerifiedModelProvenance.forget(root, model.fileName);
        Files.write(new File(root, "active_model").toPath(),
                model.fileName.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    private static RecognitionModelReadiness check(File dir, ModelDescriptor transfer,
            String language, RecognitionModelReadiness.State expected) {
        RecognitionModelReadiness result = RecognitionModelReadiness.evaluate(dir, false, transfer, language);
        assert result.state == expected : "Expected " + expected + ", got " + result.state;
        return result;
    }
}
