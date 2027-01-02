package dev.notune.transcribe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.media.AudioFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;


import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * File-transcription contracts against the real service and activity: request admission,
 * error mapping, the no-model answer, bench transcription with an output document, a long
 * (default 25-minute) file, prompt cancellation and the activity result. Only lengths,
 * counts, codes and timings are reported. Public-fixture transcripts are written
 * only to the owned fixture cache for output comparisons.
 *
 * <p>Run with {@code -e file_api true}; add {@code -e file_api_minutes N} to change the
 * long-file duration (0 skips it). Without an installed model only the stages that need no
 * model run, and the no-model answer is checked instead.
 */
final class FileApiDeviceTest {
    private static final int TIMEOUT_CODE = -100;

    private final Instrumentation test;
    private final File directory;
    private final Bundle report = new Bundle();
    private SpeechRecognizer recognizer;

    private FileApiDeviceTest(Instrumentation test) {
        this.test = test;
        directory = new File(test.getTargetContext().getCacheDir(), "diagnostics");
    }

    static void run(Instrumentation test, int longMinutes) {
        FileApiDeviceTest fixture = new FileApiDeviceTest(test);
        int code = Activity.RESULT_OK;
        try {
            fixture.runAll(longMinutes);
            fixture.report.putString("status", "PASS");
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            fixture.report.putString("status", "FAIL");
            fixture.report.putString("failure", error.toString());
        } finally {
            fixture.close();
        }
        test.finish(code, fixture.report);
    }

    static String recognizeTinyAsrAutomatic(Instrumentation test, SpeechRecognizer recognizer,
            byte[] pcm, int timeoutSeconds) throws Exception {
        FileApiDeviceTest fixture = new FileApiDeviceTest(test);
        fixture.recognizer = recognizer;
        check(fixture.directory.isDirectory() || fixture.directory.mkdirs(), "fixture directory");
        String name = "file-api-tinyasr-automatic.wav";
        try {
            File audio = fixture.writeWav(name, pcm, 1);
            Outcome outcome = fixture.recognize(fixture.request(fixture.uri(audio), null, false), timeoutSeconds);
            check(outcome.error == 0 && outcome.results == 1 && outcome.ready && outcome.endOfSpeech,
                    "Automatic TinyASR file failed, error=" + outcome.error + ", results=" + outcome.results
                            + ", ready=" + outcome.ready + ", end_of_speech=" + outcome.endOfSpeech);
            return outcome.text;
        } finally {
            Files.deleteIfExists(new File(fixture.directory, name).toPath());
        }
    }

    /**
     * Measures the existing caller-audio path ({@code EXTRA_AUDIO_SOURCE}) with a long saved
     * recording: {@code minutes} of the public clip streamed through a pipe, unpaced or at
     * {@code pace} times real time, then EOF. Reports timings and the surviving repetitions.
     * With {@code pauseSeconds}, that much silence is streamed after half of the clips.
     * A stream paced at real time is a live dictation: it must be read to its end, however
     * long it lasts, and answered with one result that keeps the speech on both sides of
     * the pause.
     */
    static void runCallerAudio(Instrumentation test, int minutes, int pace, int pauseSeconds) {
        FileApiDeviceTest fixture = new FileApiDeviceTest(test);
        int code = Activity.RESULT_OK;
        try {
            fixture.callerAudio(minutes, pace, pauseSeconds);
            fixture.report.putString("status", "PASS");
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            fixture.report.putString("status", "FAIL");
            fixture.report.putString("failure", error.toString());
        } finally {
            fixture.close();
        }
        test.finish(code, fixture.report);
    }

