package dev.notune.transcribe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual JNI capture and microphone FGS with explicitly simulated editor lifecycle.
 * No system keyboard/default setting or screen-lock setting is modified. */
final class ImeContinuityDeviceTest {
    public static final class ProbeIme extends RustInputMethodService {
        volatile int levels;
        volatile String error;
        volatile String modelStatus;
        final AtomicInteger errors = new AtomicInteger();
        final EditorInfo editor = new EditorInfo();
        InputConnection connection;
        void attach(Context context) { attachBaseContext(context); }
        @Override public EditorInfo getCurrentInputEditorInfo() { return editor; }
        @Override public InputConnection getCurrentInputConnection() { return connection; }
        @Override public void onAudioLevel(float level) { levels++; super.onAudioLevel(level); }
        @Override public void onStatusUpdate(String status) {
            if ("Waiting for model...".equals(status) || NativeStatus.isLoading(status) || "Ready".equals(status)) {
                modelStatus = status;
            }
            if (NativeStatus.isError(status)) {
                error = status;
                errors.incrementAndGet();
            }
            super.onStatusUpdate(status);
        }
    }
    private static Field field(String name) throws Exception {
        Field f = RustInputMethodService.class.getDeclaredField(name); f.setAccessible(true); return f;
    }
    private static void call(ProbeIme ime, String name) throws Exception {
        Method m = RustInputMethodService.class.getDeclaredMethod(name); m.setAccessible(true); m.invoke(ime);
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    /** A cold, model-free app records until Stop; failed model access may only end a stopped request. */
    static void runColdStart(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        check(context.getPackageName().equals("app.offlinespeechtotext.validation")
                && !BuildConfig.HAS_BUNDLED_MODEL, "Requires the isolated unbundled validation package");
        check(context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED, "Validation microphone permission missing");
        File files = context.getFilesDir();
        File[] models = new File(files, "models").listFiles(path -> path.isFile());
        check(!new File(files, "active_model").exists() && (models == null || models.length == 0),
                "Cold capture fixture requires an empty model inventory");
        check(!new File(files, "auto_stop").exists() && !new File(files, "pause_audio").exists(),
                "Cold capture fixture requires fresh recording settings");
        coldKeyboard(test, context);
        coldPopup(test, context);
    }

    private static void coldKeyboard(Instrumentation test, Context context) throws Exception {
        Activity foreground = test.startActivitySync(new Intent(context, ModelsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        ProbeIme ime = new ProbeIme();
        try {
            test.runOnMainSync(() -> {
                try {
                    ime.attach(context);
                    ime.onCreate();
                    ime.editor.packageName = context.getPackageName();
                    ime.editor.inputType = InputType.TYPE_CLASS_TEXT;
                    ime.connection = new BaseInputConnection(new View(foreground), false);
                    field("windowVisible").setBoolean(ime, true);
                    field("inputActive").setBoolean(ime, true);
                    field("editorSafeForDictation").setBoolean(ime, true);
                    Method begin = RustInputMethodService.class.getDeclaredMethod("beginRecording", InputConnection.class);
                    begin.setAccessible(true);
                    begin.invoke(ime, ime.connection);
                } catch (Exception failure) { throw new AssertionError(failure); }
            });
            long deadline = SystemClock.elapsedRealtime() + 10_000L;
            while (ime.levels == 0 && ime.error == null && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(50L);
            }
            check(ime.modelStatus == null && ime.error == null && ime.levels > 0,
                    "Cold keyboard warmup reached the mic UI or capture did not start: " + ime.error);
            Method stop = RustInputMethodService.class.getDeclaredMethod("stopForResult", boolean.class, boolean.class);
            stop.setAccessible(true);
            Method pause = RustInputMethodService.class.getDeclaredMethod("setRecordingPaused", boolean.class);
            pause.setAccessible(true);
            test.runOnMainSync(() -> {
                try {
                    check(field("isRecording").getBoolean(ime), "Keyboard looked idle during active capture");
                    stop.invoke(ime, false, false);
                    check(Boolean.FALSE.equals(pause.invoke(ime, true)), "Keyboard kept native capture after Stop");
                } catch (Exception failure) { throw new AssertionError(failure); }
            });
            deadline = SystemClock.elapsedRealtime() + 10_000L;
            while (ime.error == null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50L);
            check(isMissingModel(ime.error), "Keyboard did not deliver the stopped request's model error: " + ime.error);
            test.waitForIdleSync();
            check(ime.errors.get() == 1, "Keyboard delivered duplicate capture errors");
        } finally {
            test.runOnMainSync(() -> {
                try { call(ime, "cancelRecording"); call(ime, "endKeepAlive"); ime.onDestroy(); }
                catch (Exception failure) { throw new AssertionError(failure); }
                finally { foreground.finish(); }
            });
            test.waitForIdleSync();
        }
    }

    private static void coldPopup(Instrumentation test, Context context) throws Exception {
        RecognizeActivity popup = (RecognizeActivity) test.startActivitySync(new Intent(context, RecognizeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        TextView status = popup.findViewById(R.id.txt_status);
        View ring = popup.findViewById(R.id.mic_processing_ring);
        View switchMic = popup.findViewById(R.id.btn_mic_source);
        MicLevelView levels = popup.findViewById(R.id.mic_level);
        Field target = MicLevelView.class.getDeclaredField("target");
        target.setAccessible(true);
        AtomicInteger errors = new AtomicInteger();
        boolean[] recorded = {false};
        String[] shown = {""};
        try {
            test.runOnMainSync(() -> status.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    if (NativeStatus.isError(s.toString())) errors.incrementAndGet();
                }
                @Override public void afterTextChanged(Editable s) {}
            }));
            long deadline = SystemClock.elapsedRealtime() + 10_000L;
            do {
                test.runOnMainSync(() -> {
                    shown[0] = status.getText().toString();
                    check(!NativeStatus.isError(shown[0]) && !"Waiting for model...".equals(shown[0])
                            && ring.getVisibility() == View.GONE,
                            "Cold popup warmup entered processing during capture: " + shown[0]);
                    try { recorded[0] = target.getFloat(levels) > 0f; }
                    catch (IllegalAccessException failure) { throw new AssertionError(failure); }
                });
                if (!recorded[0]) SystemClock.sleep(50L);
            } while (!recorded[0] && SystemClock.elapsedRealtime() < deadline);
            check(recorded[0], "Cold popup did not start actual capture after keyboard Stop");
            test.runOnMainSync(() -> {
                if (BluetoothMicRoute.isBluetoothMicAvailable(popup)) {
                    check(switchMic != null && switchMic.isShown(), "Cold popup hid the available microphone switch");
                }
                check(popup.findViewById(R.id.root).performClick(), "Cannot stop popup capture");
            });
            deadline = SystemClock.elapsedRealtime() + 10_000L;
            do {
                test.runOnMainSync(() -> shown[0] = status.getText().toString());
                if (NativeStatus.isError(shown[0])) break;
                SystemClock.sleep(50L);
            } while (SystemClock.elapsedRealtime() < deadline);
            check(isMissingModel(shown[0]) && errors.get() == 1,
                    "Popup did not deliver exactly one stopped-request model error: " + shown[0]);
            test.runOnMainSync(() -> check(ring.getVisibility() == View.GONE, "Popup still showed processing after error"));
        } finally {
            test.runOnMainSync(popup::finish);
            test.waitForIdleSync();
        }
    }

    private static boolean isMissingModel(String status) {
        return NativeStatus.isError(status) && status.contains("No speech model installed");
    }

    static void run(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        check(context.getPackageName().equals("app.offlinespeechtotext.validation"), "validation only");
        Activity foreground = test.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        ProbeIme ime = new ProbeIme();
        final ImeKeepAliveState[] state = new ImeKeepAliveState[1];
        try {
            test.runOnMainSync(() -> {
                try {
                    ime.attach(context); ime.onCreate();
                    ime.editor.packageName = context.getPackageName();
                    ime.editor.inputType = InputType.TYPE_CLASS_TEXT;
                    ime.connection = new BaseInputConnection(new View(foreground), false);
                    field("windowVisible").setBoolean(ime, true);
                    field("inputActive").setBoolean(ime, true);
                    field("editorSafeForDictation").setBoolean(ime, true);
                    ((ImeRecordingSession) field("recordingSession").get(ime))
                            .begin(ime.connection, 1, context.getPackageName());
                    Method update = RustInputMethodService.class.getDeclaredMethod("updateRecordButtonUI", boolean.class);
                    update.setAccessible(true); update.invoke(ime, true);
                    Method start = RustInputMethodService.class.getDeclaredMethod(
                            "startRecording", boolean.class, int.class, long.class);
                    start.setAccessible(true); start.invoke(ime, false, 2000, 0L);
                    call(ime, "beginKeepAlive");
                    state[0] = (ImeKeepAliveState) field("keepAlive").get(ime);
                } catch (Exception e) { throw new AssertionError(e); }
            });
            long end = SystemClock.elapsedRealtime() + 20_000;
            boolean[] ready = {false};
            while (SystemClock.elapsedRealtime() < end) {
                test.runOnMainSync(() -> ready[0] = state[0].ready());
                if (ready[0] && ime.levels > 0) break;
                if (ime.error != null) throw new AssertionError("capture startup failed");
                SystemClock.sleep(50);
            }
            check(ready[0] && ime.levels > 0, "foreground promotion or actual input not ready");
            int before = ime.levels;
            test.runOnMainSync(() -> { ime.onWindowHidden(); ime.onFinishInput(); });
            SystemClock.sleep(1800);
            check(ime.levels > before && ime.error == null, "capture stopped during simulated hide/finish");
            android.app.PendingIntent stop = null;
            for (android.service.notification.StatusBarNotification notification : context
                    .getSystemService(android.app.NotificationManager.class).getActiveNotifications()) {
                if (notification.getId() == 4107) {
                    check(notification.getNotification().actions != null
                            && notification.getNotification().actions.length == 1, "Stop action missing");
                    stop = notification.getNotification().actions[0].actionIntent;
                }
            }
            check(stop != null, "dictation notification missing");
            stop.send();
            boolean[] stopped = {false};
            end = SystemClock.elapsedRealtime() + 5000;
            while (SystemClock.elapsedRealtime() < end) {
                test.runOnMainSync(() -> {
                    try { stopped[0] = !field("isRecording").getBoolean(ime) && !state[0].pending(); }
                    catch (Exception e) { throw new AssertionError(e); }
                });
                if (stopped[0]) break;
                SystemClock.sleep(50);
            }
            check(stopped[0], "notification Stop did not retire capture/service");
            end = SystemClock.elapsedRealtime() + 5000;
            boolean retired = false;
            while (SystemClock.elapsedRealtime() < end) {
                boolean notificationPresent = false;
                for (android.service.notification.StatusBarNotification notification : context
                        .getSystemService(android.app.NotificationManager.class).getActiveNotifications()) {
                    if (notification.getId() == 4107) notificationPresent = true;
                }
                Field active = ImeDictationService.class.getDeclaredField("active");
                active.setAccessible(true);
                boolean[] servicePresent = {false};
                test.runOnMainSync(() -> {
                    try { servicePresent[0] = active.get(null) != null; }
                    catch (Exception e) { throw new AssertionError(e); }
                });
                if (!notificationPresent && !servicePresent[0]) { retired = true; break; }
                SystemClock.sleep(50);
            }
            check(retired, "actual foreground service or notification retained after Stop");
            test.runOnMainSync(() -> {
                try {
                    check(!state[0].pending(), "microphone service retained during inference");
                } catch (Exception e) { throw new AssertionError(e); }
            });
            // Captured ambient audio is not transcribed into or exported from a personal editor.
            // Stop above exercises the real native capture-to-inference handoff; no text is collected.
        } finally {
            test.runOnMainSync(() -> {
                try { call(ime, "cancelRecording"); call(ime, "endKeepAlive"); ime.onDestroy(); }
                catch (Exception e) { throw new AssertionError(e); }
                finally { foreground.finish(); }
            });
            test.waitForIdleSync();
        }
    }
}
