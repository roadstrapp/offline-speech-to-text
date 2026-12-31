package dev.notune.transcribe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sound-alike Preferred-words probes through the real storage path (CustomTerms, the
 * model_language hint) and the real file-transcription path (VoiceRecognitionService with
 * EXTRA_AUDIO_URI). Requires the model installed by {@code qualify_setup}.
 *
 * <p>{@code -e sound_alike_probe true}: every synthetic clip is transcribed with language
 * Automatic and English, each with no terms (the raw ASR text), with the two-term list
 * (Nostr, Tailscale) and with the 20-term list. The shipping file API does not expose the
 * output language or the gate, so the gate is reported as inferred from the language
 * setting and the raw text, never as observed.
 *
 * <p>{@code -e preferred_terms_timing true}: one longer clip, 10 runs each at 0, 20 and 128
 * terms, wall clock per run and medians. Settings are restored at the end of each probe.
 */
final class SoundAlikeDeviceTest {
    private static final String[][] CLIPS = {
        {"tail_scale", "sound-alike-tail-scale.wav", "I set up tail scale on the server today"},
        {"noster", "sound-alike-noster.wav", "I read about the noster protocol this morning"},
        {"mixed_es_en", "sound-alike-mixed-es-en.wav",
            "Yo creo que nuestro proyecto is going to work well for the team"},
        {"control_fish", "sound-alike-control-fish.wav", "The tail scale of the fish was bright"},
    };
    private static final String EXACT_WORDS = "exact_words";
    private static final String[] SETTING_FILES = {
        "custom_terms", "model_language", "model_languages", EXACT_WORDS};
    private static final int TIMING_RUNS = 10;
    private static final int[] TIMING_TERMS = {0, 20, 128};
    private static final int TIMEOUT_SECONDS = 180;

    private final Instrumentation test;
    private final File filesDir;
    private final File directory;
    private final Bundle report = new Bundle();
    private final List<String> terms128 = new ArrayList<>();
    private SpeechRecognizer recognizer;
    private final byte[][] savedSettings = new byte[SETTING_FILES.length][];

    private SoundAlikeDeviceTest(Instrumentation test) {
        this.test = test;
        filesDir = test.getTargetContext().getFilesDir();
        directory = new File(test.getTargetContext().getCacheDir(), "diagnostics");
    }

    static void runProbe(Instrumentation test) { run(test, "probe"); }

    static void runTiming(Instrumentation test) { run(test, "timing"); }

    static void runCorrections(Instrumentation test) { run(test, "corrections"); }

    static void runFillerWords(Instrumentation test) { run(test, "fillers"); }

    static void runLanguagePackAudio(Instrumentation test) { run(test, "pack"); }

    static String transcribeSavedPack(Instrumentation test) throws Exception {
        SoundAlikeDeviceTest fixture = new SoundAlikeDeviceTest(test);
        try {
            fixture.open();
            return fixture.transcribe(fixture.slovakClip(), Collections.emptyList());
        } finally {
            fixture.close();
        }
    }

    private static void run(Instrumentation test, String mode) {
        SoundAlikeDeviceTest fixture = new SoundAlikeDeviceTest(test);
        int code = Activity.RESULT_OK;
        try {
            fixture.open();
            switch (mode) {
                case "probe": fixture.probe(); break;
                case "timing": fixture.timing(); break;
                case "corrections": fixture.corrections(); break;
                case "fillers": fixture.fillerWords(); break;
                case "pack": fixture.languagePack(); break;
                default: throw new AssertionError(mode);
            }
            fixture.report.putString("status", "PASS");
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            fixture.report.putString("status", "FAIL");
            fixture.report.putString("failure", error.toString());
        } finally {
            try {
                fixture.close();
                fixture.report.putString("settings_restored", "true");
            } catch (Throwable error) {
                code = Activity.RESULT_CANCELED;
                fixture.report.putString("status", "FAIL");
                fixture.report.putString("failure", "restore: " + error);
            }
        }
        test.finish(code, fixture.report);
    }

