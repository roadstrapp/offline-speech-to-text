package dev.notune.transcribe;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.TrafficStats;
import android.os.Process;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional physical speaker-to-mic replay through the Home dictation popup. */
final class TinyAsrAcousticDeviceCheck {
    private static final int RATE = 16000;
    private static final int FRAME_BYTES = 2;
    private static final Pattern APP_TIMING = Pattern.compile(
            "^(\\d+) timing process=app,audio_ms=(\\d+),duration_ms=\\d+,cpu_threads=\\d+$");

    private TinyAsrAcousticDeviceCheck() {}

    static JSONObject run(Instrumentation test, long revision) throws Exception {
        Context target = test.getTargetContext();
        File files = target.getFilesDir();
        require(target.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                "Acoustic fixture microphone permission is missing");
        require(!new File(files, "auto_stop").exists() && !new File(files, "pause_audio").exists()
                && !BluetoothMicRoute.isEnabled(files), "Acoustic fixture must use manual Stop and the phone microphone");
        require(!new File(files, "transcript_diagnostics_lease").exists()
                && !new File(files, "diagnostic_troubleshooting").exists(),
                "Acoustic fixture requires transcript and troubleshooting capture to be disabled");
        AudioManager audio = target.getSystemService(AudioManager.class);
        require(audio != null && !audio.isMicrophoneMute() && audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0,
                "Acoustic capability unavailable with a muted microphone or media stream");
        AudioDeviceInfo speaker = builtInSpeaker(audio);
        byte[] english = CallerAudioProviderDeviceTest.verifiedTinyAsrPcm(target, "bench.wav",
                TinyAsrAutomaticRouteDeviceCheck.ENGLISH_SHA256);
        byte[] german = CallerAudioProviderDeviceTest.germanTinyAsrPcm(test);
        byte[] pcm = TinyAsrAutomaticRouteDeviceCheck.join(english, english, english, german, german, english);
        Field dialogField = MainActivity.class.getDeclaredField("resultDialog");
        dialogField.setAccessible(true);
        Field meterField = MicLevelView.class.getDeclaredField("target");
        meterField.setAccessible(true);

        int uid = Process.myUid();
        long tx = TrafficStats.getUidTxBytes(uid);
        long rx = TrafficStats.getUidRxBytes(uid);
        require(tx >= 0 && rx >= 0, "App network accounting is unavailable");
        boolean diagnosticsEnabled = DiagnosticLog.isEnabled(files);
        DiagnosticLog.setEnabled(files, true);
        Activity home = null;
        Activity popup = null;
        Instrumentation.ActivityMonitor monitor = test.addMonitor(HomeDictationActivity.class.getName(), null, false);
        long began = System.currentTimeMillis();
        try {
            home = test.startActivitySync(new Intent(target, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            View mic = home.findViewById(R.id.home_mic);
            waitForModel(test, files, revision, mic);
            test.runOnMainSync(() -> require(mic.performClick(), "Cannot start Home microphone capture"));
            popup = monitor.waitForActivityWithTimeout(10_000L);
            require(popup != null, "Home microphone popup did not start");
            waitForListening(test, popup);

            long playbackMs = play(test, popup, meterField, speaker, pcm);
            // The speaker and microphone have separate buffers. Leave time to capture the played tail.
            SystemClock.sleep(400L);
            View stop = popup.findViewById(R.id.root);
            long[] stopAt = new long[1];
            test.runOnMainSync(() -> {
                stopAt[0] = SystemClock.elapsedRealtime();
                require(stop.performClick(), "Cannot stop Home microphone capture");
            });
            String result = readResult(test, home, popup, dialogField);
            long stopToResultMs = SystemClock.elapsedRealtime() - stopAt[0];
            TinyAsrAutomaticRouteDeviceCheck.Anchors anchors = TinyAsrAutomaticRouteDeviceCheck.anchors(result);
            require(anchors.sequence.equals("ege") && anchors.english >= 2 && anchors.german >= 1,
                    "Acoustic result missed ordered EN/DE/EN speech, got " + anchors.sequence + " with "
                            + anchors.english + "/" + anchors.german + " anchors");
            long capturedMs = capturedDuration(files, began);
            require(capturedMs > 60_000L && NativeSelectionBridge.isLoaded(files, revision),
                    "Popup did not capture more than one minute at the committed revision, audio_ms=" + capturedMs);
            require(tx == TrafficStats.getUidTxBytes(uid) && rx == TrafficStats.getUidRxBytes(uid),
                    "Acoustic TinyASR changed app network counters");
            return new JSONObject().put("played_frames", pcm.length / FRAME_BYTES).put("playback_ms", playbackMs)
                    .put("recorded_ms", capturedMs).put("recognition_completions", 1).put("language_order", anchors.sequence)
                    .put("english_anchors", anchors.english).put("german_anchors", anchors.german)
                    .put("stop_to_result_ms", stopToResultMs)
                    .put("output_device_type", speaker.getType());
        } finally {
            test.removeMonitor(monitor);
            Activity closingPopup = popup;
            Activity closingHome = home;
            test.runOnMainSync(() -> {
                if (closingPopup != null) closingPopup.finish();
                if (closingHome != null) closingHome.finish();
            });
            test.waitForIdleSync();
            if (!diagnosticsEnabled) DiagnosticLog.setEnabled(files, false);
        }
    }

    private static AudioDeviceInfo builtInSpeaker(AudioManager audio) {
        for (AudioDeviceInfo output : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (output.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return output;
        }
        throw new AssertionError("Acoustic capability unavailable without a built-in playback speaker");
    }

    private static void waitForModel(Instrumentation test, File files, long revision, View mic) {
        boolean[] enabled = new boolean[1];
        long deadline = SystemClock.elapsedRealtime() + 30_000L;
        while (SystemClock.elapsedRealtime() < deadline) {
            test.runOnMainSync(() -> enabled[0] = mic.isEnabled());
            if (enabled[0] && NativeSelectionBridge.isLoaded(files, revision)) return;
            SystemClock.sleep(50L);
        }
        throw new AssertionError("Home microphone is not ready at the committed revision");
    }

    private static void waitForListening(Instrumentation test, Activity popup) {
        TextView status = popup.findViewById(R.id.txt_status);
        boolean[] listening = new boolean[1];
        long deadline = SystemClock.elapsedRealtime() + 10_000L;
        while (SystemClock.elapsedRealtime() < deadline) {
            test.runOnMainSync(() -> {
                String text = status.getText().toString();
                require(!popup.isFinishing() && !NativeStatus.isError(text), "Home microphone could not start");
                listening[0] = "Listening... (Tap to stop)".equals(text);
            });
            if (listening[0]) {
                SystemClock.sleep(400L);
                return;
            }
            SystemClock.sleep(50L);
        }
        throw new AssertionError("Home microphone did not reach Listening before speaker replay");
    }

    private static long play(Instrumentation test, Activity popup, Field meterField,
            AudioDeviceInfo speaker, byte[] pcm) throws Exception {
        int minimumBuffer = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        require(minimumBuffer > 0, "Acoustic capability unavailable at fixture PCM format");
        AudioTrack track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setSampleRate(RATE).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(Math.max(3200, minimumBuffer) * 4).build();
        try {
            require(track.getState() == AudioTrack.STATE_INITIALIZED && track.setPreferredDevice(speaker),
                    "Acoustic capability unavailable on the preferred speaker");
            require(track.setVolume(0.7f) == AudioTrack.SUCCESS, "Cannot set the fixture player volume");
            TextView status = popup.findViewById(R.id.txt_status);
            View ring = popup.findViewById(R.id.mic_processing_ring);
            View meter = popup.findViewById(R.id.mic_level);
            boolean[] micSignal = { false };
            long now = SystemClock.elapsedRealtime();
            long start = now;
            long nextUi = now;
            int offset = 0;
            int frames = pcm.length / FRAME_BYTES;
            track.play();
            while (track.getPlaybackHeadPosition() < frames && now < start + 85_000L) {
                if (offset < pcm.length) {
                    int count = track.write(pcm, offset, Math.min(8192, pcm.length - offset), AudioTrack.WRITE_NON_BLOCKING);
                    require(count >= 0, "Acoustic speaker write failed, code=" + count);
                    offset += count;
                }
                if (now >= nextUi) {
                    if (now - start >= 3000L) {
                        AudioDeviceInfo routed = track.getRoutedDevice();
                        require(routed != null && routed.getId() == speaker.getId(),
                                "Acoustic playback did not use the isolated built-in speaker route");
                    }
                    test.runOnMainSync(() -> {
                        require(!popup.isFinishing() && ring.getVisibility() == View.GONE
                                        && !NativeStatus.isError(status.getText().toString()),
                                "Popup stopped recording before the speaker fixture finished");
                        try { micSignal[0] |= meterField.getFloat(meter) > 0f; }
                        catch (IllegalAccessException failure) { throw new AssertionError(failure); }
                    });
                    nextUi = now + 250L;
                }
                SystemClock.sleep(20L);
                now = SystemClock.elapsedRealtime();
            }
            require(offset == pcm.length && track.getPlaybackHeadPosition() >= frames,
                    "Acoustic speaker did not play all fixture frames");
            require(micSignal[0], "Acoustic microphone meter stayed silent during speaker replay");
            return now - start;
        } finally {
            track.release();
        }
    }

    private static String readResult(Instrumentation test, Activity home, Activity popup, Field dialogField) {
        String[] result = new String[1];
        long deadline = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(3L);
        while (SystemClock.elapsedRealtime() < deadline) {
            test.runOnMainSync(() -> {
                try {
                    Dialog dialog = (Dialog) dialogField.get(home);
                    if (dialog != null && dialog.isShowing()) {
                        TextView text = dialog.findViewById(android.R.id.message);
                        if (text != null) result[0] = text.getText().toString();
                    }
                    if (result[0] == null && !popup.isDestroyed()) {
                        TextView status = popup.findViewById(R.id.txt_status);
                        require(!NativeStatus.isError(status.getText().toString()), "Acoustic popup transcription failed");
                    }
                } catch (IllegalAccessException failure) { throw new AssertionError(failure); }
            });
            if (result[0] != null) return result[0];
            SystemClock.sleep(100L);
        }
        throw new AssertionError("Acoustic popup did not return a transcript to Home");
    }

    private static long capturedDuration(File files, long began) throws Exception {
        long audioMs = -1;
        for (String line : new String(DiagnosticLog.snapshot(files), StandardCharsets.UTF_8).split("\n")) {
            Matcher match = APP_TIMING.matcher(line);
            if (match.matches() && Long.parseLong(match.group(1)) >= began) {
                require(audioMs < 0, "Acoustic popup delivered duplicate native completions");
                audioMs = Long.parseLong(match.group(2));
            }
        }
        return audioMs;
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
