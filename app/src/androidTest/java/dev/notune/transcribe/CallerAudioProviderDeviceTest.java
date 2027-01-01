package dev.notune.transcribe;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Finite service equivalence smoke; kernel pipe tests reproduce the drain mechanism.
 * Requires the packaged public benchmark and an already installed supported model.
 * Recognition text stays in memory; no saved transcript or model file is collected. */
final class CallerAudioProviderDeviceTest {
    static void run(Instrumentation fixture) throws Exception { run(fixture, true); }

    static void runWithoutMicrophone(Instrumentation fixture) throws Exception { run(fixture, false); }

    private static void run(Instrumentation fixture, boolean includeMicrophone) throws Exception {
        byte[] pcm = benchmarkPcm(fixture);
        if (includeMicrophone) RecognitionConcurrencyDeviceTest.run(fixture, pcm);
        // Keep one service connection across cases. Destroying and immediately
        // recreating recognizers races Android's asynchronous service unbind.
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                fixture.getTargetContext(), new ComponentName(fixture.getTargetContext(),
                        VoiceRecognitionService.class)));
        try {
            String eof = recognize(fixture, recognizer[0], pcm, false, 0);
            String stop = recognize(fixture, recognizer[0], pcm, true, 0);
            if (!eof.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z ]", "").trim().endsWith("for your country"))
                throw new AssertionError("caller benchmark lost its tail");
            if (!eof.equals(stop)) throw new AssertionError("Stop differed from complete EOF benchmark");
            recognize(fixture, recognizer[0], new byte[] {1, 2, 3}, false, SpeechRecognizer.ERROR_AUDIO);
            recognize(fixture, recognizer[0], new byte[320], false, SpeechRecognizer.ERROR_NO_MATCH);
            verifyContextFraming(fixture, recognizer[0], pcm, eof);
        } finally {
            fixture.runOnMainSync(() -> recognizer[0].destroy());
            fixture.waitForIdleSync();
        }
    }

    /** Check the public request contract before and after a verified model install. */
    @android.annotation.TargetApi(33)
    static Bundle runReadiness(Instrumentation fixture, String phase) throws Exception {
        android.content.Context context = fixture.getTargetContext();
        if (!context.getPackageName().equals("app.offlinespeechtotext.validation")) {
            throw new AssertionError("readiness fixture requires validation package");
        }
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                context, new ComponentName(context, VoiceRecognitionService.class)));
        ModelDescriptor canary = ModelCatalog.findByFileName(ModelCatalog.CANARY_FLASH_FILE);
        File files = context.getFilesDir();
        File storedHint = new File(files, "model_language");
        File active = new File(files, "active_model");
        Bundle timings = new Bundle();
        try {
            if ("advisory".equals(phase)) {
                if (!active.isFile()) throw new AssertionError("advisory requires the installed fixture");
                // This phase starts in a fresh process, so the first native job
                // reads the English preference before it loads the shared engine.
                Files.write(storedHint.toPath(), java.util.Collections.singletonList("en"));
                timings.putLong("cold_check_ms", verifyReadiness(fixture, recognizer[0], null, "ready:und"));
                byte[] audio = benchmarkPcm(fixture);
                Outcome baseline = attempt(fixture, recognizer[0], audio, false);
                Outcome advisory = attempt(fixture, recognizer[0], audio, false, null, 0, 0, "qaa", false);
                if (baseline.error != 0 || baseline.feederFailed || baseline.text == null
                        || !baseline.text.toLowerCase(java.util.Locale.ROOT).contains("your country"))
                    throw new AssertionError("saved English did not decode benchmark; error=" + baseline.error);
                if (advisory.error != 0 || advisory.feederFailed || !baseline.text.equals(advisory.text))
                    throw new AssertionError("advisory hint changed the provider result; error=" + advisory.error);
                return timings;
            }
            if (!"missing".equals(phase) && !"installed".equals(phase))
                throw new AssertionError("unknown readiness phase");
            if (active.exists()) throw new AssertionError("start with a fresh validation package");
            timings.putLong("cold_check_ms", verifyReadiness(fixture, recognizer[0], null, "setup:und"));
            verifyReadiness(fixture, recognizer[0], "de-DE", "setup:de-DE");
            verifyReadiness(fixture, recognizer[0], "qaa", "error:12");
            verifyReadiness(fixture, recognizer[0], "en--US", "error:5");
            Outcome missing = attempt(fixture, recognizer[0], new byte[320], false);
            if (missing.error != SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                throw new AssertionError("missing model request did not reject before capture");

            if ("installed".equals(phase)) {
                File staged = new File(files, "readiness-staged.gguf");
                try (InputStream fixtureModel = fixture.getContext().getAssets().open(canary.fileName)) {
                    Files.copy(fixtureModel, staged.toPath());
                }
                ModelInstaller.installVerified(files, staged, canary);
                Files.write(storedHint.toPath(), java.util.Collections.singletonList("de"));
                verifyReadiness(fixture, recognizer[0], null, "ready:und");
                verifyReadiness(fixture, recognizer[0], "und", "ready:und");
                verifyReadiness(fixture, recognizer[0], "en-GB", "ready:en-GB");
                verifyReadiness(fixture, recognizer[0], "ru", "error:12");

                byte[] original = Files.readAllBytes(active.toPath());
                Files.delete(active.toPath());
                Outcome changed = attempt(fixture, recognizer[0], new byte[320], false, null, 0, 0, "en-GB", true);
                if (changed.error != SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                    throw new AssertionError("activation changed after the check but admission continued");
                Files.write(active.toPath(), original);
                long started = android.os.SystemClock.elapsedRealtime();
                Outcome explicit = attempt(fixture, recognizer[0], benchmarkPcm(fixture), false,
                        null, 0, 0, "en-GB", true);
                timings.putLong("cold_recognition_ms", android.os.SystemClock.elapsedRealtime() - started);
                if (explicit.error != 0 || explicit.feederFailed || explicit.text == null
                        || !explicit.text.toLowerCase(java.util.Locale.ROOT).contains("your country"))
                    throw new AssertionError("explicit English against German preference failed; error=" + explicit.error);
                if (!Files.readAllLines(storedHint.toPath()).equals(java.util.Collections.singletonList("de")))
                    throw new AssertionError("explicit request changed the configured language");

                Outcome unsupported = attempt(fixture, recognizer[0], new byte[320], false,
                        null, 0, 0, "qaa", true);
                if (unsupported.error != SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
                    throw new AssertionError("required unsupported language did not reject");
            }
            return timings;
        } finally {
            fixture.runOnMainSync(() -> recognizer[0].destroy());
            fixture.waitForIdleSync();
        }
    }

    @android.annotation.TargetApi(33)
    static void verifyTinyAsrEnglishAndGerman(Instrumentation fixture) throws Exception {
        byte[] english = benchmarkPcm(fixture);
        byte[] german = germanTinyAsrPcm(fixture);
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                fixture.getTargetContext(), new ComponentName(fixture.getTargetContext(), VoiceRecognitionService.class)));
        try {
            verifyReadiness(fixture, recognizer[0], "en-US", "ready:en-US");
            verifyReadiness(fixture, recognizer[0], "de-DE", "ready:de-DE");
            verifyNamedTinyAsr(fixture, recognizer[0], english, "en-US", "your country");
            verifyNamedTinyAsr(fixture, recognizer[0], german, "de-DE", "wasser");
        } finally {
            fixture.runOnMainSync(() -> recognizer[0].destroy());
            fixture.waitForIdleSync();
        }
    }

    @android.annotation.TargetApi(33)
    static void verifyMissingTinyAsrCompanion(Instrumentation fixture, File companion) throws Exception {
        Context context = fixture.getTargetContext();
        if (!"app.offlinespeechtotext.validation".equals(context.getPackageName())
                || context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            throw new AssertionError("The isolated validation app needs record audio permission");
        }
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                context, new ComponentName(context, VoiceRecognitionService.class)));
        try {
            verifyReadiness(fixture, recognizer[0], null, "ready:und");
            // Simulate a lost file at the persisted revision. An ordinary uninstall advances it.
            Path original = companion.toPath();
            Path saved = Files.createTempDirectory(original.getParent(), ".readiness-");
            Path hidden = saved.resolve(companion.getName());
            try {
                Files.move(original, hidden, StandardCopyOption.ATOMIC_MOVE);
                try {
                    verifyReadiness(fixture, recognizer[0], null, "setup:und");
                    verifyReadiness(fixture, recognizer[0], "qaa",
                            "error:" + SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT);
                    Outcome caller = attempt(fixture, recognizer[0], new byte[320], false);
                    if (caller.error != SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE || caller.startToReadyMs >= 0) {
                        throw new AssertionError("Default caller PCM entered capture: error=" + caller.error);
                    }
                    verifyDefaultMicrophoneRejected(fixture, recognizer[0]);
                } finally {
                    Files.move(hidden, original, StandardCopyOption.ATOMIC_MOVE);
                }
            } finally {
                if (!Files.exists(hidden)) Files.delete(saved);
            }
            verifyReadiness(fixture, recognizer[0], null, "ready:und");
        } finally {
            fixture.runOnMainSync(() -> recognizer[0].destroy());
            fixture.waitForIdleSync();
        }
    }

    private static void verifyDefaultMicrophoneRejected(Instrumentation fixture, SpeechRecognizer recognizer)
            throws InterruptedException {
        CountDownLatch terminal = new CountDownLatch(1);
        int[] lastError = new int[1];
        int[] captureCallbacks = new int[1];
        fixture.runOnMainSync(() -> {
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { captureCallbacks[0]++; }
                @Override public void onBeginningOfSpeech() { captureCallbacks[0]++; }
                @Override public void onRmsChanged(float rms) {}
                @Override public void onBufferReceived(byte[] bytes) {}
                @Override public void onEndOfSpeech() {}
                @Override public void onPartialResults(Bundle partial) {}
                @Override public void onEvent(int kind, Bundle event) {}
                @Override public void onResults(Bundle result) { terminal.countDown(); }
                @Override public void onError(int error) {
                    lastError[0] = error;
                    terminal.countDown();
                }
            });
            recognizer.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true));
        });
        if (!terminal.await(10, TimeUnit.SECONDS)) throw new AssertionError("Missing microphone rejection");
        fixture.waitForIdleSync();
        if (lastError[0] != SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE || captureCallbacks[0] != 0) {
            throw new AssertionError("Default microphone entered capture: error=" + lastError[0]
                    + ", capture callbacks=" + captureCallbacks[0]);
        }
    }

    static byte[] germanTinyAsrPcm(Instrumentation fixture) throws Exception {
        // FLEURS CC-BY-4.0, de_de test utterance 1738. The release overlay supplies the exact WAV.
        return verifiedTinyAsrPcm(fixture.getContext(), "fleurs-de.wav",
                "5ced4640ec223bd9f59601722534acbb2f47087c71167529c513741a86cdae01");
    }

    static byte[] verifiedTinyAsrPcm(Context context, String asset, String expectedSha256)
            throws Exception {
        MessageDigest wavDigest = MessageDigest.getInstance("SHA-256");
        byte[] pcm;
        try (DigestInputStream input = new DigestInputStream(context.getAssets().open(asset), wavDigest)) {
            pcm = readPcm16(input);
        }
        StringBuilder digest = new StringBuilder(64);
        for (byte value : wavDigest.digest()) digest.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        if (!expectedSha256.contentEquals(digest)) throw new AssertionError(asset + " audio digest mismatch");
        return pcm;
    }

    static Outcome recognizeTinyAsrAutomatic(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean realTime, int timeoutSeconds) throws Exception {
        Outcome outcome = attempt(fixture, recognizer, pcm, false, null, 0, 0, null, false,
                timeoutSeconds, realTime);
        if (outcome.error != 0 || outcome.feederFailed || outcome.text == null || outcome.text.isEmpty()) {
            throw new AssertionError("Automatic TinyASR caller PCM failed, error=" + outcome.error
                    + ", feeder_failed=" + outcome.feederFailed);
        }
        if (outcome.startToReadyMs < 0 || outcome.readyToEndMs < 0 || outcome.endToResultMs < 0) {
            throw new AssertionError("Automatic TinyASR did not receive ordered ready and result callbacks");
        }
        return outcome;
    }

    private static void verifyNamedTinyAsr(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, String language, String expected) throws Exception {
        Outcome outcome = attempt(fixture, recognizer, pcm, false, null, 0, 0, language, true);
        if (outcome.error != 0 || outcome.feederFailed || outcome.text == null
                || !outcome.text.toLowerCase(java.util.Locale.ROOT).contains(expected)) {
            throw new AssertionError("Named TinyASR request " + language + " did not decode, error=" + outcome.error);
        }
    }

    @android.annotation.TargetApi(33)
    private static long verifyReadiness(Instrumentation fixture, SpeechRecognizer recognizer,
            String language, String expected) throws Exception {
        CountDownLatch terminal = new CountDownLatch(1);
        String[] result = new String[1];
        Intent request = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        if (language != null) request.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        long started = android.os.SystemClock.elapsedRealtime();
        fixture.runOnMainSync(() -> recognizer.checkRecognitionSupport(
                request, Runnable::run, new RecognitionSupportCallback() {
                    @Override public void onSupportResult(RecognitionSupport support) {
                        if (!support.getInstalledOnDeviceLanguages().isEmpty())
                            result[0] = "ready:" + String.join(",", support.getInstalledOnDeviceLanguages());
                        else if (!support.getSupportedOnDeviceLanguages().isEmpty())
                            result[0] = "setup:" + String.join(",", support.getSupportedOnDeviceLanguages());
                        else result[0] = "empty";
                        terminal.countDown();
                    }

                    @Override public void onError(int error) {
                        result[0] = "error:" + error;
                        terminal.countDown();
                    }
                }));
        if (!terminal.await(10, TimeUnit.SECONDS) || !expected.equals(result[0]))
            throw new AssertionError("expected " + expected + ", got " + result[0]);
        return android.os.SystemClock.elapsedRealtime() - started;
    }

    private static void verifyContextFraming(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, String plainText) throws Exception {
        int second = 32_000;
        int leadingMs = 3_000, trailingMs = 2_000;
        byte[] framed = new byte[pcm.length + 5 * second];
        System.arraycopy(pcm, 0, framed, 0, 2 * second);
        System.arraycopy(pcm, 0, framed, 3 * second, pcm.length);
        System.arraycopy(pcm, 0, framed, pcm.length + 4 * second, second);

        Outcome complete = attempt(fixture, recognizer, framed, false, null, leadingMs, trailingMs);
        if (complete.error != 0 || complete.feederFailed || !plainText.equals(complete.text))
            throw new AssertionError("framed EOF changed the benchmark; error=" + complete.error);
        Outcome stopped = attempt(fixture, recognizer,
                Arrays.copyOf(framed, framed.length - second), true, null, leadingMs, trailingMs);
        if (stopped.error != SpeechRecognizer.ERROR_AUDIO || stopped.text != null)
            throw new AssertionError("framed Stop did not report an audio error");
        Outcome shortFrame = attempt(fixture, recognizer,
                Arrays.copyOf(framed, second), false, null, leadingMs, trailingMs);
        if (shortFrame.error != SpeechRecognizer.ERROR_AUDIO || shortFrame.text != null)
            throw new AssertionError("short frame did not report an audio error");
        for (int[] invalid : new int[][] {{-1, 0}, {0, 8_001}, {5_001, 2_000}}) {
            Outcome rejected = attempt(fixture, recognizer, framed, false, null, invalid[0], invalid[1]);
            if (rejected.error != SpeechRecognizer.ERROR_AUDIO || rejected.text != null)
                throw new AssertionError("invalid context length did not report an audio error");
        }
    }

    /** Words sent with one request ({@code EXTRA_BIASING_STRINGS}) spell that request's
     * result and no later one. The spellings are ones no model produces by itself, and
     * the list also carries entries that must be dropped without failing the request. */
    static void runBiasingWords(Instrumentation fixture, boolean checkOrdinaryCase) throws Exception {
        byte[] pcm = benchmarkPcm(fixture);
        android.content.pm.ServiceInfo service = fixture.getTargetContext().getPackageManager().getServiceInfo(
                new ComponentName(fixture.getTargetContext(), VoiceRecognitionService.class),
                android.content.pm.PackageManager.GET_META_DATA);
        if (service.metaData == null || service.metaData.getInt(BiasingWords.CAPABILITY, 0) != BiasingWords.MAX_WORDS)
            throw new AssertionError("biasing capability is not declared on the recognition service");
        ArrayList<String> words = new ArrayList<>();
        words.add("AmeriCANS");
        words.add("");
        words.add("<|notimestamps|>");
        words.add("CounTry");
        words.add("And");
        words.add("So");
        words.add("Your");
        words.add("tHe");
        // Ordinary titlecase alphabetic entries exercise the bulk safety policy.
        for (int index = 0; index < 300; index++) {
            words.add("Vocab" + (char) ('a' + index / 676)
                    + (char) ('a' + index / 26 % 26) + (char) ('a' + index % 26));
        }
        for (int index = 0; index < 5000; index++) words.add("filler" + index);
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                fixture.getTargetContext(), new ComponentName(fixture.getTargetContext(),
                        VoiceRecognitionService.class)));
        try {
            // bench.wav: "and so my fellow americans ask not ... what you can do for your country".
            Outcome biased = attempt(fixture, recognizer[0], pcm, false, words);
            if (biased.error != 0 || biased.text == null)
                throw new AssertionError("biased request error=" + biased.error);
            if (!biased.text.contains("AmeriCANS") || !biased.text.contains("CounTry"))
                throw new AssertionError("request words did not spell the result");
            Outcome plain = attempt(fixture, recognizer[0], pcm, false);
            if (plain.error != 0 || plain.text == null)
                throw new AssertionError("plain request error=" + plain.error);
            if (plain.text.contains("AmeriCANS") || plain.text.contains("CounTry"))
                throw new AssertionError("request words outlived their request");
            // Granite has no native vocabulary bias. Its caller cleanup must
            // match the plain model casing for ordinary words, even in bulk.
            if (checkOrdinaryCase) {
                if (!plain.text.matches("(?s).*\\byour\\b.*"))
                    throw new AssertionError("fixture must recognize an ordinary lowercase word");
                if (biased.text.matches("(?s).*\\bYour\\b.*")
                        || biased.text.contains("tHe"))
                    throw new AssertionError("caller vocabulary changed ordinary word casing");
            }
        } finally {
            fixture.runOnMainSync(() -> recognizer[0].destroy());
            fixture.waitForIdleSync();
        }
    }

    /** A public benchmark through EXTRA_AUDIO_SOURCE with actual dictionary files. */
    static void runExactCorrections(Instrumentation fixture) throws Exception {
        File directory = fixture.getTargetContext().getFilesDir();
        File rules = new File(directory, PersonalCorrections.FILE_NAME);
        File marker = new File(directory, PersonalCorrections.DISABLED_FILE_NAME);
        if (!fixture.getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation")
                || rules.exists() || marker.exists()) {
            throw new AssertionError("caller-correction fixture requires an empty validation dictionary");
        }

        byte[] pcm = benchmarkPcm(fixture);
        String heard = "your country";
        String written = "CedarField";
        String updated = "CedarGrove";
        Pattern phrase = Pattern.compile("\\b" + heard + "\\b", Pattern.CASE_INSENSITIVE);
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        try {
            fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                    fixture.getTargetContext(), new ComponentName(fixture.getTargetContext(),
                            VoiceRecognitionService.class)));
            String baseline = recognize(fixture, recognizer[0], pcm, false, 0);
            Matcher match = phrase.matcher(baseline);
            if (!match.find()) throw new AssertionError("caller benchmark lacks its fixture phrase");

            // These legacy rows must not disable the valid correction.
            String legacy = "roughly ½ => roughly half\nblank target => \u00A0\n";
            DictionaryFiles.write(directory, PersonalCorrections.FILE_NAME, legacy);
            PersonalCorrections.Parsed saved = PersonalCorrections.writePairs(directory,
                    PersonalCorrections.editGroup(PersonalCorrections.read(directory).rules,
                            null, heard, written));
            if (!saved.storedText.startsWith(legacy)) {
                throw new AssertionError("initial save dropped the legacy fixture row");
            }
            if (!match.replaceAll(written).equals(recognize(fixture, recognizer[0], pcm, false, 0))) {
                throw new AssertionError("default-enabled exact correction did not reach caller audio");
            }

            PersonalCorrections.Parsed edited = PersonalCorrections.writePairs(directory,
                    PersonalCorrections.editGroup(saved.rules, written, heard, updated));
            if (!edited.storedText.startsWith(legacy)) {
                throw new AssertionError("editing dropped the legacy fixture row");
            }
            if (!match.replaceAll(updated).equals(recognize(fixture, recognizer[0], pcm, true, 0))) {
                throw new AssertionError("caller Stop request missed the edited correction");
            }

            PersonalCorrections.setEnabled(directory, false);
            if (!baseline.equals(recognize(fixture, recognizer[0], pcm, false, 0))) {
                throw new AssertionError("a later caller request retained disabled corrections");
            }
        } finally {
            try {
                if (recognizer[0] != null) {
                    fixture.runOnMainSync(() -> recognizer[0].destroy());
                    fixture.waitForIdleSync();
                }
            } finally {
                try {
                    Files.deleteIfExists(marker.toPath());
                } finally {
                    Files.deleteIfExists(rules.toPath());
                }
            }
        }
    }

    static void runTranscriptDiagnostics(Instrumentation fixture) throws Exception {
        File dir = fixture.getTargetContext().getFilesDir(), lease = new File(dir, "diagnostic_troubleshooting");
        File rules = new File(dir, PersonalCorrections.FILE_NAME), marker = new File(dir, PersonalCorrections.DISABLED_FILE_NAME);
        File preferredFile = new File(dir, CustomTerms.FILE_NAME);
        boolean basic = DiagnosticLog.isEnabled(dir);
        byte[] origLease = lease.isFile() && lease.length() == 16 ? Files.readAllBytes(lease.toPath()) : null;
        byte[] origPreferred = preferredFile.isFile() ? Files.readAllBytes(preferredFile.toPath()) : null;
        if (!fixture.getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation")
                || rules.exists() || marker.exists() || (lease.exists() && origLease == null)
                || (preferredFile.exists() && origPreferred == null)
                || TranscriptDiagnostics.captureToken(dir) != null || TranscriptDiagnostics.snapshot(dir).length != 0)
            throw new AssertionError("td_fixture");
        byte[] pcm = benchmarkPcm(fixture);
        String heard = "your country", written = "CedarField", preferredTerm = "QuartzHarbor";
        Pattern phrase = Pattern.compile("\\b" + heard + "\\b", Pattern.CASE_INSENSITIVE);
        SpeechRecognizer[] rec = new SpeechRecognizer[1];
        boolean wrotePreferred = false;
        try {
            DiagnosticLog.setEnabled(dir, true); DiagnosticLog.setTroubleshootingEnabled(dir, true);
            if (!DiagnosticLog.isTroubleshootingEnabled(dir) || TranscriptDiagnostics.captureToken(dir) != null)
                throw new AssertionError("td_coupled");
            long start = System.currentTimeMillis();
            wrotePreferred = true;
            CustomTerms.write(dir, preferredTerm);
            fixture.runOnMainSync(() -> rec[0] = SpeechRecognizer.createSpeechRecognizer(
                    fixture.getTargetContext(), new ComponentName(fixture.getTargetContext(), VoiceRecognitionService.class)));
            if (!phrase.matcher(recognize(fixture, rec[0], pcm, false, 0)).find()) throw new AssertionError("td_baseline");
            if (!TranscriptDiagnostics.awaitIdleForTest(5000) || TranscriptDiagnostics.snapshot(dir).length != 0)
                throw new AssertionError("td_inactive_wrote");
            PersonalCorrections.writePairs(dir, PersonalCorrections.editGroup(
                    PersonalCorrections.read(dir).rules, null, heard, written));
            String correctedWithoutTrace = recognize(fixture, rec[0], pcm, false, 0);
            TranscriptDiagnostics.enable(dir);
            if (TranscriptDiagnostics.captureToken(dir) == null) throw new AssertionError("td_enable");
            String traced = recognize(fixture, rec[0], pcm, false, 0);
            if (!correctedWithoutTrace.equals(traced)) throw new AssertionError("td_parity");
            if (!TranscriptDiagnostics.awaitIdleForTest(5000)) throw new AssertionError("td_drain");
            byte[] recorded = TranscriptDiagnostics.snapshot(dir);
            verifyTraceLine(recorded, phrase, written, traced);
            recognize(fixture, rec[0], new byte[] {1, 2, 3}, false, SpeechRecognizer.ERROR_AUDIO);
            recognize(fixture, rec[0], new byte[320], false, SpeechRecognizer.ERROR_NO_MATCH);
            if (!TranscriptDiagnostics.awaitIdleForTest(5000) || !Arrays.equals(recorded, TranscriptDiagnostics.snapshot(dir)))
                throw new AssertionError("td_error_mutated");
            TranscriptDiagnostics.stop(dir);
            if (TranscriptDiagnostics.captureToken(dir) != null) throw new AssertionError("td_stop");
            recognize(fixture, rec[0], pcm, true, 0);
            if (!TranscriptDiagnostics.awaitIdleForTest(5000) || !Arrays.equals(recorded, TranscriptDiagnostics.snapshot(dir)))
                throw new AssertionError("td_stop_mutated");
            verifyOrdinaryDiagnostics(dir, start, heard, written, preferredTerm);
            TranscriptDiagnostics.clear(dir);
            if (TranscriptDiagnostics.snapshot(dir).length != 0) throw new AssertionError("td_clear");
        } finally {
            try { if (rec[0] != null) { fixture.runOnMainSync(() -> rec[0].destroy()); fixture.waitForIdleSync(); } }
            finally { try { TranscriptDiagnostics.stop(dir); } finally { try { TranscriptDiagnostics.clear(dir); } finally {
                try { DiagnosticLog.setEnabled(dir, basic);
                    if (origLease == null) Files.deleteIfExists(lease.toPath()); else Files.write(lease.toPath(), origLease);
                } finally {
                    try {
                        if (wrotePreferred) {
                            if (origPreferred == null) Files.deleteIfExists(preferredFile.toPath());
                            else Files.write(preferredFile.toPath(), origPreferred);
                        }
                    } finally { try { Files.deleteIfExists(marker.toPath()); } finally { Files.deleteIfExists(rules.toPath()); } }
                }
            } } }
        }
    }

    private static void verifyTraceLine(byte[] recorded, Pattern phrase, String written, String traced) {
        String line = new String(recorded, java.nio.charset.StandardCharsets.UTF_8);
        if (line.endsWith("\n")) line = line.substring(0, line.length() - 1);
        if (line.isEmpty() || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) throw new AssertionError("td_lines");
        String[] keys = {"ts", "session", "model", "lang", "corrections", "preferred", "request_terms",
                "vocabulary", "raw", "after_corrections", "after_preferred", "after_request", "result"};
        try {
            org.json.JSONObject o = new org.json.JSONObject(line);
            if (o.length() != keys.length) throw new AssertionError("td_keys");
            for (String k : keys) if (!o.has(k)) throw new AssertionError("td_keys");
            Object ts = o.get("ts"), modelObj = o.get("model");
            String model = modelObj instanceof String ? (String) modelObj : "";
            boolean tsOk = (ts instanceof Number && ((Number) ts).longValue() > 0)
                    || (ts instanceof String && !((String) ts).trim().isEmpty());
            if (!tsOk || o.isNull("session") || o.optString("session").trim().isEmpty() || model.trim().isEmpty()
                    || model.contains("/") || model.contains("\\") || ".".equals(model) || "..".equals(model)
                    || !(o.get("lang") instanceof String)) throw new AssertionError("td_meta");
            int corrections = o.getInt("corrections"), preferred = o.getInt("preferred"),
                    requestTerms = o.getInt("request_terms"), vocabulary = o.getInt("vocabulary");
            if (corrections != 1 || preferred != 1 || requestTerms != 0 || vocabulary != 1)
                throw new AssertionError("td_counts:corrections=" + corrections + ",preferred=" + preferred
                        + ",request_terms=" + requestTerms + ",vocabulary=" + vocabulary);
            String raw = o.getString("raw"), afterCorr = o.getString("after_corrections");
            Matcher m = phrase.matcher(raw);
            if (!m.find() || raw.equals(afterCorr) || !m.replaceAll(written).equals(afterCorr)
                    || !afterCorr.equals(o.getString("after_preferred")) || !afterCorr.equals(o.getString("after_request"))
                    || !afterCorr.equals(o.getString("result")) || !traced.equals(afterCorr)) throw new AssertionError("td_stages");
        } catch (org.json.JSONException e) { throw new AssertionError("td_json"); }
    }

    private static void verifyOrdinaryDiagnostics(File dir, long start, String heard, String written, String preferredTerm) throws Exception {
        if (!DiagnosticLog.awaitIdleForTest(5000)) throw new AssertionError("td_diag_drain");
        String log = new String(DiagnosticLog.snapshot(dir), java.nio.charset.StandardCharsets.UTF_8);
        String h = heard.toLowerCase(java.util.Locale.ROOT), w = written.toLowerCase(java.util.Locale.ROOT),
                p = preferredTerm.toLowerCase(java.util.Locale.ROOT);
        boolean timing = false, session = false;
        for (String row : log.split("\n")) {
            int sp = row.indexOf(' ');
            if (sp <= 0) continue;
            try { if (Long.parseLong(row.substring(0, sp)) < start) continue; } catch (NumberFormatException e) { continue; }
            String low = row.toLowerCase(java.util.Locale.ROOT);
            if (low.contains(h) || low.contains(w) || low.contains(p)) throw new AssertionError("td_diag_leak");
            timing |= row.contains(" timing ") && row.contains("process=service,audio_ms=");
            session |= row.contains("route=caller_audio") && row.contains("phase=capture,reason=start,elapsed_ms=");
        }
        if (!timing || !session) throw new AssertionError("td_diag_meta");
    }

    /** A caller that records into its own buffer first: the descriptor stays open and
     * silent for 30 s, then the benchmark arrives and the writer closes. The request must
     * stay open through the silence and end with exactly one complete result. Returns
     * the wall time from ready to first write, for the caller's timing assertion. */
    static long runLateFirstWrite(Instrumentation fixture) throws Exception {
        byte[] pcm = benchmarkPcm(fixture);
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        CountDownLatch ready = new CountDownLatch(1), terminal = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger results = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        String[] text = new String[1];
        int[] error = new int[1];
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
        Thread feeder = null;
        try {
            fixture.runOnMainSync(() -> {
                recognizer[0] = SpeechRecognizer.createSpeechRecognizer(fixture.getTargetContext(),
                        new ComponentName(fixture.getTargetContext(), VoiceRecognitionService.class));
                recognizer[0].setRecognitionListener(new RecognitionListener() {
                    public void onReadyForSpeech(Bundle b) { closeReader(pipe[0]); ready.countDown(); }
                    public void onBeginningOfSpeech() {}
                    public void onRmsChanged(float f) {}
                    public void onBufferReceived(byte[] b) {}
                    public void onEndOfSpeech() {}
                    public void onPartialResults(Bundle b) {}
                    public void onEvent(int i, Bundle b) {}
                    public void onError(int code) {
                        error[0] = code; errors.incrementAndGet(); closeReader(pipe[0]);
                        ready.countDown(); terminal.countDown();
                    }
                    public void onResults(Bundle result) {
                        ArrayList<String> hypotheses = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        text[0] = hypotheses == null || hypotheses.isEmpty() ? "" : hypotheses.get(0);
                        results.incrementAndGet(); terminal.countDown();
                    }
                });
                recognizer[0].startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT));
            });
            if (!ready.await(10, TimeUnit.SECONDS)) throw new AssertionError("provider not ready");
            long readyAt = android.os.SystemClock.elapsedRealtime();
            if (terminal.await(30, TimeUnit.SECONDS))
                throw new AssertionError("caller ended during silence, error=" + error[0]);
            long silentMs = android.os.SystemClock.elapsedRealtime() - readyAt;
            boolean[] feederFailed = new boolean[1];
            feeder = new Thread(() -> {
                try { writer.write(pcm); writer.close(); }
                catch (Throwable failure) { feederFailed[0] = true; terminal.countDown(); }
            }, "caller-audio-late-fixture");
            feeder.start();
            // Input ends about 31 s in, inside the 60 s wait for a caller's first audio.
            if (!terminal.await(28, TimeUnit.SECONDS)) throw new AssertionError("caller service timed out");
            feeder.join(5000);
            if (feeder.isAlive() || feederFailed[0])
                throw new AssertionError("caller feeder failed; provider error=" + error[0]);
            android.os.SystemClock.sleep(1000);
            if (results.get() != 1 || errors.get() != 0)
                throw new AssertionError("results=" + results.get() + " errors=" + errors.get() + " error=" + error[0]);
            String words = text[0] == null ? "" : text[0].toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("[^a-z ]", "").replaceAll("\\s+", " ").trim();
            // bench.wav: "and so my fellow americans ask not ... what you can do for your country".
            if (!words.startsWith("and so my fellow americans") && !words.startsWith("so my fellow americans"))
                throw new AssertionError("late caller benchmark lost its start: " + words);
            if (!words.endsWith("for your country"))
                throw new AssertionError("late caller benchmark lost its tail: " + words);
            return silentMs;
        } finally {
            try { writer.close(); } catch (Exception ignored) {}
            try { pipe[0].close(); } catch (Exception ignored) {}
            if (feeder != null) feeder.join(5000);
            fixture.runOnMainSync(() -> { if (recognizer[0] != null) recognizer[0].destroy(); });
            fixture.waitForIdleSync();
        }
    }

    /** Clip-length regression for the encoder padding defect fixed in transcribe.cpp
     * 0.4.2: one mel frame is 160 samples, so eight consecutive cuts cover every
     * frame count modulo the encoder's 8x subsampling. Speech is cut mid-word, so
     * endpoint trimming keeps every case's full length. The 21.12 s base repeats the
     * benchmark to cross Parakeet's 20.5 s full-attention limit. A case whose word
     * count falls well below its share of the complete transcript counts as truncated.
     * Only counts and timings leave. */
    static Bundle runLengthSweep(Instrumentation fixture) throws Exception {
        byte[] single = benchmarkPcm(fixture);
        byte[] pcm = java.util.Arrays.copyOf(single, single.length * 2);
        System.arraycopy(single, 0, pcm, single.length, single.length);
        // 5.04 s and 10.56 s as in the upstream report, then past the full-attention limit.
        int[] baseSamples = {80_640, 168_960, 337_920};
        int cases = 0, empty = 0, truncated = 0;
        long slowestMs = 0;
        StringBuilder emptyLengths = new StringBuilder();
        StringBuilder truncatedLengths = new StringBuilder();
        StringBuilder timings = new StringBuilder();
        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        fixture.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                fixture.getTargetContext(), new ComponentName(fixture.getTargetContext(),
                        VoiceRecognitionService.class)));
        try {
            Outcome complete = attempt(fixture, recognizer[0], single, false);
            int completeWords = wordCount(complete.text);
            if (complete.error != 0 || completeWords == 0)
                throw new AssertionError("length sweep reference error=" + complete.error);
            for (int base : baseSamples) {
                for (int step = 0; step < 8; step++) {
                    int samples = base + step * 160;
                    long started = android.os.SystemClock.elapsedRealtime();
                    Outcome outcome = attempt(fixture, recognizer[0],
                            java.util.Arrays.copyOf(pcm, samples * 2), false);
                    slowestMs = Math.max(slowestMs, android.os.SystemClock.elapsedRealtime() - started);
                    cases++;
                    boolean noText = outcome.error == SpeechRecognizer.ERROR_NO_MATCH
                            || (outcome.error == 0 && (outcome.text == null || outcome.text.trim().isEmpty()));
                    if (!noText && outcome.error != 0)
                        throw new AssertionError("length sweep samples=" + samples + " error=" + outcome.error);
                    if (noText) {
                        empty++;
                        emptyLengths.append(emptyLengths.length() == 0 ? "" : ",").append(samples);
                    } else if (wordCount(outcome.text) * 10L * single.length
                            < completeWords * 6L * samples * 2) {
                        // Under 60% of the proportional share: a cut is mid-word,
                        // and speech density varies, but lost windows are far lower.
                        truncated++;
                        truncatedLengths.append(truncatedLengths.length() == 0 ? "" : ",").append(samples);
                    }
                }
            }
            // Report-only fixed-cost probe: median wall time per length, to separate
            // per-request overhead from audio-proportional decode cost.
            for (int samples : new int[] {16_000, 32_000, 48_000, 80_000, 160_000, 320_000}) {
                long[] ms = new long[3];
                for (int run = 0; run < ms.length; run++) {
                    long started = android.os.SystemClock.elapsedRealtime();
                    attempt(fixture, recognizer[0], java.util.Arrays.copyOf(pcm, samples * 2), false);
                    ms[run] = android.os.SystemClock.elapsedRealtime() - started;
                }
                java.util.Arrays.sort(ms);
                timings.append(timings.length() == 0 ? "" : ",").append(samples).append(':').append(ms[1]);
            }
        } finally {
            fixture.runOnMainSync(() -> recognizer[0].destroy());
            fixture.waitForIdleSync();
        }
        Bundle result = new Bundle();
        result.putInt("length_sweep_cases", cases);
        result.putInt("length_sweep_empty", empty);
        result.putString("length_sweep_empty_samples", emptyLengths.toString());
        result.putInt("length_sweep_truncated", truncated);
        result.putString("length_sweep_truncated_samples", truncatedLengths.toString());
        result.putLong("length_sweep_slowest_ms", slowestMs);
        result.putString("length_sweep_median_ms", timings.toString());
        if (empty != 0 || truncated != 0) throw new LengthSweepFailure(result);
        return result;
    }

    private static int wordCount(String text) {
        if (text == null) return 0;
        String trimmed = text.trim();
        return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
    }

    static final class LengthSweepFailure extends AssertionError {
        final Bundle evidence;
        LengthSweepFailure(Bundle evidence) {
            super("length sweep produced " + evidence.getInt("length_sweep_empty") + " empty and "
                    + evidence.getInt("length_sweep_truncated") + " truncated transcripts");
            this.evidence = evidence;
        }
    }

    private static byte[] benchmarkPcm(Instrumentation fixture) throws Exception {
        try (InputStream input = fixture.getTargetContext().getAssets().open("bench.wav")) {
            byte[] pcm = readPcm16(input);
            if (pcm.length != 352000) throw new AssertionError("unexpected benchmark PCM length");
            return pcm;
        }
    }

    private static byte[] readPcm16(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] bytes = new byte[8192];
        int count;
        while ((count = input.read(bytes)) != -1) output.write(bytes, 0, count);
        byte[] wav = output.toByteArray();
        // Existing fixed mono PCM16/16k benchmark; find its data chunk, not a guessed header size.
        if (wav.length < 44 || wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F'
                || wav[3] != 'F' || wav[8] != 'W' || wav[9] != 'A' || wav[10] != 'V'
                || wav[11] != 'E') throw new AssertionError("invalid benchmark container");
        int offset = 12, data = -1, length = 0;
        boolean formatChecked = false;
        while (offset + 8 <= wav.length) {
            int n = (wav[offset + 4] & 255) | ((wav[offset + 5] & 255) << 8)
                    | ((wav[offset + 6] & 255) << 16) | ((wav[offset + 7] & 255) << 24);
            if (n < 0 || n > wav.length - offset - 8) throw new AssertionError("invalid benchmark WAV");
            if (wav[offset] == 'f' && wav[offset + 1] == 'm'
                    && wav[offset + 2] == 't' && wav[offset + 3] == ' ') {
                int f = offset + 8;
                if (n < 16 || wav[f] != 1 || wav[f + 1] != 0 || wav[f + 2] != 1
                        || wav[f + 3] != 0 || (wav[f + 4] & 255) != 128
                        || (wav[f + 5] & 255) != 62 || wav[f + 6] != 0 || wav[f + 7] != 0
                        || wav[f + 12] != 2 || wav[f + 13] != 0
                        || wav[f + 14] != 16 || wav[f + 15] != 0)
                    throw new AssertionError("benchmark is not PCM16 mono 16k");
                formatChecked = true;
            }
            if (wav[offset] == 'd' && wav[offset + 1] == 'a'
                    && wav[offset + 2] == 't' && wav[offset + 3] == 'a') {
                data = offset + 8; length = n; break;
            }
            offset += 8 + n + (n & 1);
        }
        if (!formatChecked || data < 0 || length == 0 || (length & 1) != 0) {
            throw new AssertionError("invalid or empty PCM data");
        }
        return java.util.Arrays.copyOfRange(wav, data, data + length);
    }

    private static void closeReader(ParcelFileDescriptor reader) {
        try { reader.close(); } catch (java.io.IOException ignored) {}
    }

    static final class Outcome {
        final int error; final String text; final boolean feederFailed;
        final long startToReadyMs;
        final long readyToEndMs;
        final long endToResultMs;

        Outcome(int error, String text, boolean feederFailed, long startedAt, long readyAt,
                long endedAt, long resultAt) {
            this.error = error; this.text = text; this.feederFailed = feederFailed;
            startToReadyMs = readyAt == 0 ? -1 : readyAt - startedAt;
            readyToEndMs = readyAt == 0 || endedAt == 0 ? -1 : endedAt - readyAt;
            endToResultMs = endedAt == 0 || resultAt == 0 ? -1 : resultAt - endedAt;
        }
    }

    private static String recognize(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean stop, int expectedError)
            throws Exception {
        Outcome outcome = attempt(fixture, recognizer, pcm, stop);
        if (outcome.error != expectedError) throw new AssertionError("caller error=" + outcome.error
                + " expected=" + expectedError);
        if (expectedError == 0 && outcome.feederFailed) throw new AssertionError("caller feeder failed");
        if (expectedError == 0 && (outcome.text == null || outcome.text.trim().isEmpty()))
            throw new AssertionError("benchmark produced no text");
        return outcome.text;
    }

    private static Outcome attempt(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean stop) throws Exception {
        return attempt(fixture, recognizer, pcm, stop, null);
    }

    private static Outcome attempt(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean stop, ArrayList<String> biasingWords) throws Exception {
        return attempt(fixture, recognizer, pcm, stop, biasingWords, 0, 0);
    }

    private static Outcome attempt(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean stop, ArrayList<String> biasingWords, int leadingMs, int trailingMs)
            throws Exception {
        return attempt(fixture, recognizer, pcm, stop, biasingWords, leadingMs, trailingMs, null, false);
    }

    private static Outcome attempt(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean stop, ArrayList<String> biasingWords, int leadingMs, int trailingMs,
            String language, boolean requireLanguage) throws Exception {
        return attempt(fixture, recognizer, pcm, stop, biasingWords, leadingMs, trailingMs,
                language, requireLanguage, 45, false);
    }

    private static Outcome attempt(Instrumentation fixture, SpeechRecognizer recognizer,
            byte[] pcm, boolean stop, ArrayList<String> biasingWords, int leadingMs, int trailingMs,
            String language, boolean requireLanguage, int timeoutSeconds, boolean realTime) throws Exception {
        CountDownLatch terminal = new CountDownLatch(1);
        CountDownLatch ready = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean feederFailed = new java.util.concurrent.atomic.AtomicBoolean();
        String[] text = new String[1];
        int[] error = new int[1];
        long[] startedAt = new long[1];
        long[] readyAt = new long[1];
        long[] endedAt = new long[1];
        long[] resultAt = new long[1];
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
        try {
            fixture.runOnMainSync(() -> {
                recognizer.setRecognitionListener(new RecognitionListener() {
                    public void onReadyForSpeech(Bundle b) {
                        // The service has acquired its own read descriptor. Do not retain a
                        // local reader that would mask service closure and strand the writer.
                        readyAt[0] = SystemClock.elapsedRealtime();
                        closeReader(pipe[0]); ready.countDown();
                    }
                    public void onBeginningOfSpeech() {}
                    public void onRmsChanged(float f) {}
                    public void onBufferReceived(byte[] b) {}
                    public void onEndOfSpeech() {}
                    public void onPartialResults(Bundle b) {}
                    public void onEvent(int i, Bundle b) {}
                    public void onError(int code) {
                        error[0] = code; closeReader(pipe[0]);
                        ready.countDown(); terminal.countDown();
                    }
                    public void onResults(Bundle result) {
                        resultAt[0] = SystemClock.elapsedRealtime();
                        ArrayList<String> hypotheses = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        text[0] = hypotheses == null || hypotheses.isEmpty() ? "" : hypotheses.get(0);
                        terminal.countDown();
                    }
                });
                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
                if (language != null) intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
                if (requireLanguage) intent.putExtra(VoiceRecognitionService.EXTRA_REQUIRE_LANGUAGE, true);
                if (biasingWords != null) intent.putStringArrayListExtra(BiasingWords.EXTRA, biasingWords);
                if (leadingMs != 0) intent.putExtra(VoiceRecognitionService.EXTRA_LEADING_CONTEXT_MS, leadingMs);
                if (trailingMs != 0) intent.putExtra(VoiceRecognitionService.EXTRA_TRAILING_CONTEXT_MS, trailingMs);
                startedAt[0] = SystemClock.elapsedRealtime();
                recognizer.startListening(intent);
            });
            // A separate producer bounds a stalled service independently of the fixture thread.
            Thread feeder = new Thread(() -> {
                try {
                    if (!ready.await(10, TimeUnit.SECONDS)) throw new AssertionError("provider not ready");
                    if (terminal.getCount() == 0) return;
                    if (realTime) {
                        writeAtCaptureRate(writer, pcm, terminal);
                    } else {
                        writer.write(pcm);
                    }
                    writer.flush();
                    endedAt[0] = SystemClock.elapsedRealtime();
                    if (stop) fixture.runOnMainSync(() -> recognizer.stopListening());
                    else writer.close();
                } catch (Throwable failure) {
                    feederFailed.set(true); terminal.countDown();
                }
            }, "caller-audio-device-fixture");
            feeder.start();
            if (!terminal.await(timeoutSeconds, TimeUnit.SECONDS)) throw new AssertionError("caller service timed out");
            writer.close();
            feeder.join(5000);
            if (feeder.isAlive()) throw new AssertionError("caller feeder did not stop; provider error=" + error[0]);
            return new Outcome(error[0], text[0], feederFailed.get(), startedAt[0], readyAt[0],
                    endedAt[0], resultAt[0]);
        } finally {
            try { writer.close(); } catch (Exception ignored) {}
            try { pipe[0].close(); } catch (Exception ignored) {}
            fixture.waitForIdleSync();
        }
    }

    private static void writeAtCaptureRate(OutputStream writer, byte[] pcm, CountDownLatch terminal)
            throws java.io.IOException {
        int bytesPerSecond = 16_000 * 2;
        int bufferBytes = bytesPerSecond / 50;
        long start = SystemClock.elapsedRealtime();
        for (int offset = 0; offset < pcm.length && terminal.getCount() > 0; offset += bufferBytes) {
            int count = Math.min(bufferBytes, pcm.length - offset);
            long due = start + (offset + count) * 1000L / bytesPerSecond;
            long wait = due - SystemClock.elapsedRealtime();
            if (wait > 0) SystemClock.sleep(wait);
            writer.write(pcm, offset, count);
        }
    }
}