    // --- Probes -----------------------------------------------------------------------------

    private void probe() throws Exception {
        List<String> pair = Arrays.asList("Nostr", "Tailscale");
        List<String> twenty = terms128.subList(0, 20);
        String[][] modes = {{"auto", "auto"}, {"en", "en"}};
        for (String[] mode : modes) {
            setLanguage(mode[1]);
            for (String[] clip : CLIPS) {
                File wav = copyTestAsset(clip[1]);
                String raw = transcribe(wav, Collections.emptyList());
                String withPair = transcribe(wav, pair);
                String withTwenty = transcribe(wav, twenty);
                String key = "probe_" + mode[0] + "_" + clip[0];
                report.putString(key + "_raw", oneLine(raw));
                report.putString(key + "_terms2", oneLine(withPair));
                report.putString(key + "_terms20", oneLine(withTwenty));
                report.putString(key + "_changed", String.valueOf(!raw.equals(withPair) || !raw.equals(withTwenty)));
                report.putString(key + "_gate", inferredGate(mode[0], raw));
                report.putString(key + "_spoken", clip[2]);
            }
        }
        report.putString("probe_note", "gate is inferred from the language setting and raw text; "
                + "the file API exposes neither the output language nor the gate");
    }

    private void timing() throws Exception {
        setLanguage("auto");
        File wav = copyMainAsset("bench.wav");
        report.putString("timing_clip_bytes", String.valueOf(wav.length()));
        transcribe(wav, Collections.emptyList()); // warm-up, not reported
        long[][] runs = new long[TIMING_TERMS.length][TIMING_RUNS];
        // Interleave term counts so drift affects every count the same way.
        for (int run = 0; run < TIMING_RUNS; run++) {
            for (int i = 0; i < TIMING_TERMS.length; i++) {
                List<String> terms = terms128.subList(0, TIMING_TERMS[i]);
                long start = SystemClock.elapsedRealtime();
                String text = transcribe(wav, terms);
                runs[i][run] = SystemClock.elapsedRealtime() - start;
                if (text.isEmpty()) throw new AssertionError("empty transcript at terms=" + TIMING_TERMS[i]);
            }
        }
        for (int i = 0; i < TIMING_TERMS.length; i++) {
            String prefix = "timing_terms" + TIMING_TERMS[i];
            report.putString(prefix + "_runs_ms", Arrays.toString(runs[i]));
            long[] sorted = runs[i].clone();
            Arrays.sort(sorted);
            report.putString(prefix + "_median_ms", String.valueOf((sorted[TIMING_RUNS / 2 - 1] + sorted[TIMING_RUNS / 2]) / 2.0));
        }
    }

    private void corrections() throws Exception {
        File rules = new File(filesDir, PersonalCorrections.FILE_NAME);
        if (!test.getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation")
                || rules.exists() || !PersonalCorrections.isEnabled(filesDir)) {
            throw new AssertionError("corrections require an empty isolated validation dictionary");
        }
        try {
            setLanguage("en");
            File[] clips = {copyTestAsset(CLIPS[0][1]), copyTestAsset(CLIPS[1][1])};
            String[] sources = {"on the server", "about the"};
            String[] raw = new String[clips.length];
            String[] expected = new String[clips.length];
            String written = "Cobalt Field";
            StringBuilder rows = new StringBuilder();
            for (int i = 0; i < clips.length; i++) {
                raw[i] = transcribe(clips[i], Collections.emptyList());
                Matcher match = Pattern.compile("\\b" + Pattern.quote(sources[i]) + "\\b",
                        Pattern.CASE_INSENSITIVE).matcher(raw[i]);
                if (!match.find()) throw new AssertionError("missing fixture phrase " + sources[i]);
                expected[i] = match.replaceAll(written);
                rows.append(sources[i]).append(" => ").append(written).append('\n');
            }
            PersonalCorrections.write(filesDir, rows.toString());
            assertCorrectionOutputs(clips, expected, "small dictionary");
            for (int index = 2; index < PersonalCorrections.MAX_RULES; index++) {
                rows.append('z');
                for (int key = index, place = 0; place < 4; place++, key /= 26) {
                    rows.append((char) ('a' + key % 26));
                }
                rows.append(" => X\n");
            }
            PersonalCorrections.Parsed full = PersonalCorrections.write(filesDir, rows.toString());
            if (full.rules.size() != PersonalCorrections.MAX_RULES) {
                throw new AssertionError("full correction dictionary did not save");
            }
            assertCorrectionOutputs(clips, expected, "full dictionary");
            PersonalCorrections.setEnabled(filesDir, false);
            assertCorrectionOutputs(clips, raw, "corrections disabled");
            report.putString("corrections_audio", "two aliases, full dictionary, disabled");
        } finally {
            PersonalCorrections.setEnabled(filesDir, true);
            Files.deleteIfExists(rules.toPath());
        }
    }