    private void callerAudio(int minutes, int pace, int pauseSeconds) throws Exception {
        check(directory.isDirectory() || directory.mkdirs(), "fixture directory");
        byte[] clip = pcm(copyAsset("file-api-bench.wav"));
        int times = repetitions(clip.length / 2, minutes);
        test.runOnMainSync(() -> recognizer = SpeechRecognizer.createSpeechRecognizer(
                test.getTargetContext(), new ComponentName(test.getTargetContext(), VoiceRecognitionService.class)));
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        Outcome outcome = new Outcome();
        CountDownLatch terminal = new CountDownLatch(1);
        long[] wroteAt = {0};
        long[] written = {0};
        long started = SystemClock.elapsedRealtime();
        test.runOnMainSync(() -> {
            recognizer.setRecognitionListener(listener(outcome, terminal, null));
            recognizer.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT));
        });
        // The recognizer parcels the read end asynchronously; close ours only once the
        // provider holds its own copy (ready) or the request ended.
        long readyDeadline = SystemClock.elapsedRealtime() + 30_000;
        while (!outcome.ready && terminal.getCount() > 0 && SystemClock.elapsedRealtime() < readyDeadline) {
            SystemClock.sleep(10);
        }
        pipe[0].close();
        Thread feeder = new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                long t0 = SystemClock.elapsedRealtime();
                byte[] quiet = new byte[3200];
                for (int i = 0; i < times && terminal.getCount() > 0; i++) {
                    // Silence is still PCM: 100 ms buffers of zeros, as a live recorder sends.
                    for (int n = 0; i == times / 2 && n < pauseSeconds * 10 && terminal.getCount() > 0; n++) {
                        out.write(quiet);
                        written[0] += quiet.length;
                        pace(t0, written[0], pace);
                    }
                    // Speech in the same 100 ms buffers: a whole clip written at once and then
                    // paced would leave the pipe quiet for longer than the idle limit.
                    for (int offset = 0; offset < clip.length && terminal.getCount() > 0; offset += 3200) {
                        int length = Math.min(3200, clip.length - offset);
                        out.write(clip, offset, length);
                        written[0] += length;
                        pace(t0, written[0], pace);
                    }
                }
            } catch (Exception closedByProvider) {
                // EPIPE: the provider stopped reading.
            }
            wroteAt[0] = SystemClock.elapsedRealtime();
        }, "caller-audio-long");
        feeder.start();
        check(terminal.await(60, TimeUnit.MINUTES), "caller audio timed out");
        feeder.join(10_000);
        report.putLong("caller_minutes", minutes);
        report.putLong("caller_pace", pace);
        report.putLong("caller_error", outcome.error);
        report.putLong("caller_bytes_written", written[0]);
        long total = (long) clip.length * times + pauseSeconds * 32000L;
        long countries = count(words(outcome.text), "country");
        report.putLong("caller_pause_seconds", pauseSeconds);
        report.putLong("caller_bytes_total", total);
        report.putLong("caller_write_ms", wroteAt[0] - started);
        report.putLong("caller_result_ms", SystemClock.elapsedRealtime() - started);
        report.putLong("caller_result_after_eof_ms", SystemClock.elapsedRealtime() - wroteAt[0]);
        report.putLong("caller_results", outcome.results);
        report.putLong("caller_country_count", countries);
        report.putLong("caller_expected_count", 2L * times);
        if (pace == 1) {
            check(written[0] == total, "live stream was not read to its end");
            check(outcome.error == 0 && outcome.results == 1, "live stream did not end with one result");
            // The fixture repeats one clip, and a live window ends at a pause about one clip
            // long: the join of two windows then finds the same words a clip earlier and can
            // replace a whole clip, so the repeat count measures the fixture, not lost audio.
            // It is reported; a host check with distinct speech covers the text.
            check(countries >= 2, "live stream produced no recognizable speech");
            check(SystemClock.elapsedRealtime() - wroteAt[0] <= 30_000, "live stream result came late");
        }
    }

    private static void pace(long startedAt, long writtenBytes, int pace) {
        if (pace <= 0) return;
        long wait = startedAt + writtenBytes * 1000L / 32000 / pace - SystemClock.elapsedRealtime();
        if (wait > 0) SystemClock.sleep(wait);
    }

    private void runAll(int longMinutes) throws Exception {
        check(directory.isDirectory() || directory.mkdirs(), "fixture directory");
        File bench = copyAsset("file-api-bench.wav");
        File text = write("file-api-not-audio.wav", "not audio".getBytes(StandardCharsets.UTF_8));
        File silence = writeWav("file-api-silence.wav", new byte[5 * 16000 * 2], 1);
        File output = write("file-api-output.txt", "stale content that must disappear".getBytes(StandardCharsets.UTF_8));
        test.runOnMainSync(() -> recognizer = SpeechRecognizer.createSpeechRecognizer(
                test.getTargetContext(), new ComponentName(test.getTargetContext(), VoiceRecognitionService.class)));

        // Malformed requests are refused before any model or provider work.
        expectError(request(Uri.fromFile(bench), null, false), SpeechRecognizer.ERROR_CLIENT, "file Uri");
        expectError(request(uri(bench), null, true), SpeechRecognizer.ERROR_CLIENT, "two audio sources");
        Intent badOutput = request(uri(bench), null, false)
                .putExtra(FileTranscriptionContract.EXTRA_OUTPUT_URI, "content://not-a-uri");
        expectError(badOutput, SpeechRecognizer.ERROR_CLIENT, "string output extra");

        boolean model = SpeechModelInventory.hasUsableModel(test.getTargetContext().getFilesDir(),
                BuildConfig.HAS_BUNDLED_MODEL);
        report.putBoolean("model_installed", model);
        if (!model) {
            expectError(request(uri(bench), null, false),
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, "file without model");
            checkCallerAudioWithoutModel();
            report.putString("checks", "admission, no-model errors, rejection did not detach caller audio");
            return;
        }

        expectError(request(uri(new File(directory, "file-api-missing.wav")), null, false),
                SpeechRecognizer.ERROR_CLIENT, "unreadable Uri");
        expectError(request(uri(text), null, false), SpeechRecognizer.ERROR_AUDIO, "undecodable");
        expectError(request(uri(silence), null, false), SpeechRecognizer.ERROR_NO_MATCH, "silence");

        long started = SystemClock.elapsedRealtime();
        Outcome benchResult = recognize(request(uri(bench), uri(output), false), 120);
        check(benchResult.error == 0, "bench error " + benchResult.error);
        check(words(benchResult.text).endsWith("for your country"), "bench lost its tail");
        String written = new String(Files.readAllBytes(output.toPath()), StandardCharsets.UTF_8);
        check(written.equals(benchResult.text), "output document differs from onResults");
        check(benchResult.ready && benchResult.endOfSpeech, "ready/end callbacks missing");
        report.putLong("bench_ms", SystemClock.elapsedRealtime() - started);

        // Cancel stops a long job promptly and leaves the service ready for the next one.
        File longFile = longMinutes > 0 ? repeatedWav("file-api-long.wav", bench, longMinutes) : null;
        if (longFile != null) {
            CountDownLatch any = new CountDownLatch(1);
            test.runOnMainSync(() -> {
                recognizer.setRecognitionListener(listener(new Outcome(), any, null));
                recognizer.startListening(request(uri(longFile), null, false));
            });
            SystemClock.sleep(4000);
            test.runOnMainSync(() -> recognizer.cancel());
            check(!any.await(5, TimeUnit.SECONDS), "callback after cancel");
            long next = SystemClock.elapsedRealtime();
            Outcome after = recognize(request(uri(bench), null, false), 120);
            check(after.error == 0 && words(after.text).endsWith("for your country"),
                    "request after cancel failed: " + after.error);
            report.putLong("after_cancel_bench_ms", SystemClock.elapsedRealtime() - next);

            long longStart = SystemClock.elapsedRealtime();
            Outcome longResult = recognize(request(uri(longFile), null, false), 60 * 60);
            check(longResult.error == 0, "long file error " + longResult.error);
            int repeats = count(words(longResult.text), "country");
            // The public clip says "country" twice; the file holds whole repetitions.
            int expected = 2 * repetitions(pcmSamples(bench), longMinutes);
            report.putLong("long_file_minutes", longMinutes);
            report.putLong("long_file_ms", SystemClock.elapsedRealtime() - longStart);
            report.putLong("long_file_chars", longResult.text.length());
            report.putLong("long_file_country_count", repeats);
            report.putLong("long_file_expected_repeats", expected);
            // Every repetition must survive windowing without boundary duplication; allow
            // a few model slips either way.
            check(repeats >= expected * 9 / 10 && repeats <= expected + expected / 20 + 1,
                    "long file windowing: " + repeats + "/" + expected);
        }

        report.putString("completed_stage", "file-service-checks");
        test.sendStatus(0, new Bundle(report));
        Activity requestForeground = test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            String requestId = java.util.UUID.randomUUID().toString();
            // A real distinct-UID caller; no dependency on classes removed by app shrinking.
            test.getTargetContext().startActivity(new Intent().setComponent(new ComponentName(
                    test.getContext().getPackageName(), ContractResultHostActivity.class.getName()))
                    .putExtra("request_id", requestId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            org.json.JSONObject returned = null;
            long deadline = SystemClock.elapsedRealtime() + 120000;
            while (SystemClock.elapsedRealtime() < deadline) {
                try (InputStream input = test.getTargetContext().getContentResolver().openInputStream(ContractFixtureProvider.uri("report.json"))) {
                    if (input != null) returned = new org.json.JSONObject(new String(readAll(input), StandardCharsets.UTF_8));
                } catch (Exception pending) { SystemClock.sleep(100); continue; }
                if (returned != null && requestId.equals(returned.optString("request_id"))) break;
                returned = null; SystemClock.sleep(100);
            }
            check(returned != null, "activity result timed out");
            check(returned.getInt("result_code") == Activity.RESULT_OK, "activity result code " + returned.optInt("result_code"));
            org.json.JSONArray returnedText = returned.getJSONArray("results");
            check(returnedText.length() == 1, "EXTRA_RESULTS missing");
            String returnedTranscript = returnedText.getString(0);
            check(words(returnedTranscript).endsWith("for your country"), "activity transcript lost tail");
            try (InputStream input = test.getTargetContext().getContentResolver().openInputStream(ContractFixtureProvider.uri("output.txt"))) {
                check(input != null && new String(readAll(input), StandardCharsets.UTF_8).equals(returnedTranscript), "activity output document differs");
            }
        } finally {
            test.runOnMainSync(requestForeground::finish);
            test.waitForIdleSync();
        }
        report.putString("checks", "admission, unreadable/undecodable/silence errors, bench+output, "
                + (longFile != null ? "cancel+reuse, long file, " : "") + "activity result+output");
    }

    private static byte[] readAll(InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] block = new byte[8192]; int count;
        while ((count = input.read(block)) != -1) {
            if (output.size() + count > 1048576) throw new java.io.IOException("Fixture response too large");
            output.write(block, 0, count);
        }
        return output.toByteArray();
    }

    private void checkCallerAudioWithoutModel() throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
        try (ParcelFileDescriptor read = pipe[0]; ParcelFileDescriptor write = pipe[1]) {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read);
            expectError(intent, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, "caller audio without model");
            // The pipe reports detach independently of copies the framework still holds.
            // Read the service's status before closing the test's own read descriptor.
            write.checkError();
        }
    }

    private void close() {
        if (recognizer != null) {
            test.runOnMainSync(() -> { recognizer.cancel(); recognizer.destroy(); });
            test.waitForIdleSync();
        }
        File[] files = directory.listFiles((dir, name) -> name.startsWith("file-api-"));
        if (files != null) for (File file : files) file.delete();
    }

    // --- Requests ---------------------------------------------------------------------------

    private Intent request(Uri audio, Uri output, boolean withCallerAudio) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(FileTranscriptionContract.EXTRA_AUDIO_URI, audio);
        if (output != null) intent.putExtra(FileTranscriptionContract.EXTRA_OUTPUT_URI, output);
        if (withCallerAudio) {
            try {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                pipe[1].close();
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        }
        return intent;
    }

    private static final class Outcome {
        volatile String text;
        volatile int error = TIMEOUT_CODE;
        volatile boolean ready, endOfSpeech;
        volatile int results;
    }

    private RecognitionListener listener(Outcome outcome, CountDownLatch terminal, CountDownLatch any) {
        return new RecognitionListener() {
            public void onReadyForSpeech(Bundle b) { outcome.ready = true; }
            public void onBeginningOfSpeech() {}
            public void onRmsChanged(float f) {}
            public void onBufferReceived(byte[] b) {}
            public void onEndOfSpeech() { outcome.endOfSpeech = true; }
            public void onPartialResults(Bundle b) {}
            public void onEvent(int i, Bundle b) {}
            public void onError(int code) { outcome.error = code; terminal.countDown(); }
            public void onResults(Bundle result) {
                ArrayList<String> hypotheses = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                outcome.text = hypotheses == null || hypotheses.isEmpty() ? "" : hypotheses.get(0);
                outcome.error = 0;
                outcome.results++;
                terminal.countDown();
            }
        };
    }

    private Outcome recognize(Intent intent, int timeoutSeconds) throws InterruptedException {
        Outcome outcome = new Outcome();
        CountDownLatch terminal = new CountDownLatch(1);
        test.runOnMainSync(() -> {
            recognizer.setRecognitionListener(listener(outcome, terminal, null));
            recognizer.startListening(intent);
        });
        if (!terminal.await(timeoutSeconds, TimeUnit.SECONDS)) {
            test.runOnMainSync(() -> recognizer.cancel());
        }
        test.waitForIdleSync();
        return outcome;
    }

    private void expectError(Intent intent, int expected, String label) throws InterruptedException {
        Outcome outcome = recognize(intent, 60);
        check(outcome.error == expected, label + ": error " + outcome.error + " expected " + expected);
    }

    // --- Fixtures ---------------------------------------------------------------------------

    private Uri uri(File file) {
        return new Uri.Builder().scheme("content")
                .authority(test.getTargetContext().getPackageName() + ".fileprovider")
                .appendPath("diagnostic_exports").appendPath(file.getName()).build();
    }

    private File copyAsset(String name) throws Exception {
        File file = new File(directory, name);
        try (InputStream input = test.getTargetContext().getAssets().open("bench.wav")) {
            Files.copy(input, file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }

    private File write(String name, byte[] bytes) throws Exception {
        File file = new File(directory, name);
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** PCM16 mono 16 kHz WAV from {@code pcm} repeated {@code times}, written block-wise. */
    private File writeWav(String name, byte[] pcm, int times) throws Exception {
        File file = new File(directory, name);
        long data = (long) pcm.length * times;
        try (OutputStream out = new java.io.BufferedOutputStream(new FileOutputStream(file), 1 << 16)) {
            out.write(new byte[] {'R', 'I', 'F', 'F'});
            le32(out, 36 + data);
            out.write(new byte[] {'W', 'A', 'V', 'E', 'f', 'm', 't', ' '});
            le32(out, 16); le16(out, 1); le16(out, 1); le32(out, 16000); le32(out, 32000);
            le16(out, 2); le16(out, 16);
            out.write(new byte[] {'d', 'a', 't', 'a'});
            le32(out, data);
            for (int i = 0; i < times; i++) out.write(pcm);
        }
        return file;
    }

    private File repeatedWav(String name, File bench, int minutes) throws Exception {
        byte[] pcm = pcm(bench);
        return writeWav(name, pcm, repetitions(pcm.length / 2, minutes));
    }

    private static int repetitions(int clipSamples, int minutes) {
        return (int) Math.ceil(minutes * 60.0 * 16000 / clipSamples);
    }

    private int pcmSamples(File bench) throws Exception {
        return pcm(bench).length / 2;
    }

    /** The packaged benchmark's data chunk (PCM16 mono 16 kHz, checked by CallerAudioProviderDeviceTest). */
    private static byte[] pcm(File wavFile) throws Exception {
        byte[] wav = Files.readAllBytes(wavFile.toPath());
        int offset = 12;
        while (offset + 8 <= wav.length) {
            int n = (wav[offset + 4] & 255) | ((wav[offset + 5] & 255) << 8)
                    | ((wav[offset + 6] & 255) << 16) | ((wav[offset + 7] & 255) << 24);
            if (wav[offset] == 'd' && wav[offset + 1] == 'a' && wav[offset + 2] == 't' && wav[offset + 3] == 'a') {
                return java.util.Arrays.copyOfRange(wav, offset + 8, offset + 8 + n);
            }
            offset += 8 + n + (n & 1);
        }
        throw new AssertionError("benchmark data chunk missing");
    }

    private static void le16(OutputStream out, int v) throws java.io.IOException {
        out.write(v & 255); out.write((v >> 8) & 255);
    }

    private static void le32(OutputStream out, long v) throws java.io.IOException {
        for (int i = 0; i < 4; i++) out.write((int) (v >> (8 * i)) & 255);
    }

    private static String words(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", " ").trim();
    }

    private static int count(String haystack, String word) {
        int n = 0;
        for (String w : haystack.split(" ")) if (w.equals(word)) n++;
        return n;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
