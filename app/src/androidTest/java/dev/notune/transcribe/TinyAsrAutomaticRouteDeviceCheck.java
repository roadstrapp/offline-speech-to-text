package dev.notune.transcribe;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.net.TrafficStats;
import android.os.Process;
import android.os.SystemClock;
import android.speech.SpeechRecognizer;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Exercises public recognition requests with the retained EN/DE activation and no language override. */
final class TinyAsrAutomaticRouteDeviceCheck {
    static final String ENGLISH_SHA256 = "59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e";
    private static final int PCM_BYTES_PER_SECOND = 32000;
    private static final byte[] GAP = new byte[PCM_BYTES_PER_SECOND * 600 / 1000];
    private static final Pattern ANCHOR = Pattern.compile("\\b(for your country|wasser)\\b");

    private enum Input { CALLER_BURST, CALLER_LIVE, FILE }

    private TinyAsrAutomaticRouteDeviceCheck() {}

    static JSONObject run(Instrumentation test, long revision) throws Exception {
        byte[] english = CallerAudioProviderDeviceTest.verifiedTinyAsrPcm(test.getTargetContext(),
                "bench.wav", ENGLISH_SHA256);
        byte[] german = CallerAudioProviderDeviceTest.germanTinyAsrPcm(test);
        Context target = test.getTargetContext();
        File files = target.getFilesDir();
        int uid = Process.myUid();
        long tx = TrafficStats.getUidTxBytes(uid);
        long rx = TrafficStats.getUidRxBytes(uid);
        require(tx >= 0 && rx >= 0, "App network accounting is unavailable");

        SpeechRecognizer[] recognizer = new SpeechRecognizer[1];
        test.runOnMainSync(() -> recognizer[0] = SpeechRecognizer.createSpeechRecognizer(
                target, new ComponentName(target, VoiceRecognitionService.class)));
        try {
            JSONObject routes = new JSONObject();
            byte[] englishFirst = join(english, english, english, german);
            // Opposite majorities inside one native window distinguish segment language routing
            // from choosing one language for every sentence. Keep the recognizer warm across requests.
            routes.put("caller_en_de", checkRoute(test, recognizer[0], files, revision,
                    "caller_en_de", Input.CALLER_BURST, englishFirst, "eg", 2, 1));
            routes.put("caller_de_en", checkRoute(test, recognizer[0], files, revision,
                    "caller_de_en", Input.CALLER_BURST, join(german, german, german, english), "ge", 1, 2));
            routes.put("caller_en_control", checkRoute(test, recognizer[0], files, revision,
                    "caller_en_control", Input.CALLER_BURST, join(english, english, english), "e", 2, 0));
            routes.put("caller_de_control", checkRoute(test, recognizer[0], files, revision,
                    "caller_de_control", Input.CALLER_BURST, join(german, german, german), "g", 0, 2));
            routes.put("file_en_de_en", checkRoute(test, recognizer[0], files, revision,
                    "file_en_de_en", Input.FILE, join(english, english, english, german, german, english), "ege", 3, 2));
            routes.put("caller_live_en_de", checkRoute(test, recognizer[0], files, revision,
                    "caller_live_en_de", Input.CALLER_LIVE, englishFirst, "eg", 3, 1));
            require(tx == TrafficStats.getUidTxBytes(uid) && rx == TrafficStats.getUidRxBytes(uid),
                    "Automatic TinyASR changed app network counters");
            return routes;
        } finally {
            test.runOnMainSync(() -> {
                recognizer[0].cancel();
                recognizer[0].destroy();
            });
            test.waitForIdleSync();
        }
    }

    private static JSONObject checkRoute(Instrumentation test, SpeechRecognizer recognizer, File files,
            long revision, String label, Input input, byte[] pcm, String order, int english, int german)
            throws Exception {
        long duration = pcm.length * 1000L / PCM_BYTES_PER_SECOND;
        require(input == Input.FILE ? duration > 60_000 : duration < 60_000,
                label + " does not cover its duration range");
        require(SelectionRevision.read(files).revision == revision, label + " started at a different revision");
        JSONObject evidence = new JSONObject();
        long start = SystemClock.elapsedRealtime();
        String transcript;
        if (input == Input.FILE) {
            transcript = FileApiDeviceTest.recognizeTinyAsrAutomatic(test, recognizer, pcm, 180);
        } else {
            boolean live = input == Input.CALLER_LIVE;
            CallerAudioProviderDeviceTest.Outcome outcome =
                    CallerAudioProviderDeviceTest.recognizeTinyAsrAutomatic(test, recognizer, pcm, live, 120);
            require(!live || outcome.readyToEndMs >= duration, "Live fixture wrote faster than capture");
            transcript = outcome.text;
            evidence.put("start_to_ready_ms", outcome.startToReadyMs).put("ready_to_eof_ms", outcome.readyToEndMs)
                    .put("eof_to_result_ms", outcome.endToResultMs);
        }
        long elapsed = SystemClock.elapsedRealtime() - start;
        require(NativeSelectionBridge.isLoaded(files, revision), label + " did not use the committed revision");
        Anchors observed = anchors(transcript);
        boolean correctCounts = input == Input.CALLER_LIVE
                ? observed.english == english && observed.german == german
                : observed.english >= english && observed.german >= german;
        require(observed.sequence.equals(order) && correctCounts,
                label + " expected language order " + order + " and " + english + "/" + german
                        + " EN/DE anchors, got " + observed.sequence + " with " + observed.english + "/"
                        + observed.german);
        return evidence.put("duration_ms", duration).put("english_anchors", observed.english)
                .put("german_anchors", observed.german).put("language_order", observed.sequence)
                .put("elapsed_ms", elapsed);
    }

    static byte[] join(byte[]... clips) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] clip : clips) {
            if (output.size() > 0) output.write(GAP);
            output.write(clip);
        }
        return output.toByteArray();
    }

    static Anchors anchors(String transcript) {
        // The pinned utterances each say their respective anchor once.
        Matcher matcher = ANCHOR.matcher(transcript.toLowerCase(Locale.ROOT).replaceAll("\\s+", " "));
        StringBuilder sequence = new StringBuilder();
        int english = 0;
        int german = 0;
        while (matcher.find()) {
            char language;
            if (matcher.group(1).equals("for your country")) {
                english++;
                language = 'e';
            } else {
                german++;
                language = 'g';
            }
            if (sequence.length() == 0 || sequence.charAt(sequence.length() - 1) != language) {
                sequence.append(language);
            }
        }
        return new Anchors(sequence.toString(), english, german);
    }

    static final class Anchors {
        final String sequence;
        final int english;
        final int german;

        Anchors(String sequence, int english, int german) {
            this.sequence = sequence;
            this.english = english;
            this.german = german;
        }
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