    /** Needs an installed model with a clean transcript style, selected as the active model. */
    private void fillerWords() throws Exception {
        File rules = new File(filesDir, PersonalCorrections.FILE_NAME);
        File exact = new File(filesDir, EXACT_WORDS);
        if (!test.getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation")
                || rules.exists() || exact.exists()) {
            throw new AssertionError("filler words require the isolated app with default settings");
        }
        setLanguage("auto");
        File clip = copyTestAsset("sound-alike-fillers.wav");
        File bench = copyMainAsset("bench.wav");
        File morning = copyTestAsset(CLIPS[1][1]);
        // About 67 s, so the app joins two of its own windows. "Um" is spoken four times.
        File recording = join(clip, bench, copyTestAsset(CLIPS[0][1]), clip, morning, bench,
                copyTestAsset(CLIPS[3][1]), clip, copyTestAsset(CLIPS[2][1]), bench, clip, morning);
        String clean = "I think we should start the server today.";
        try {
            assertText(clean, transcribe(clip, Collections.emptyList()), "default");
            PersonalCorrections.write(filesDir, "we should start => we will start\n");
            assertText(clean.replace("should", "will"), transcribe(clip, Collections.emptyList()), "correction");
            Files.deleteIfExists(rules.toPath());
            String cleanLong = transcribe(recording, Collections.emptyList());
            report.putString("clean_recording", oneLine(cleanLong));

            Files.write(exact.toPath(), new byte[0]);
            String kept = transcribe(clip, Collections.emptyList());
            report.putString("exact_words", oneLine(kept));
            if (count(kept, "um") != 1 || count(kept, "I") != 3 || count(kept, "we") != 2) {
                throw new AssertionError("exact words lost speech: " + kept);
            }
            String exactLong = transcribe(recording, Collections.emptyList());
            report.putString("exact_recording", oneLine(exactLong));
            if (count(cleanLong, "um") != 0 || count(exactLong, "um") != 4) {
                throw new AssertionError("long recording has the wrong number of fillers");
            }
            for (String text : new String[]{cleanLong, exactLong}) {
                if (count(text, "should start the server today") != 4 || count(text, "fellow Americans") != 3
                        || count(text, "protocol this morning") != 2 || count(text, "on the server today") != 1
                        || count(text, "of the fish") != 1 || count(text, "well for the team") != 1) {
                    throw new AssertionError("long recording lost or repeated speech");
                }
            }
            Files.delete(exact.toPath());
            assertText(clean, transcribe(clip, Collections.emptyList()), "switched back");
            report.putString("filler_words", "true");
        } finally {
            PersonalCorrections.setEnabled(filesDir, true);
            Files.deleteIfExists(rules.toPath());
        }
    }

    /** Needs the Slovak language pack selected as the active model. */
    private void languagePack() throws Exception {
        setLanguage("sk");
        File clip = slovakClip();
        String once = transcribe(clip, Collections.emptyList());
        report.putString("clip", oneLine(once));
        String tail = transcribe(join(10, clip), Collections.emptyList());
        report.putString("ten_silent_seconds", oneLine(tail));
        String words = transcribe(clip, Arrays.asList("o sebe", "Zapstore", "Amber"));
        report.putString("preferred_words", oneLine(words));
        long start = SystemClock.elapsedRealtime();
        String recording = transcribe(join(0, clip, clip, clip, clip, clip, clip), Collections.emptyList());
        report.putString("recording_ms", String.valueOf(SystemClock.elapsedRealtime() - start));
        report.putString("recording", oneLine(recording));
        int length = once.split("\\s+").length;
        if (length < 14 || Math.abs(tail.split("\\s+").length - length) > 1) throw new AssertionError("silence changed the text: " + tail);
        // The pack alone writes "osebe"; only a preferred word that reaches it corrects that.
        if (once.contains(" o sebe") || !words.contains(" o sebe")
                || words.contains("Zapstore") || words.contains("Amber")) {
            throw new AssertionError("preferred words: " + words);
        }
        int all = recording.split("\\s+").length;
        if (count(recording, "Madagaskar") != 6 || Math.abs(all - 6 * length) > 6) {
            throw new AssertionError("long recording lost or repeated speech: " + all + " words");
        }
    }

    private static void assertText(String expected, String actual, String stage) {
        if (!expected.equals(actual)) {
            throw new AssertionError(stage + ": " + actual);
        }
    }

    private static int count(String text, String word) {
        Matcher match = Pattern.compile("\\b" + word + "\\b", Pattern.CASE_INSENSITIVE).matcher(text);
        int found = 0;
        while (match.find()) found++;
        return found;
    }

    /** Joins 16 kHz mono PCM16 clips into one recording. */
    private File join(File... clips) throws Exception { return join(0, clips); }

    private File join(int silentSeconds, File... clips) throws Exception {
        java.io.ByteArrayOutputStream samples = new java.io.ByteArrayOutputStream();
        for (File clip : clips) {
            byte[] bytes = Files.readAllBytes(clip.toPath());
            int data = new String(bytes, 0, 200, StandardCharsets.ISO_8859_1).indexOf("data") + 8;
            if (data < 44) throw new AssertionError("unexpected WAV header: " + clip.getName());
            samples.write(bytes, data, bytes.length - data);
        }
        samples.write(new byte[silentSeconds * 32000]);
        return recording("sound-alike-recording.wav", samples.toByteArray());
    }

    private File recording(String name, byte[] pcm16) throws Exception {
        java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(44 + pcm16.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm16.length)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm16.length).put(pcm16);
        File file = new File(directory, name);
        Files.write(file.toPath(), out.array());
        return file;
    }

    /** The Slovak clip is stored as 32-bit float; join() needs PCM16. */
    private File slovakClip() throws Exception {
        byte[] bytes = readAll(test.getContext().getAssets().open("fleurs-sk.wav"));
        int data = new String(bytes, 0, 200, StandardCharsets.ISO_8859_1).indexOf("data") + 8;
        java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(bytes, data, bytes.length - data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(in.remaining() / 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        while (in.remaining() >= 4) out.putShort((short) Math.round(Math.max(-1, Math.min(1, in.getFloat())) * 32767));
        return recording("sound-alike-slovak.wav", out.array());
    }

    private void assertCorrectionOutputs(File[] clips, String[] expected, String stage) throws Exception {
        for (int i = 0; i < clips.length; i++) {
            if (!expected[i].equals(transcribe(clips[i], Collections.emptyList()))) {
                throw new AssertionError(stage + " changed unexpected text on clip " + i);
            }
        }
    }

    private static String inferredGate(String mode, String raw) {
        if (mode.equals("en")) return "inferred:english(single+multi)";
        boolean ascii = raw.chars().allMatch(c -> c < 128);
        return "inferred:unknown(multi_common_only=" + ascii + ";single_if_looks_english)";
    }

    // --- Settings (real storage path) -------------------------------------------------------

    private void open() throws Exception {
        for (int i = 0; i < SETTING_FILES.length; i++) {
            File file = new File(filesDir, SETTING_FILES[i]);
            savedSettings[i] = file.isFile() ? Files.readAllBytes(file.toPath()) : null;
        }
        try (InputStream in = test.getContext().getAssets().open("sound-alike-terms-128.txt")) {
            String all = new String(readAll(in), StandardCharsets.UTF_8);
            for (String line : all.split("\n")) if (!line.trim().isEmpty()) terms128.add(line.trim());
        }
        if (terms128.size() != 128) throw new AssertionError("terms asset has " + terms128.size());
        if (!directory.isDirectory() && !directory.mkdirs()) throw new AssertionError("fixture directory");
        test.runOnMainSync(() -> recognizer = SpeechRecognizer.createSpeechRecognizer(
                test.getTargetContext(), new ComponentName(test.getTargetContext(), VoiceRecognitionService.class)));
    }

    private void close() throws Exception {
        try {
            if (recognizer != null) {
                test.runOnMainSync(() -> { recognizer.cancel(); recognizer.destroy(); });
                test.waitForIdleSync();
            }
        } finally {
            File[] files = directory.listFiles((dir, name) -> name.startsWith("sound-alike-"));
            if (files != null) for (File file : files) file.delete();
            for (int i = 0; i < SETTING_FILES.length; i++) {
                File file = new File(filesDir, SETTING_FILES[i]);
                if (savedSettings[i] == null) Files.deleteIfExists(file.toPath());
                else Files.write(file.toPath(), savedSettings[i]);
            }
        }
    }

    private void setLanguage(String hint) throws Exception {
        Files.deleteIfExists(new File(filesDir, SpokenLanguages.LIST_FILE).toPath());
        Files.write(new File(filesDir, "model_language").toPath(), hint.getBytes(StandardCharsets.UTF_8));
    }

    private void setTerms(List<String> terms) throws Exception {
        CustomTerms.write(filesDir, String.join("\n", terms));
    }

    // --- File transcription -----------------------------------------------------------------

    private String transcribe(File wav, List<String> terms) throws Exception {
        setTerms(terms);
        Uri audio = new Uri.Builder().scheme("content")
                .authority(test.getTargetContext().getPackageName() + ".fileprovider")
                .appendPath("diagnostic_exports").appendPath(wav.getName()).build();
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(FileTranscriptionContract.EXTRA_AUDIO_URI, audio);
        String[] text = {null};
        int[] error = {-100};
        CountDownLatch terminal = new CountDownLatch(1);
        test.runOnMainSync(() -> {
            recognizer.setRecognitionListener(new RecognitionListener() {
                public void onReadyForSpeech(Bundle b) {}
                public void onBeginningOfSpeech() {}
                public void onRmsChanged(float f) {}
                public void onBufferReceived(byte[] b) {}
                public void onEndOfSpeech() {}
                public void onPartialResults(Bundle b) {}
                public void onEvent(int i, Bundle b) {}
                public void onError(int code) { error[0] = code; terminal.countDown(); }
                public void onResults(Bundle result) {
                    ArrayList<String> hypotheses = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    text[0] = hypotheses == null || hypotheses.isEmpty() ? "" : hypotheses.get(0);
                    error[0] = 0;
                    terminal.countDown();
                }
            });
            recognizer.startListening(intent);
        });
        if (!terminal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            test.runOnMainSync(() -> recognizer.cancel());
        }
        test.waitForIdleSync();
        if (error[0] != 0 || text[0] == null) {
            throw new AssertionError("transcription of " + wav.getName() + " failed: error " + error[0]);
        }
        return text[0];
    }

    private File copyTestAsset(String name) throws Exception {
        return copy(test.getContext().getAssets().open(name), name);
    }

    private File copyMainAsset(String name) throws Exception {
        return copy(test.getTargetContext().getAssets().open(name), "sound-alike-main-" + name);
    }

    private File copy(InputStream input, String name) throws Exception {
        File file = new File(directory, name);
        try (InputStream in = input) {
            Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    private static String oneLine(String text) {
        return text.replace('\n', ' ').replace('\r', ' ');
    }
}
