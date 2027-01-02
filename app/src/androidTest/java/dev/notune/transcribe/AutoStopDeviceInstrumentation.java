package dev.notune.transcribe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Spinner;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.textfield.TextInputLayout;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Release-APK checks using isolated fixtures for app data. */
public final class AutoStopDeviceInstrumentation extends Instrumentation {
    private Activity current;
    private boolean failFixture;
    private boolean callerAudio;
    private boolean fileDecoder;
    private boolean modelFixture;
    private boolean fileTranscription;
    private boolean preparedWindows;
    private String qualificationModel;
    private boolean qualificationBilingual;
    private boolean installedModelsUi;
    private boolean tinyAsrLanguageSetupUi;
    private boolean qualifyPrepared;
    private boolean donationUi;
    private boolean redesignUi;
    private boolean correctionGroups;
    private boolean correctionsAudio;
    private boolean fillerWords;
    private boolean languagePack;
    private boolean languagePackAudio;
    private boolean seedUiUpgrade;
    private String releaseRecovery;
    private boolean captureCapability;
    private boolean qualifySetup;
    private boolean callerAudioOnly;
    private boolean callerAudioCorrections;
    private String recognitionReadiness;
    private boolean fileApi;
    private boolean fileAdmission;
    private boolean imeContinuity;
    private boolean captureColdStart;
    private boolean soundAlikeProbe;
    private boolean cleanupPreview;
    private boolean preferredTermsTiming;
    private int fileApiMinutes;
    private int callerAudioMinutes;
    private int callerAudioPace;
    private int callerAudioPauseSeconds;
    private boolean bluetoothMic;
    private boolean lengthSweep;
    private boolean callerAudioLateStart;
    private boolean biasingWords;
    private boolean checkOrdinaryCase;
    private boolean transcriptDiagnostics;
    private boolean transcriptDiagnosticsUi;
    private static final class InjectedFixtureFailure extends Exception {}

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        captureColdStart = arguments != null && "true".equals(arguments.getString("capture_cold_start"));
        failFixture = arguments != null && "true".equals(arguments.getString("fixture_failure"));
        fileTranscription = arguments != null && "true".equals(arguments.getString("file_transcription"));
        modelFixture = arguments != null && "true".equals(arguments.getString("model_fixture"));
        fileDecoder = arguments != null && "true".equals(arguments.getString("file_decoder"));
        callerAudio = arguments != null && "true".equals(arguments.getString("caller_audio"));
        preparedWindows = arguments != null && "true".equals(arguments.getString("prepared_windows"));
        qualifyPrepared = arguments != null && "true".equals(arguments.getString("qualify_prepared"));
        donationUi = arguments != null && "true".equals(arguments.getString("donation_ui"));
        redesignUi = arguments != null && "true".equals(arguments.getString("redesign_ui"));
        correctionGroups = arguments != null && "true".equals(arguments.getString("correction_groups"));
        correctionsAudio = arguments != null && "true".equals(arguments.getString("corrections_audio"));
        fillerWords = arguments != null && "true".equals(arguments.getString("filler_words"));
        languagePack = arguments != null && "true".equals(arguments.getString("language_pack"));
        languagePackAudio = arguments != null && "true".equals(arguments.getString("language_pack_audio"));
        releaseRecovery = arguments == null ? null : arguments.getString(ReleaseRecoveryDeviceCheck.ARGUMENT);
        seedUiUpgrade = arguments != null && "true".equals(arguments.getString("seed_ui_upgrade"));
        bluetoothMic = arguments != null && "true".equals(arguments.getString("bluetooth_mic"));
        installedModelsUi = arguments != null && "true".equals(arguments.getString("installed_models_ui"));
        tinyAsrLanguageSetupUi = arguments != null && "true".equals(arguments.getString("tinyasr_language_setup_ui"));
        qualificationBilingual = arguments != null && "true".equals(arguments.getString("qualify_bilingual"));
        qualificationModel = arguments == null ? null : arguments.getString("qualify_model");
        fileApi = arguments != null && "true".equals(arguments.getString("file_api"));
        fileAdmission = arguments != null && "true".equals(arguments.getString("file_admission"));
        imeContinuity = arguments != null && "true".equals(arguments.getString("ime_continuity"));
        cleanupPreview = arguments != null && "true".equals(arguments.getString("cleanup_preview"));
        soundAlikeProbe = arguments != null && "true".equals(arguments.getString("sound_alike_probe"));
        preferredTermsTiming = arguments != null && "true".equals(arguments.getString("preferred_terms_timing"));
        fileApiMinutes = 25;
        if (arguments != null && arguments.getString("file_api_minutes") != null) {
            fileApiMinutes = Integer.parseInt(arguments.getString("file_api_minutes"));
        }
        if (arguments != null && arguments.getString("caller_audio_minutes") != null) {
            callerAudioMinutes = Integer.parseInt(arguments.getString("caller_audio_minutes"));
            String pace = arguments.getString("caller_audio_pace");
            callerAudioPace = pace == null ? 0 : Integer.parseInt(pace);
            String pause = arguments.getString("caller_audio_pause_seconds");
            callerAudioPauseSeconds = pause == null ? 0 : Integer.parseInt(pause);
        }
        callerAudioOnly = arguments != null && "true".equals(arguments.getString("caller_audio_only"));
        callerAudioCorrections = arguments != null
                && "true".equals(arguments.getString("caller_audio_corrections"));
        recognitionReadiness = arguments == null ? null : arguments.getString("recognition_readiness");
        qualifySetup = arguments != null && "true".equals(arguments.getString("qualify_setup"));
        captureCapability = arguments != null && "true".equals(arguments.getString("capture_capability"));
        lengthSweep = arguments != null && "true".equals(arguments.getString("length_sweep"));
        callerAudioLateStart = arguments != null && "true".equals(arguments.getString("caller_audio_late_start"));
        biasingWords = arguments != null && "true".equals(arguments.getString("biasing_words"));
        checkOrdinaryCase = arguments != null && "true".equals(arguments.getString("check_ordinary_case"));
        transcriptDiagnostics = arguments != null && "true".equals(arguments.getString("transcript_diagnostics"));
        transcriptDiagnosticsUi = arguments != null && "true".equals(arguments.getString("transcript_diagnostics_ui"));
        start();
    }

    @Override
    public void onStart() {
        if (releaseRecovery != null) { ReleaseRecoveryDeviceCheck.run(this, releaseRecovery); return; }
        if (captureColdStart) {
            Bundle result = new Bundle();
            int code = Activity.RESULT_OK;
            try { ImeContinuityDeviceTest.runColdStart(this); result.putBoolean("capture_cold_start", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result);
            return;
        }
        if (tinyAsrLanguageSetupUi) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { TinyAsrLanguageSetupDeviceTest.run(this); result.putBoolean("tinyasr_language_setup_ui", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (cleanupPreview) { CleanupPreviewDeviceTest.run(this); return; }
        if (soundAlikeProbe) { SoundAlikeDeviceTest.runProbe(this); return; }
        if (preferredTermsTiming) { SoundAlikeDeviceTest.runTiming(this); return; }
        if (imeContinuity) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { ImeContinuityDeviceTest.run(this); result.putBoolean("ime_continuity", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (fileAdmission) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { FileAdmissionDeviceTest.run(this); result.putBoolean("file_admission", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (lengthSweep) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { result.putAll(CallerAudioProviderDeviceTest.runLengthSweep(this)); result.putBoolean("length_sweep", true); }
            catch (CallerAudioProviderDeviceTest.LengthSweepFailure failure) {
                code = Activity.RESULT_CANCELED; result.putAll(failure.evidence); result.putString("failure", failure.toString());
            }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (callerAudioLateStart) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { result.putLong("first_input_ms", testCallerLateFirstWrite()); result.putBoolean("caller_audio_late_start", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (biasingWords) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { CallerAudioProviderDeviceTest.runBiasingWords(this, checkOrdinaryCase); result.putBoolean("biasing_words", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (recognitionReadiness != null) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try {
                result.putAll(CallerAudioProviderDeviceTest.runReadiness(this, recognitionReadiness));
                result.putBoolean("recognition_readiness", true);
            } catch (Throwable error) {
                code = Activity.RESULT_CANCELED;
                result.putString("failure", error.toString());
            }
            finish(code, result); return;
        }
        if (callerAudioCorrections) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try {
                CallerAudioProviderDeviceTest.runExactCorrections(this);
                result.putBoolean("caller_audio_corrections", true);
            } catch (Throwable error) {
                code = Activity.RESULT_CANCELED;
                result.putString("failure", error.toString());
            }
            finish(code, result); return;
        }
        if (transcriptDiagnostics || transcriptDiagnosticsUi) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try {
                if (transcriptDiagnostics) CallerAudioProviderDeviceTest.runTranscriptDiagnostics(this);
                else testTranscriptDiagnosticsUi();
                result.putBoolean(transcriptDiagnostics ? "transcript_diagnostics" : "transcript_diagnostics_ui", true);
            } catch (Throwable error) {
                code = Activity.RESULT_CANCELED;
                String msg = error instanceof AssertionError ? error.getMessage() : null;
                result.putString("failure", msg != null && msg.startsWith("td_") ? msg : error.getClass().getSimpleName());
                if (transcriptDiagnosticsUi) {
                    // The fixture uses only synthetic content. Never return exception messages or
                    // runtime arguments; retain test source locations even for wrapped failures.
                    StringBuilder location = new StringBuilder();
                    Throwable failure = error;
                    for (int depth = 0; depth < 4 && failure != null; depth++, failure = failure.getCause()) {
                        if (depth != 0) location.append(" <- ");
                        location.append(failure.getClass().getSimpleName());
                        int frames = 0;
                        for (StackTraceElement frame : failure.getStackTrace()) {
                            if (frame.getClassName().startsWith("dev.notune.transcribe.") && frames++ < 4) {
                                location.append(' ').append(frame.getClassName()).append('.')
                                        .append(frame.getMethodName()).append(':').append(frame.getLineNumber());
                            }
                        }
                    }
                    result.putString("failure_location", location.toString());
                }
            }
            finish(code, result); return;
        }
        if (callerAudioOnly) {
            Bundle result = new Bundle(); int code = Activity.RESULT_OK;
            try { CallerAudioProviderDeviceTest.runWithoutMicrophone(this); result.putBoolean("caller_audio_only", true); }
            catch (Throwable error) { code = Activity.RESULT_CANCELED; result.putString("failure", error.toString()); }
            finish(code, result); return;
        }
        if (qualifySetup) { ModelQualificationDeviceTest.runSetup(this); return; }
        if (captureCapability) { AudioCaptureCapabilityDeviceTest.run(this); return; }
        if (qualifyPrepared) { ModelQualificationDeviceTest.runPrepared(this); return; }
        if (fileApi) { FileApiDeviceTest.run(this, fileApiMinutes); return; }
        if (callerAudioMinutes > 0) {
            FileApiDeviceTest.runCallerAudio(this, callerAudioMinutes, callerAudioPace, callerAudioPauseSeconds);
            return;
        }
        if (bluetoothMic) { testBluetoothMic(); return; }
        if (donationUi) { testDonationUi(); return; }
        if (qualificationModel != null) { ModelQualificationDeviceTest.run(this, qualificationModel, qualificationBilingual); return; }
        if (installedModelsUi) { testInstalledModelsUi(); return; }
        if (seedUiUpgrade) { seedUiUpgrade(); return; }
        if (redesignUi) { testRedesignUi(); return; }
        if (correctionGroups) { testCorrectionGroups(); return; }
        if (correctionsAudio) { SoundAlikeDeviceTest.runCorrections(this); return; }
        if (fillerWords) { SoundAlikeDeviceTest.runFillerWords(this); return; }
        if (languagePack) { ModelQualificationDeviceTest.runLanguagePack(this); return; }
        if (languagePackAudio) { SoundAlikeDeviceTest.runLanguagePackAudio(this); return; }
        Bundle result = new Bundle();
        result.putBoolean("caller_audio_ran", false);
        File directory = getTargetContext().getFilesDir();
        File delayFile = new File(directory, AutoStopDelay.FILE_NAME);
        File enabledFile = new File(directory, "auto_stop");
        byte[] savedDelay = null;
        boolean hadDelay = delayFile.exists();
        boolean wasEnabled = enabledFile.exists();
        int code = Activity.RESULT_OK;
        boolean settingsTouched = false;
        boolean injectedFailureCaught = false;
        try {
            if (hadDelay) savedDelay = Files.readAllBytes(delayFile.toPath());
            check(savedDelay == null || savedDelay.length <= 16, "unexpected delay fixture");
            if (modelFixture) {
                check(getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                        "model fixture requires isolated validation package");
                File staged = new File(getTargetContext().getCacheDir(), "validation-model.gguf");
                try {
                    try (java.io.InputStream input = getContext().getAssets()
                            .open(DefaultModelContract.FILE_NAME)) {
                        Files.copy(input, staged.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    ModelInstaller.installVerified(directory, staged,
                            ModelCatalog.findByFileName(DefaultModelContract.FILE_NAME));
                    result.putBoolean("verified_model_fixture", true);
                } finally { Files.deleteIfExists(staged.toPath()); }
            }
            if (fileDecoder) { FileDecoderDeviceTest.run(this); result.putBoolean("file_decoder_ran", true); }
            testMainThreadFailureHandling();
            testDictionaryFiles();
            testDiagnosticEvidence();
            if (callerAudio) {
                testCallerDiagnostics(directory);
                result.putBoolean("caller_audio_ran", true);
            }
            settingsTouched = true;
            Files.deleteIfExists(enabledFile.toPath());
            AutoStopDelay.set(directory, 2000);
            launchMain();
            result.putString("stage", "microphone meter");
            testMicLevelAnimation();
            if (preparedWindows) {
                long[] evidence = PreparedWindowsDeviceTest.run(this, current);
                result.putLong("equivalent_prepared_windows", evidence[1]);
                result.putLong("deferred_decode_ms", evidence[2]);
                result.putLong("early_decode_ms", evidence[3]);
                result.putLong("prepared_stop_decode_ms", evidence[4]);
            }
            result.putString("stage", "troubleshooting controls");
            testTroubleshootingControls(directory);
            runSafelyOnMainSync(() -> {
                ((com.google.android.material.bottomnavigation.BottomNavigationView)
                        current.findViewById(R.id.main_navigation))
                        .setSelectedItemId(R.id.navigation_settings);
                current.findViewById(R.id.nav_recording).performClick();
                check(current.findViewById(R.id.auto_stop_delay_controls).getVisibility() == View.GONE,
                        "delay visible while disabled");
                ((CompoundButton) current.findViewById(R.id.switch_auto_stop)).setChecked(true);
                check(current.findViewById(R.id.auto_stop_delay_controls).getVisibility() == View.VISIBLE,
                        "delay hidden while enabled");
            });
            for (int position = 0; position < 3; position++) {
                final int choice = position;
                runSafelyOnMainSync(() -> ((Spinner) current.findViewById(R.id.spinner_auto_stop_delay))
                        .setSelection(choice));
                waitForIdleSync();
                check(AutoStopDelay.get(directory) == AutoStopDelay.atPosition(choice),
                        "displayed choice not persisted");
            }
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_auto_stop))
                    .setChecked(false));
            check(AutoStopDelay.get(directory) == 5000, "toggle erased choice");
            closeCurrent();
            launchMain();
            runSafelyOnMainSync(() -> {
                ((com.google.android.material.bottomnavigation.BottomNavigationView)
                        current.findViewById(R.id.main_navigation))
                        .setSelectedItemId(R.id.navigation_settings);
                current.findViewById(R.id.nav_recording).performClick();
                check(((Spinner) current.findViewById(R.id.spinner_auto_stop_delay))
                        .getSelectedItemPosition() == 2, "activity restart lost choice");
                check(current.findViewById(R.id.auto_stop_delay_controls).getVisibility() == View.GONE,
                        "activity restart enabled delay unexpectedly");
                ((CompoundButton) current.findViewById(R.id.switch_auto_stop)).setChecked(true);
            });
            closeCurrent();
            result.putString("stage", "partial file recovery");
            // A failed file must leave already recovered text available to copy.
            current = startActivitySync(new Intent(getTargetContext(), TranscribeFileActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            runSafelyOnMainSync(() -> {
                TranscribeFileActivity file = (TranscribeFileActivity) current;
                file.onPartialText("Synthetic partial transcript");
                file.onStatusUpdate("Error: synthetic file failure");
                check(file.findViewById(R.id.btn_copy).getVisibility() == View.VISIBLE,
                        "file error hid recovered partial text copy");
                check(((android.widget.TextView) file.findViewById(R.id.txt_result)).getText()
                        .toString().equals("Synthetic partial transcript"),
                        "file error erased recovered partial text");
            });
            closeCurrent();
            if (fileTranscription) {
                result.putString("stage", "shared-file native transcription");
                FileTranscriptionDeviceTest.run(this);
                result.putBoolean("file_transcription_ran", true);
            }
            result.putString("stage", "popup JNI");
            // Exercise the changed Java/JNI popup path without running inference
            // or modifying the IME's existing private recovery record.
            Intent popup = new Intent(getTargetContext(), RecognizeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            current = startActivitySync(popup);
            SystemClock.sleep(400);
            runSafelyOnMainSync(() -> {
                check(current.findViewById(R.id.btn_close) != null, "popup did not launch");
                current.findViewById(R.id.btn_close).performClick();
            });
            waitForIdleSync();
            current = null;
            result.putString("checks", (preparedWindows ? "71s same-public-audio prepared/deferred production text equivalence; " : "") + (callerAudio ? "caller audio benchmark/model, EOF/Stop equivalence, audio/no-match errors; " : "") + "isolated dictionary persistence, corrupt UTF-8, atomic save; content-free diagnostic statuses/version/errors; detailed consent warning/cancel/confirm/disable; delay visibility, choices, persistence, restart, popup JNI/cancel");
            result.putString("privacy", "no saved transcript/dictionary collection; isolated synthetic fixtures removed; original settings restored");
        } catch (Throwable failure) {
            injectedFailureCaught = failure instanceof InjectedFixtureFailure;
            code = Activity.RESULT_CANCELED;
            // Fixed failure reasons above contain no input, transcript, or path.
            result.putString("failure_type", failure.getClass().getSimpleName());
            if (failure instanceof AssertionError) result.putString("failure", failure.getMessage());
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            result.putString("failure_stack", trace.toString());
        } finally {
            try {
                closeCurrent();
                if (settingsTouched) {
                    if (hadDelay) Files.write(delayFile.toPath(), savedDelay);
                    else Files.deleteIfExists(delayFile.toPath());
                    if (wasEnabled) enabledFile.createNewFile();
                    else Files.deleteIfExists(enabledFile.toPath());
                }
                if (failFixture && injectedFailureCaught) {
                    check(!settingsTouched && code == Activity.RESULT_CANCELED,
                            "failure injection did not run before mutation");
                    check(delayFile.exists() == hadDelay && enabledFile.exists() == wasEnabled,
                            "failed fixture changed setting presence");
                    if (hadDelay) check(java.util.Arrays.equals(savedDelay,
                            Files.readAllBytes(delayFile.toPath())), "failed fixture changed setting bytes");
                    code = Activity.RESULT_OK;
                    result.clear();
                    result.putString("checks", "injected storage-fixture failure preserves original settings");
                }
            } catch (Throwable cleanup) {
                code = Activity.RESULT_CANCELED;
                result.putString("cleanup", "settings restoration failed");
            }
        }
        finish(code, result);
    }

    private void testBluetoothMic() {
        Bundle result;
        int code = Activity.RESULT_OK;
        try {
            result = BluetoothMicDeviceTest.run(this);
        } catch (Throwable failure) {
            code = Activity.RESULT_CANCELED;
            result = new Bundle();
            result.putString("failure_type", failure.getClass().getSimpleName());
            if (failure instanceof AssertionError) result.putString("failure", failure.getMessage());
        }
        finish(code, result);
    }

    // Keep UI assertion failures on the test thread so onStart's finally can
    // restore settings instead of Android terminating the instrumented process.
    private void runSafelyOnMainSync(Runnable action) {
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        super.runOnMainSync(() -> {
            try {
                action.run();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) throw new AssertionError("main-thread test action failed: " + failure.get(), failure.get());
    }

    private void testMainThreadFailureHandling() {
        boolean restored = false;
        boolean caught = false;
        try {
            try {
                runSafelyOnMainSync(() -> { throw new AssertionError("injected UI assertion"); });
            } finally {
                restored = true;
            }
        } catch (AssertionError expected) {
            caught = expected.getCause() instanceof AssertionError;
        }
        check(caught && restored, "UI failure escaped test-thread cleanup");
    }

    private void testMicLevelAnimation() throws Exception {
        java.lang.reflect.Field animatorField = MicLevelView.class.getDeclaredField("animator");
        java.lang.reflect.Field targetField = MicLevelView.class.getDeclaredField("target");
        animatorField.setAccessible(true);
        targetField.setAccessible(true);
        runSafelyOnMainSync(() -> {
            android.view.ViewGroup root = (android.view.ViewGroup) current.getWindow().getDecorView();
            MicLevelView meter = new MicLevelView(current);
            root.addView(meter, new android.view.ViewGroup.LayoutParams(32, 32));
            try {
                android.animation.ValueAnimator original =
                        (android.animation.ValueAnimator) animatorField.get(meter);
                for (int i = 0; i < 100; i++) meter.setLevel((i % 10) / 10f);
                check(animatorField.get(meter) == original, "meter allocated repeated animators");
                meter.setLevel(Float.NaN);
                check(targetField.getFloat(meter) == 0f, "nonfinite meter target");
                meter.setLevel(Float.POSITIVE_INFINITY);
                check(targetField.getFloat(meter) == 1f, "meter upper clamp lost");
                meter.setLevel(-1f);
                check(targetField.getFloat(meter) == 0f, "meter lower clamp lost");
                root.removeView(meter);
                check(!original.isStarted(), "detached meter keeps animating");
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            } finally {
                if (meter.getParent() == root) root.removeView(meter);
            }
        });
    }

    private void testDictionaryFiles() throws Exception {
        java.nio.file.Path root = Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),
                "dictionary-device-");
        try {
            CustomTerms.write(root.toFile(), "wi-fi\nO’Reilly\n");
            check(CustomTerms.read(root.toFile()).terms.size() == 2, "dictionary save/read failed");
            PersonalCorrections.write(root.toFile(), "sample phrase => SamplePhrase\n");
            check(PersonalCorrections.isEnabled(root.toFile()), "saved rules not on by default");
            byte[] corrupt = {(byte) 0xFF};
            Files.write(root.resolve(CustomTerms.FILE_NAME), corrupt);
            try {
                CustomTerms.read(root.toFile());
                throw new AssertionError("corrupt UTF-8 accepted");
            } catch (java.nio.charset.CharacterCodingException expected) {}
            check(java.util.Arrays.equals(corrupt, Files.readAllBytes(root.resolve(CustomTerms.FILE_NAME))),
                    "corrupt bytes modified");
            CustomTerms.write(root.toFile(), "Restored");
            check(CustomTerms.read(root.toFile()).terms.get(0).equals("Restored"), "replacement failed");
            if (failFixture) throw new InjectedFixtureFailure();
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> files = Files.list(root)) {
                for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) files::iterator) {
                    Files.delete(file);
                }
            }
            Files.delete(root);
        }
    }

    private void testDiagnosticEvidence() throws Exception {
        java.nio.file.Path root = Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),
                "diagnostic-device-");
        try {
            DiagnosticLog.recognizerError(root.toFile(), 9);
            check(!Files.exists(root.resolve("diagnostic.log")), "disabled error logging wrote a file");
            DiagnosticLog.setEnabled(root.toFile(), true);
            check(!DiagnosticLog.isTroubleshootingEnabled(root.toFile()), "basic consent enabled detailed mode");
            DiagnosticLog.setTroubleshootingEnabled(root.toFile(), true);
            DiagnosticLog.troubleshootingEvent(root.toFile(), "session",
                    "process=ime,session_id=12,phase=capture,reason=start,elapsed_ms=0");
            DiagnosticLog.troubleshootingEvent(root.toFile(), "resource",
                    "process=ime,session_id=12,cpu_ms=34,battery_pct=99,power=battery,thermal=0");
            DiagnosticLog.event(root.toFile(), "ime_start",
                    "process=ime,version_code=" + BuildConfig.VERSION_CODE);
            DiagnosticLog.event(root.toFile(), "ime_state",
                    "state=" + NativeStatus.diagnosticLabel("Listening..."));
            DiagnosticLog.event(root.toFile(), "ime_state",
                    "state=" + NativeStatus.diagnosticLabel("Canceled"));
            DiagnosticLog.recognizerError(root.toFile(), 9);
            DiagnosticLog.recognitionOutcome(root.toFile(), 2, 1600);
            DiagnosticLog.event(root.toFile(), "recognition_outcome", "outcome=private_fixture");
            DiagnosticLog.event(root.toFile(), "error_code", "message=private_fixture");
            check(DiagnosticLog.awaitIdleForTest(5_000), "diagnostic fixture did not drain");
            String snapshot = new String(DiagnosticLog.snapshot(root.toFile()),
                    java.nio.charset.StandardCharsets.UTF_8);
            check(snapshot.contains("version_code=" + BuildConfig.VERSION_CODE), "build marker absent");
            check(snapshot.contains("state=recording") && snapshot.contains("state=cancelled"),
                    "capture diagnostic labels absent");
            check(snapshot.contains("code=E_RECOGNIZER_9"), "recognizer error evidence absent");
            check(snapshot.contains("outcome=empty_decode,audio_ms=1600"), "recognition outcome evidence absent");
            check(!snapshot.contains("private_fixture"), "unapproved diagnostic content accepted");
            check(snapshot.contains("cpu_ms=34"), "detailed fixed metadata missing");
            check(snapshot.contains("phase=capture,reason=start,elapsed_ms=0"), "session correlation event missing");
            DiagnosticLog.setEnabled(root.toFile(), false);
            check(!DiagnosticLog.isTroubleshootingEnabled(root.toFile()), "disable did not revoke detailed consent");
        } finally {
            DiagnosticLog.setEnabled(root.toFile(), false);
            check(DiagnosticLog.awaitIdleForTest(5_000), "diagnostic fixture cleanup did not drain");
            try (java.util.stream.Stream<java.nio.file.Path> files = Files.list(root)) {
                for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) files::iterator) {
                    Files.delete(file);
                }
            }
            Files.delete(root);
        }
    }

    private void chooseTroubleshootingOption(android.app.Dialog dialog, int choice) {
        android.widget.ListView list = dialog.findViewById(current.getResources().getIdentifier(
                "select_dialog_listview", "id", current.getPackageName()));
        check(list != null && list.getHeaderViewsCount() == 1, "warning header missing");
        check(!list.getAdapter().isEnabled(0), "warning header must not be selectable");
        int[] ids = {R.string.troubleshooting_enable, R.string.troubleshooting_enable_day,
                R.string.troubleshooting_enable_forever, android.R.string.cancel};
        for (int index = 0; index < ids.length; index++) {
            check(current.getString(ids[index]).contentEquals((CharSequence) list.getAdapter().getItem(index + 1)),
                    "troubleshooting choices are not in the requested order");
        }
        list.performItemClick(null, choice + 1, list.getAdapter().getItemId(choice + 1));
    }

    private void testTroubleshootingControls(File directory) throws Exception {
        File lease = new File(directory, "diagnostic_troubleshooting");
        boolean wasEnabled = DiagnosticLog.isEnabled(directory);
        byte[] savedLease = lease.isFile() && lease.length() == 16 ? Files.readAllBytes(lease.toPath()) : null;
        check(!lease.exists() || savedLease != null, "unexpected detailed consent fixture");
        java.lang.reflect.Field controlsField = MainActivity.class.getDeclaredField("troubleshootingControls");
        controlsField.setAccessible(true);
        TroubleshootingControls controls = (TroubleshootingControls) controlsField.get(current);
        java.lang.reflect.Field warningField = TroubleshootingControls.class.getDeclaredField("warning");
        warningField.setAccessible(true);
        try {
            DiagnosticLog.setEnabled(directory, true);
            DiagnosticLog.setTroubleshootingEnabled(directory, false);
            runSafelyOnMainSync(() -> {
                controls.refresh();
                ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(true);
                check(!DiagnosticLog.isTroubleshootingEnabled(directory), "switch bypassed consent warning");
            });
            android.app.Dialog warning = (android.app.Dialog) warningField.get(controls);
            runSafelyOnMainSync(() -> chooseTroubleshootingOption(warning, 3));
            // AlertController posts button callbacks to the main message queue.
            waitForIdleSync();
            check(!DiagnosticLog.isTroubleshootingEnabled(directory), "Cancel enabled detailed mode");
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(true));
            android.app.Dialog confirmation = (android.app.Dialog) warningField.get(controls);
            runSafelyOnMainSync(() -> chooseTroubleshootingOption(confirmation, 0));
            // AlertController posts button callbacks to the main message queue.
            waitForIdleSync();
            check(DiagnosticLog.isTroubleshootingEnabled(directory), "explicit confirmation did not enable");
            runSafelyOnMainSync(() -> check(current.findViewById(R.id.troubleshooting_banner).getVisibility() == View.VISIBLE,
                    "active warning banner missing"));
            long now = System.currentTimeMillis();
            Files.write(lease.toPath(), java.nio.ByteBuffer.allocate(16)
                    .putLong(now - DiagnosticLog.TROUBLESHOOTING_DURATION_MS - 1).putLong(now - 1).array());
            runSafelyOnMainSync(() -> {
                controls.refresh();
                check(current.findViewById(R.id.troubleshooting_banner).getVisibility() == View.GONE,
                        "expired warning banner remained visible");
                check(!((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).isChecked(),
                        "expired detailed mode remained checked");
            });
            check(!lease.exists(), "expired consent was not removed");
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(true));
            check(!DiagnosticLog.isTroubleshootingEnabled(directory), "renewal bypassed consent warning");
            android.app.Dialog renewal = (android.app.Dialog) warningField.get(controls);
            check(renewal != confirmation, "renewal reused a dismissed warning");
            runSafelyOnMainSync(() -> check(renewal != null && renewal.isShowing(), "renewal warning not shown"));
            runSafelyOnMainSync(() -> chooseTroubleshootingOption(renewal, 0));
            // AlertController posts button callbacks to the main message queue.
            waitForIdleSync();
            check(DiagnosticLog.isTroubleshootingEnabled(directory), "renewal did not enable detailed mode");
            runSafelyOnMainSync(() -> check(current.findViewById(R.id.troubleshooting_banner).getVisibility() == View.VISIBLE,
                    "renewal did not restore warning banner"));
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(false));
            check(!DiagnosticLog.isTroubleshootingEnabled(directory), "toggle off did not revoke");
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(true));
            check(!DiagnosticLog.isTroubleshootingEnabled(directory), "day choice bypassed consent warning");
            android.app.Dialog dayWarning = (android.app.Dialog) warningField.get(controls);
            runSafelyOnMainSync(() -> chooseTroubleshootingOption(dayWarning, 1));
            waitForIdleSync();
            check(DiagnosticLog.isTroubleshootingEnabled(directory), "day confirmation did not enable");
            java.nio.ByteBuffer dayLease = java.nio.ByteBuffer.wrap(Files.readAllBytes(lease.toPath()));
            check(dayLease.getLong(8) - dayLease.getLong(0) == DiagnosticLog.TROUBLESHOOTING_DAY_MS,
                    "day confirmation stored the wrong expiry");
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(false));
            check(!DiagnosticLog.isTroubleshootingEnabled(directory), "day toggle off did not revoke");
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(true));
            android.app.Dialog foreverWarning = (android.app.Dialog) warningField.get(controls);
            runSafelyOnMainSync(() -> chooseTroubleshootingOption(foreverWarning, 2));
            waitForIdleSync();
            check(DiagnosticLog.isTroubleshootingEnabled(directory), "forever confirmation did not enable");
            check(java.nio.ByteBuffer.wrap(Files.readAllBytes(lease.toPath())).getLong(8) == Long.MAX_VALUE,
                    "forever confirmation did not persist indefinite expiry");
            runSafelyOnMainSync(() -> ((CompoundButton) current.findViewById(R.id.switch_troubleshooting)).setChecked(false));
            check(!DiagnosticLog.isTroubleshootingEnabled(directory), "forever toggle off did not revoke");

        } finally {
            DiagnosticLog.setEnabled(directory, wasEnabled);
            if (savedLease != null) Files.write(lease.toPath(), savedLease);
            else Files.deleteIfExists(lease.toPath());
            runSafelyOnMainSync(controls::refresh);
        }
    }

    private void testTranscriptDiagnosticsUi() throws Exception {
        File dir = getTargetContext().getFilesDir();
        if (!getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation")
                || TranscriptDiagnostics.captureToken(dir) != null
                || TranscriptDiagnostics.snapshot(dir).length != 0) throw new AssertionError("td_ui_fixture");
        boolean loggingBefore = DiagnosticLog.isEnabled(dir);
        if (DiagnosticLog.isTroubleshootingEnabled(dir)) throw new AssertionError("td_ui_details_fixture");
        java.lang.reflect.Field queueField = MainActivity.class.getDeclaredField("transcriptDiagnosticsIo");
        queueField.setAccessible(true);
        java.util.concurrent.ExecutorService queue = (java.util.concurrent.ExecutorService) queueField.get(null);
        java.util.concurrent.atomic.AtomicReference<Intent> exportIntent = new java.util.concurrent.atomic.AtomicReference<>();
        ActivityMonitor monitor = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_CREATE_DOCUMENT.equals(intent.getAction())) return null;
                exportIntent.set(intent);
                return new ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        addMonitor(monitor);
        Activity prior = null;
        Throwable primary = null;
        try {
            launchMain();
            java.lang.reflect.Field dlgF = MainActivity.class.getDeclaredField("transcriptDiagnosticsDialog");
            dlgF.setAccessible(true);
            runSafelyOnMainSync(this::openDiagnostics);
            View banner = current.findViewById(R.id.transcript_diagnostics_banner);
            CompoundButton capture = current.findViewById(R.id.switch_transcript_diagnostics);
            View save = current.findViewById(R.id.btn_save_diagnostic_log);
            View clear = current.findViewById(R.id.btn_clear_diagnostic_log);
            CompoundButton logging = current.findViewById(R.id.switch_diagnostic_logging);
            CompoundButton details = current.findViewById(R.id.switch_troubleshooting);
            awaitTd(() -> uiTest(() -> banner.getVisibility() == View.GONE && capture.isEnabled()
                    && capture.isShown() && !capture.isChecked())
                    && TranscriptDiagnostics.captureToken(dir) == null, "td_ui_init");
            runSafelyOnMainSync(() -> {
                if (logging.isChecked()) logging.performClick();
                if (logging.isChecked() || details.isEnabled()) throw new AssertionError("td_ui_details_off");
                logging.performClick();
                if (!logging.isChecked() || !details.isEnabled() || details.isChecked())
                    throw new AssertionError("td_ui_details_on");
            });
            DiagnosticLog.recognizerError(dir, 9);
            if (!DiagnosticLog.awaitIdleForTest(5000) || DiagnosticLog.snapshot(dir).length == 0)
                throw new AssertionError("td_ui_basic_seed");
            runSafelyOnMainSync(save::performClick);
            androidx.appcompat.app.AlertDialog basic = awaitTdDialog(dlgF, null, "td_ui_basic_dlg");
            verifyIncludeText(basic, false, false);
            clickTd(basic, android.content.DialogInterface.BUTTON_NEGATIVE);
            runSafelyOnMainSync(capture::performClick);
            androidx.appcompat.app.AlertDialog d1 = awaitTdDialog(dlgF, basic, "td_ui_enable_dlg");
            if (uiTest(capture::isChecked) || TranscriptDiagnostics.captureToken(dir) != null)
                throw new AssertionError("td_ui_bypass");
            clickTd(d1, android.content.DialogInterface.BUTTON_NEGATIVE);
            if (uiTest(() -> d1.isShowing() || capture.isChecked() || banner.getVisibility() == View.VISIBLE)
                    || TranscriptDiagnostics.captureToken(dir) != null) throw new AssertionError("td_ui_cancel");
            runSafelyOnMainSync(capture::performClick);
            androidx.appcompat.app.AlertDialog d2 = awaitTdDialog(dlgF, d1, "td_ui_enable_dlg2");
            clickTd(d2, android.content.DialogInterface.BUTTON_POSITIVE);
            awaitTd(() -> uiTest(() -> banner.isShown() && capture.isEnabled()
                    && capture.isShown() && capture.isChecked())
                    && TranscriptDiagnostics.captureToken(dir) != null, "td_ui_enable");
            TranscriptDiagnostics.enqueue(dir, TranscriptDiagnostics.captureToken(dir), 1L, "fixture.bin", "en",
                    0, 0, 0, 0, "Public test", "Public test", "Public test", "Public test", "Public test");
            if (!TranscriptDiagnostics.awaitIdleForTest(5000) || TranscriptDiagnostics.snapshot(dir).length == 0)
                throw new AssertionError("td_ui_seed");
            runSafelyOnMainSync(capture::performClick);
            awaitTd(() -> uiTest(() -> banner.getVisibility() == View.GONE && !capture.isChecked()
                    && capture.isEnabled() && capture.isShown())
                    && TranscriptDiagnostics.captureToken(dir) == null, "td_ui_stop");
            if (TranscriptDiagnostics.snapshot(dir).length == 0) throw new AssertionError("td_ui_stop_cleared");

            runSafelyOnMainSync(save::performClick);
            androidx.appcompat.app.AlertDialog d3 = awaitTdDialog(dlgF, d2, "td_ui_export_dlg");
            verifyIncludeText(d3, true, true);
            if (exportIntent.get() != null) throw new AssertionError("td_ui_export_bypass");
            clickTd(d3, android.content.DialogInterface.BUTTON_NEGATIVE);
            if (uiTest(d3::isShowing) || exportIntent.get() != null) throw new AssertionError("td_ui_export_cancel");
            Object priorDialog = d3;
            for (boolean includeText : new boolean[] {false, true, false}) {
                runSafelyOnMainSync(save::performClick);
                androidx.appcompat.app.AlertDialog report = awaitTdDialog(dlgF, priorDialog, "td_ui_report_dlg");
                verifyIncludeText(report, true, includeText);
                clickTd(report, android.content.DialogInterface.BUTTON_POSITIVE);
                awaitTd(() -> exportIntent.get() != null, "td_ui_export_intent");
                Intent sent = exportIntent.getAndSet(null);
                String title = sent.getStringExtra(Intent.EXTRA_TITLE);
                if (!"text/plain".equals(sent.getType()) || title == null || !title.endsWith(".txt")
                        || !title.startsWith("ostt-report-") || title.startsWith("ostt-report-with-text-") != includeText)
                    throw new AssertionError("td_ui_export_meta");
                waitForIdleSync();
                priorDialog = report;
            }
            runSafelyOnMainSync(clear::performClick);
            androidx.appcompat.app.AlertDialog discard = awaitTdDialog(dlgF, priorDialog, "td_ui_clear_dlg");
            clickTd(discard, android.content.DialogInterface.BUTTON_NEGATIVE);
            if (DiagnosticLog.snapshot(dir).length == 0 || TranscriptDiagnostics.snapshot(dir).length == 0)
                throw new AssertionError("td_ui_clear_cancel");
            runSafelyOnMainSync(logging::performClick);
            if (DiagnosticLog.isEnabled(dir) || !DiagnosticLog.awaitIdleForTest(5000))
                throw new AssertionError("td_ui_logging_off");
            runSafelyOnMainSync(clear::performClick);
            androidx.appcompat.app.AlertDialog d4 = awaitTdDialog(dlgF, discard, "td_ui_clear_confirm");
            clickTd(d4, android.content.DialogInterface.BUTTON_POSITIVE);
            awaitTd(() -> DiagnosticLog.snapshot(dir).length == 0 && TranscriptDiagnostics.snapshot(dir).length == 0,
                    "td_ui_clear");
            // Hold the process-wide control queue so a confirmed enable is pending at recreation.
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            queue.execute(() -> {
                try { release.await(15, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            try {
                runSafelyOnMainSync(capture::performClick);
                androidx.appcompat.app.AlertDialog pending = awaitTdDialog(dlgF, d4, "td_ui_recreate_enable");
                clickTd(pending, android.content.DialogInterface.BUTTON_POSITIVE);
                if (uiTest(() -> capture.isEnabled() || capture.isChecked()))
                    throw new AssertionError("td_ui_pending");
                prior = current;
                closeCurrent();
                launchMain();
                runSafelyOnMainSync(this::openDiagnostics);
                CompoundButton replacement = current.findViewById(R.id.switch_transcript_diagnostics);
                View replacementBanner = current.findViewById(R.id.transcript_diagnostics_banner);
                if (uiTest(replacement::isEnabled)) throw new AssertionError("td_ui_recreate_premature");
                release.countDown();
                queue.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
                awaitTd(() -> uiTest(() -> replacementBanner.isShown() && replacement.isEnabled() && replacement.isChecked())
                        && TranscriptDiagnostics.captureToken(dir) != null, "td_ui_recreate_active");
                runSafelyOnMainSync(() -> current.findViewById(R.id.btn_clear_diagnostic_log).performClick());
                clickTd(awaitTdDialog(dlgF, null, "td_ui_recreate_clear_dlg"),
                        android.content.DialogInterface.BUTTON_POSITIVE);
                awaitTd(() -> uiTest(() -> replacementBanner.getVisibility() == View.GONE
                        && replacement.isEnabled() && !replacement.isChecked()) && TranscriptDiagnostics.captureToken(dir) == null,
                        "td_ui_recreate_clear");
            } finally { release.countDown(); }
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            Throwable cleanup = null;
            boolean interrupted = false;
            try {
                removeMonitor(monitor);
            } catch (Throwable t) {
                cleanup = t;
            }
            try {
                Activity closing = current;
                closeCurrent();
                awaitTdDestroyed(closing, "td_ui_close");
                if (prior != closing) awaitTdDestroyed(prior, "td_ui_close_prior");
            } catch (Throwable t) {
                cleanup = recordCleanupError(cleanup, t);
            }
            try {
                queue.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
                waitForIdleSync();
            } catch (Throwable t) {
                if (t instanceof InterruptedException) interrupted = true;
                cleanup = recordCleanupError(cleanup, t);
            }
            try {
                TranscriptDiagnostics.stop(dir);
            } catch (Throwable t) {
                cleanup = recordCleanupError(cleanup, t);
            } finally {
                try {
                    TranscriptDiagnostics.clear(dir);
                } catch (Throwable t) {
                    cleanup = recordCleanupError(cleanup, t);
                }
            }
            try {
                DiagnosticLog.setEnabled(dir, loggingBefore);
            } catch (Throwable t) {
                cleanup = recordCleanupError(cleanup, t);
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (cleanup != null) {
                if (primary != null) {
                    primary.addSuppressed(cleanup);
                } else if (cleanup instanceof Error) {
                    throw (Error) cleanup;
                } else if (cleanup instanceof Exception) {
                    throw (Exception) cleanup;
                } else {
                    throw new AssertionError("td_ui_cleanup", cleanup);
                }
            }
        }
    }

    private void openDiagnostics() {
        ((BottomNavigationView) current.findViewById(R.id.main_navigation)).setSelectedItemId(R.id.navigation_settings);
        if (!current.findViewById(R.id.nav_privacy).performClick() || !current.findViewById(R.id.page_privacy).isShown())
            throw new AssertionError("td_ui_navigation");
    }

    private void verifyIncludeText(androidx.appcompat.app.AlertDialog dialog, boolean available, boolean optIn) {
        runSafelyOnMainSync(() -> {
            CompoundButton box = dialog.findViewById(R.id.include_transcript_text);
            if (box == null || !box.isShown() || box.isChecked() || box.isEnabled() != available)
                throw new AssertionError("td_ui_report_default");
            if (optIn) {
                box.performClick();
                if (!box.isChecked()) throw new AssertionError("td_ui_report_opt_in");
            }
        });
    }

    private boolean uiTest(java.util.function.BooleanSupplier p) { boolean[] r = new boolean[1]; runSafelyOnMainSync(() -> r[0] = p.getAsBoolean()); return r[0]; }
    private void clickTd(androidx.appcompat.app.AlertDialog d, int w) {
        int id = w == android.content.DialogInterface.BUTTON_POSITIVE ? android.R.id.button1
                : w == android.content.DialogInterface.BUTTON_NEGATIVE ? android.R.id.button2
                : w == android.content.DialogInterface.BUTTON_NEUTRAL ? android.R.id.button3 : 0;
        if (id == 0) throw new AssertionError("td_ui_btn_id");
        runSafelyOnMainSync(() -> {
            View b = d.findViewById(id);
            if (b == null || b.getVisibility() != View.VISIBLE || !b.isEnabled() || !b.performClick())
                throw new AssertionError("td_ui_click");
        });
        waitForIdleSync();
    }
    private void awaitTd(java.util.concurrent.Callable<Boolean> ok, String code) throws Exception {
        awaitTd(ok, 5000L, code);
    }
    private void awaitTd(java.util.concurrent.Callable<Boolean> ok, long timeoutMs, String code) throws Exception {
        for (long end = SystemClock.uptimeMillis() + timeoutMs; SystemClock.uptimeMillis() < end; SystemClock.sleep(25)) {
            if (Boolean.TRUE.equals(ok.call())) return; waitForIdleSync();
        }
        throw new AssertionError(code);
    }
    private void awaitTdDestroyed(Activity activity, String code) throws Exception {
        if (activity != null) awaitTd(() -> uiTest(activity::isDestroyed), 12000L, code);
    }
    private static Throwable recordCleanupError(Throwable first, Throwable next) {
        if (first == null) return next;
        first.addSuppressed(next);
        return first;
    }
    private androidx.appcompat.app.AlertDialog awaitTdDialog(java.lang.reflect.Field f, Object prev, String code) throws Exception {
        androidx.appcompat.app.AlertDialog[] box = new androidx.appcompat.app.AlertDialog[1];
        awaitTd(() -> uiTest(() -> {
            try { Object v = f.get(current); if (v != prev && v instanceof androidx.appcompat.app.AlertDialog && ((androidx.appcompat.app.AlertDialog) v).isShowing()) box[0] = (androidx.appcompat.app.AlertDialog) v; } catch (IllegalAccessException ignored) {}
            return box[0] != null;
        }), code);
        return box[0];
    }

    /** Thirty silent seconds before the first write; returns the reported first_input_ms. */
    private long testCallerLateFirstWrite() throws Exception {
        File directory = getTargetContext().getFilesDir();
        boolean basic = DiagnosticLog.isEnabled(directory);
        try {
            DiagnosticLog.setEnabled(directory, true);
            long start = System.currentTimeMillis();
            long silentMs = CallerAudioProviderDeviceTest.runLateFirstWrite(this);
            check(DiagnosticLog.awaitIdleForTest(5000), "caller diagnostics did not drain");
            String log = new String(DiagnosticLog.snapshot(directory), java.nio.charset.StandardCharsets.UTF_8);
            long firstInputMs = -1;
            for (String line : log.split("\n")) {
                int space = line.indexOf(' ');
                if (space <= 0 || !line.contains(" timing ") || !line.contains("route=caller_audio")) continue;
                try {
                    if (Long.parseLong(line.substring(0, space)) < start) continue;
                } catch (NumberFormatException oldOrIncompleteLine) { continue; }
                java.util.regex.Matcher value = java.util.regex.Pattern.compile("first_input_ms=(\\d+)").matcher(line);
                check(firstInputMs < 0 && value.find(), "expected one caller timing line with first_input_ms");
                firstInputMs = Long.parseLong(value.group(1));
            }
            // Measured from job start, which precedes onReadyForSpeech and the silent wait.
            check(firstInputMs >= silentMs && firstInputMs < silentMs + 5000,
                    "first_input_ms=" + firstInputMs + " silent_ms=" + silentMs);
            return firstInputMs;
        } finally {
            DiagnosticLog.setEnabled(directory, basic);
        }
    }

    private void testCallerDiagnostics(File directory) throws Exception {
        File lease = new File(directory, "diagnostic_troubleshooting");
        boolean basic = DiagnosticLog.isEnabled(directory);
        byte[] original = lease.isFile() && lease.length() == 16 ? Files.readAllBytes(lease.toPath()) : null;
        check(!lease.exists() || original != null, "unexpected caller consent fixture");
        try {
            DiagnosticLog.setEnabled(directory, true);
            DiagnosticLog.setTroubleshootingEnabled(directory, true);
            long start = System.currentTimeMillis();
            CallerAudioProviderDeviceTest.run(this);
            check(DiagnosticLog.awaitIdleForTest(5000), "caller diagnostics did not drain");
            String log = new String(DiagnosticLog.snapshot(directory), java.nio.charset.StandardCharsets.UTF_8);
            boolean timing = false, session = false, resources = false;
            for (String line : log.split("\n")) {
                int space = line.indexOf(' ');
                if (space <= 0) continue;
                try {
                    if (Long.parseLong(line.substring(0, space)) < start) continue;
                } catch (NumberFormatException oldOrIncompleteLine) { continue; }
                timing |= line.contains(" timing ") && line.contains("process=service,audio_ms=") && line.contains("duration_ms=");
                if (!line.contains("route=caller_audio")) continue;
                session |= line.contains("phase=capture,reason=start,elapsed_ms=");
                resources |= line.contains(" resource ") && line.contains("cpu_ms=") && line.contains("thermal=");
            }
            check(timing && session && resources, "actual provider JNI/session/resource diagnostics absent");
        } finally {
            DiagnosticLog.setEnabled(directory, basic);
            if (original == null) Files.deleteIfExists(lease.toPath());
            else Files.write(lease.toPath(), original);
        }
    }

    private void testDonationUi() {
        Bundle result = new Bundle();
        java.util.concurrent.atomic.AtomicReference<Intent> launched = new java.util.concurrent.atomic.AtomicReference<>();
        ActivityMonitor monitor = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                if (Intent.ACTION_VIEW.equals(intent.getAction())
                        && intent.getData() != null && "lightning".equals(intent.getData().getScheme())) {
                    launched.set(new Intent(intent));
                    return new ActivityResult(Activity.RESULT_CANCELED, null);
                }
                return null;
            }
        };
        int code = Activity.RESULT_OK;
        try {
            check(getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                    "donation test requires isolated fixture");
            launchMain();
            addMonitor(monitor);
            runSafelyOnMainSync(() -> {
                ((com.google.android.material.bottomnavigation.BottomNavigationView)
                        current.findViewById(R.id.main_navigation)).setSelectedItemId(R.id.navigation_settings);
                current.findViewById(R.id.nav_about).performClick();
                check(current.findViewById(R.id.btn_donate).isShown(), "Donate hidden in About");
                current.findViewById(R.id.btn_donate).performClick();
            });
            Intent intent = launched.get();
            check(intent != null, "Donate did not dispatch Lightning wallet intent");
            check(intent.getData().toString().equals("lightning:npub1jg2qmt3rxjksq65v3nk7dq6yaz2c4uf3qt9epdhxwms2xwd47j2s38a228@npub.cash"),
                    "Donate used a different project address");
            result.putBoolean("donation_ui", true);
            result.putString("scope", "visible Donate button dispatches exact app Lightning address; wallet intent intercepted, no payment");
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            result.putString("failure", error.toString());
        } finally {
            removeMonitor(monitor);
            closeCurrent();
        }
        finish(code, result);
    }

    private void seedUiUpgrade() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_OK;
        try {
            check(getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                    "upgrade seed requires isolated fixture");
            CustomTerms.write(getTargetContext().getFilesDir(), "Synthetic Upgrade");
            AutoStopDelay.set(getTargetContext().getFilesDir(), 5000);
            ThemePrefs.setMode(getTargetContext(), androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES);
            result.putBoolean("seed_ui_upgrade", true);
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            result.putString("failure", error.toString());
        }
        finish(code, result);
    }

    // AppCompat's unused getListView accessor can be removed from a release APK.
    // Exercise the real list installed in the dialog by the shipped layout.
    private static ListView choiceList(View view) {
        if (view instanceof ListView) return (ListView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ListView found = choiceList(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private void testInstalledModelsUi() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_OK;
        File models = new File(getTargetContext().getFilesDir(), "models");
        File first = new File(models, "Synthetic One.gguf");
        File second = new File(models, "Synthetic Two.gguf");
        File staged = new File(models, ".downloads/parakeet-tdt-0.6b-v3-q8.part");
        File validator = new File(models, ".downloads/parakeet-tdt-0.6b-v3-q8.validator");
        boolean ownsInventoryFixtures = false;
        java.util.concurrent.atomic.AtomicReference<ModelDownloadTask.Listener> fakeDownload = new java.util.concurrent.atomic.AtomicReference<>();
        ModelDownloadLifecycle[] downloadOwner = new ModelDownloadLifecycle[1];
        try {
            check(getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                    "inventory fixtures require isolated package");
            check(!first.exists() && !second.exists() && !staged.exists() && !validator.exists(),
                    "inventory fixture already exists");
            launchMain();
            runSafelyOnMainSync(() -> {
                check(current.findViewById(R.id.setup_download).isShown(), "missing explicit download action");
                check(current.findViewById(R.id.setup_compare).isShown(), "comparison hidden in setup");
                check(!current.findViewById(R.id.home_mic).isShown(), "dictation shown without a model");
                check(!ModelDownloadService.OWNER.isRunning(), "download started without consent");
                check(!new File(getTargetContext().getFilesDir(), "active_model").exists(),
                        "opening setup selected a model");
                current.findViewById(R.id.setup_settings).performClick();
                check(current.findViewById(R.id.page_settings).isShown(), "setup settings hidden");
                ((androidx.activity.ComponentActivity) current).getOnBackPressedDispatcher().onBackPressed();
                check(current.findViewById(R.id.home_setup).isShown(), "Back skipped setup");
            });
            closeCurrent();
            ownsInventoryFixtures = true;
            models.mkdirs();
            current = startActivitySync(new Intent(getTargetContext(), ModelsActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            java.lang.reflect.Method refresh = ModelsActivity.class.getDeclaredMethod("refreshList");
            refresh.setAccessible(true);
            runSafelyOnMainSync(() -> {
                check(current.findViewById(R.id.card_recommendation).isShown(), "empty inventory needs recommendation");
                check(!current.findViewById(R.id.card_installed_models).isShown(), "empty inventory shown as installed");
            });
            // Inventory-only placeholders: explicitly unverified, never selected or loaded.
            Files.write(first.toPath(), new byte[]{'G', 'G', 'U', 'F'});
            runSafelyOnMainSync(() -> {
                try { refresh.invoke(current); } catch (Exception error) { throw new AssertionError(error); }
                check(!current.findViewById(R.id.card_recommendation).isShown(), "installed inventory still recommends download");
                check(current.findViewById(R.id.card_installed_models).isShown(), "installed inventory missing from default page");
                check(current.findViewById(R.id.main_navigation).isShown(), "models tab navigation missing");
                android.view.ViewGroup inventory = current.findViewById(R.id.model_list);
                check(inventory.getChildAt(1).performClick(), "private import details missing");
                check(current.findViewById(R.id.models_speed) == null, "private import given unverified speed");
                check(current.findViewById(R.id.models_secondary).isShown(), "delete action missing");
                ((androidx.activity.ComponentActivity) current).getOnBackPressedDispatcher().onBackPressed();
            });
            waitForIdleSync();
            android.graphics.Bitmap inventoryScreen = getUiAutomation().takeScreenshot();
            check(inventoryScreen != null, "inventory screenshot unavailable");
            try (java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                check(inventoryScreen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output),
                        "inventory screenshot failed");
                result.putString("inventory_png", android.util.Base64.encodeToString(
                        output.toByteArray(), android.util.Base64.NO_WRAP));
            } finally { inventoryScreen.recycle(); }
            Files.write(second.toPath(), new byte[]{'G', 'G', 'U', 'F'});
            Files.delete(first.toPath());
            runSafelyOnMainSync(() -> {
                try { refresh.invoke(current); } catch (Exception error) { throw new AssertionError(error); }
                check(!current.findViewById(R.id.card_recommendation).isShown(), "remaining model lost default inventory view");
            });
            Files.delete(second.toPath());
            runSafelyOnMainSync(() -> {
                try { refresh.invoke(current); } catch (Exception error) { throw new AssertionError(error); }
                check(current.findViewById(R.id.card_recommendation).isShown(), "last removal did not restore recommendation");
                check(!current.findViewById(R.id.card_installed_models).isShown(), "last removal left stale inventory");
            });
            runSafelyOnMainSync(() -> {
                androidx.activity.OnBackPressedDispatcher back =
                        ((androidx.activity.ComponentActivity) current).getOnBackPressedDispatcher();
                check(current.findViewById(R.id.models_compare).performClick(), "compare unavailable");
                check(!current.findViewById(R.id.main_navigation).isShown(), "tab bar covers comparison");
                check(current.findViewById(R.id.models_speed).isShown(), "speed row missing");
                check(current.findViewById(R.id.models_left).isClickable()
                        && current.findViewById(R.id.models_right).isClickable(), "cannot change compared models");
                check(current.findViewById(R.id.models_secondary).performClick(), "second model details missing");
                check(current.findViewById(R.id.models_details).isShown(), "technical details missing");
                back.onBackPressed();
                check(current.findViewById(R.id.models_right).isShown(), "back lost comparison");
                back.onBackPressed();
                ModelDescriptor nano = ModelCatalog.findByFileName(ModelCatalog.COHERE_2_NANO_FILE);
                View nanoRow = current.findViewById(R.id.download_catalog).findViewWithTag(nano.id);
                check(nanoRow != null && nanoRow.performClick(), "Cohere Nano missing from quick picker");
                check(current.findViewById(R.id.models_details).isShown(), "Cohere model details missing");
                back.onBackPressed();
                check(current.findViewById(R.id.btn_models_browse).performClick(), "families link missing");
                android.view.ViewGroup catalog = current.findViewById(R.id.download_catalog);
                java.util.Set<String> expected = new java.util.HashSet<>();
                java.util.Set<String> families = new java.util.LinkedHashSet<>();
                for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
                    expected.add(model.id);
                    families.add(model.architecture);
                }
                check(families.containsAll(java.util.Arrays.asList("Granite", "Parakeet", "Whisper", "Canary", "Cohere")),
                        "missing a quick-picker family");
                for (String family : families) {
                    check(catalog.findViewWithTag(family).performClick(), "missing family " + family);
                    for (int i = 0; i < catalog.getChildCount(); i++) {
                        android.view.View row = catalog.getChildAt(i);
                        if (row.getId() != R.id.models_version) continue;
                        String id = (String) row.getTag();
                        check(expected.remove(id), "unexpected or repeated version " + id);
                        check(family.equals(ModelCatalog.findById(id).architecture), "wrong family " + id);
                    }
                    if ("Granite".equals(family)) {
                        check(current.findViewById(R.id.models_primary).performClick(), "compare versions missing");
                        String speed = current.findViewById(R.id.models_speed).getContentDescription().toString();
                        check(speed.contains("Granite Speech 5") && speed.contains("Granite 4.1 2B"),
                                "comparison does not announce both versions");
                        back.onBackPressed();
                    }
                    back.onBackPressed();
                }
                check(expected.isEmpty(), "missing curated versions " + expected);
                verifyPackLanguageSearch((ModelsActivity) current, catalog, back);
                back.onBackPressed();
                check(current.findViewById(R.id.btn_models_import).performClick(), "missing manual import");
                check(current.findViewById(R.id.btn_model_links).isShown(), "manual links missing");
                back.onBackPressed();
                check(!current.findViewById(R.id.card_transfer).isShown(), "browsing started a transfer");
            });
            java.lang.reflect.Field lifecycle = ModelsActivity.class.getDeclaredField("DOWNLOAD_LIFECYCLE");
            lifecycle.setAccessible(true);
            downloadOwner[0] = (ModelDownloadLifecycle) lifecycle.get(null);
            runSafelyOnMainSync(() -> {
                downloadOwner[0].start("parakeet-tdt-0.6b-v3-q8", "catalog", listener -> {
                    fakeDownload.set(listener); listener.onProgress(12, 100); return null;
                });
                check(current.findViewById(R.id.card_transfer).isShown(), "transfer feedback hidden");
                check(!ModelDownloadService.discardInterrupted(current, downloadOwner[0].snapshot()),
                        "discard marked running transfer as interrupted");
                check(!current.findViewById(R.id.card_recommendation).isShown(), "download repeats recommendation action");
                check(((android.widget.TextView) current.findViewById(R.id.text_transfer)).getText()
                        .toString().contains("Parakeet v3 Q8"), "download lost human-readable model identity");
            });
            waitForIdleSync();
            android.graphics.Bitmap transferScreen = getUiAutomation().takeScreenshot();
            check(transferScreen != null, "transfer screenshot unavailable");
            try (java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                check(transferScreen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output), "transfer screenshot failed");
                result.putString("transfer_png", android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP));
            } finally { transferScreen.recycle(); }
            staged.getParentFile().mkdirs();
            Files.write(staged.toPath(), new byte[]{1, 2, 3});
            Files.write(validator.toPath(), new byte[]{4});
            runSafelyOnMainSync(() -> {
                ((androidx.activity.ComponentActivity) current).getOnBackPressedDispatcher().onBackPressed();
                check(current.findViewById(R.id.models_compare).performClick(), "compare unavailable during download");
                androidx.appcompat.app.AlertDialog chooser;
                try {
                    java.lang.reflect.Method change = ModelsActivity.class.getDeclaredMethod("changeComparison", boolean.class);
                    change.setAccessible(true);
                    chooser = (androidx.appcompat.app.AlertDialog) change.invoke(current, true);
                } catch (Exception error) { throw new AssertionError(error); }
                fakeDownload.getAndSet(null).onFailure("Synthetic interruption");
                check(current.findViewById(R.id.models_left) == null, "comparison not replaced by transfer failure");
                ListView choices = choiceList(chooser.getWindow().getDecorView());
                check(choices != null && choices.performItemClick(null, 0, 0), "model choice unavailable");
                check(!chooser.isShowing(), "stale comparison stayed open");
                ModelDownloadLifecycle.Snapshot failure = downloadOwner[0].snapshot();
                check(failure.state == ModelDownloadLifecycle.State.FAILED, "missing interruption");
                check(current.findViewById(R.id.models_primary).isShown(), "missing resume action");
                check(current.findViewById(R.id.btn_cancel_transfer).performClick(), "cannot cancel");
                check(!staged.exists() && !validator.exists(), "cancel left partial bytes");
                check(downloadOwner[0].snapshot().state == ModelDownloadLifecycle.State.IDLE,
                        "cancel did not clear interrupted transfer");
                check(!ModelDownloadService.discardInterrupted(current, failure), "accepted stale failure");
            });
            result.putBoolean("installed_models_ui", true);
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            result.putString("failure", error.toString());
        } finally {
            if (fakeDownload.get() != null) runSafelyOnMainSync(() -> {
                fakeDownload.get().onFailure("Synthetic visual fixture ended");
                downloadOwner[0].clearTerminal();
            });
            closeCurrent();
            try { if (ownsInventoryFixtures) {
                Files.deleteIfExists(first.toPath()); Files.deleteIfExists(second.toPath());
                Files.deleteIfExists(staged.toPath()); Files.deleteIfExists(validator.toPath());
            } }
            catch (Exception error) { code = Activity.RESULT_CANCELED; result.putString("cleanup_failure", error.toString()); }
        }
        finish(code, result);
    }

    /** Exercise real JNI ownership without activating a microphone or returning any audio. */
    private void testPanelOwnership(MainActivity home) throws Exception {
        java.lang.reflect.Method init = RecognizeActivity.class.getDeclaredMethod("initNative", RecognizeActivity.class);
        java.lang.reflect.Method cleanup = RecognizeActivity.class.getDeclaredMethod("cleanupNative");
        java.lang.reflect.Method stop = RecognizeActivity.class.getDeclaredMethod("stopRecording");
        stop.setAccessible(true);
        init.setAccessible(true);
        cleanup.setAccessible(true);
        runSafelyOnMainSync(() -> {
            class Panel extends RecognizeActivity {
                @Override public File getFilesDir() { return home.getFilesDir(); }
                @Override public android.content.res.AssetManager getAssets() { return home.getAssets(); }
                @Override public void onStatusUpdate(String message) { }
            }
            Panel first = new Panel();
            Panel other = new Panel();
            try {
                check((Boolean) init.invoke(first, first), "first panel did not acquire its session");
                check(!(Boolean) init.invoke(other, other), "second panel took the first session");
                cleanup.invoke(other);
                check(!(Boolean) init.invoke(other, other), "foreign cleanup removed an active session");
                stop.invoke(first); // No samples. The hidden error panel may never be destroyed.
                check((Boolean) init.invoke(other, other), "empty recording kept the session");
                cleanup.invoke(first);
                check(!(Boolean) init.invoke(first, first), "stale panel destroyed replacement");
                cleanup.invoke(other);
            } catch (Exception failure) { throw new AssertionError(failure); }
        });
    }

    private void testHomeActivation(MainActivity home) {
        runSafelyOnMainSync(() -> {
            ModelDownloadService.Activation old = ModelDownloadService.beginActivation(home, "previous");
            ModelDownloadService.Activation replacement = ModelDownloadService.beginActivation(home, "new");
            check(!home.findViewById(R.id.home_mic).isEnabled(), "microphone enabled while loading");
            replacement.onStatusUpdate("Error: synthetic missing language");
            old.onStatusUpdate("Ready");
        });
        waitForIdleSync();
        runSafelyOnMainSync(() -> {
            check(home.getString(R.string.ostt_retry_model).contentEquals(
                    ((android.widget.TextView)home.findViewById(R.id.home_mic_label)).getText()),
                    "old model overwrote current failure");
            check(!home.findViewById(R.id.btn_subs_start).isEnabled(), "failed switch enabled subtitles");
            home.onBenchmarkResult(5f, 1f, "");
            check(!home.findViewById(R.id.btn_benchmark).isEnabled()
                    && home.findViewById(R.id.text_bench_result).getVisibility() == View.GONE,
                    "late benchmark showed a speed for a failed model");
            ModelDownloadService.clearActivation();
        });
    }

    private void testRedesignUi() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_OK;
        File files = getTargetContext().getFilesDir();
        File corrections = new File(files, PersonalCorrections.FILE_NAME);
        File preferredWords = new File(files, CustomTerms.FILE_NAME);
        byte[] preferredWordsBefore = null;
        boolean ownsCorrections = false;
        Activity dictionaryLauncher = null;
        try {
            check(getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                    "UI fixtures require isolated package");
            check(CustomTerms.read(getTargetContext().getFilesDir()).terms.contains("Synthetic Upgrade"),
                    "upgrade lost preferred words");
            check(AutoStopDelay.get(getTargetContext().getFilesDir()) == 5000,
                    "upgrade lost pause setting");
            check(ThemePrefs.getMode(getTargetContext()) == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES,
                    "upgrade lost explicit dark theme");
            launchMain();
            MainActivity home = (MainActivity) current;
            dictionaryLauncher = home;
            testPanelOwnership(home);
            testHomeActivation(home);
            result.putBoolean("panel_and_home_ownership", true);
            runSafelyOnMainSync(() -> {
                check(current.findViewById(R.id.btn_models).isShown(), "installed model action hidden");
                check(current.findViewById(R.id.home_mic).isShown(), "one-tap dictation hidden");
                check(!current.findViewById(R.id.setup_download).isShown(), "setup shown after upgrade");
                check(!current.findViewById(R.id.btn_foreground_record).isShown(), "recording promoted on Home");
                check(!current.findViewById(R.id.btn_subs_start).isShown(), "subtitles promoted on Home");
                ((BottomNavigationView)
                        current.findViewById(R.id.main_navigation)).setSelectedItemId(R.id.navigation_settings);
                current.findViewById(R.id.nav_keyboard_settings).performClick();
                check(current.findViewById(R.id.page_keyboard).isShown(), "keyboard page hidden");
                ((androidx.activity.ComponentActivity) current).getOnBackPressedDispatcher().onBackPressed();
                check(current.findViewById(R.id.page_settings).isShown(), "detail Back skipped Settings");
                ((androidx.activity.ComponentActivity) current).getOnBackPressedDispatcher().onBackPressed();
                check(current.findViewById(R.id.page_home).isShown(), "Settings Back missed Home");
                ((BottomNavigationView) current.findViewById(R.id.main_navigation))
                        .setSelectedItemId(R.id.navigation_settings);
            });
            check(!corrections.exists() && PersonalCorrections.isEnabled(files),
                    "unexpected preexisting dictionary fixture");
            preferredWordsBefore = Files.readAllBytes(preferredWords.toPath());
            testPreferredWordsAutosave(home, preferredWords, result);

            byte[] invalid = new byte[]{(byte)0xff, (byte)0xfe};
            Files.write(corrections.toPath(), invalid);
            ownsCorrections = true;
            openDictionaryFromSettings(home);
            check(PersonalCorrections.isEnabled(files),
                    "opening Preferred Words should leave corrections enabled");
            runSafelyOnMainSync(() -> current.findViewById(R.id.dictionary_tab_corrections).performClick());
            // ListView attaches its registered header during layout after the tab click.
            getUiAutomation().waitForIdle(300, 5000);
            runSafelyOnMainSync(() -> {
                check(current.findViewById(R.id.personal_corrections_load_error).isShown(),
                        "saved corrections failure has no recovery message");
                check(!current.findViewById(R.id.personal_corrections_add).isEnabled(),
                        "invalid saved corrections permit replacement without confirmation");
                check(!current.findViewById(R.id.personal_corrections_enabled).isEnabled(),
                        "unreadable rules should disable interaction with the switch");
            });
            check(java.util.Arrays.equals(invalid, Files.readAllBytes(corrections.toPath())),
                    "opening Corrections altered unreadable corrections");
            check(PersonalCorrections.isEnabled(files),
                    "opening Corrections should preserve the enabled setting when rules are unreadable");
            backToDictionarySettings(home, () -> {});
            closeCurrent();
            dictionaryLauncher = null;
            current = startActivitySync(new Intent(getTargetContext(), ModelsActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            java.lang.reflect.Field importField = ModelsActivity.class.getDeclaredField("IMPORT_LIFECYCLE");
            importField.setAccessible(true);
            ModelImportLifecycle imports = (ModelImportLifecycle) importField.get(null);
            java.util.concurrent.atomic.AtomicReference<ModelImportTask.Listener> importListener =
                    new java.util.concurrent.atomic.AtomicReference<>();
            runSafelyOnMainSync(() -> imports.start("synthetic-import.gguf", 100L, importListener::set));
            waitForIdleSync();
            java.lang.reflect.Method refresh = ModelsActivity.class.getDeclaredMethod("refreshList");
            java.lang.reflect.Method recommend = ModelsActivity.class.getDeclaredMethod("updateRecommendation");
            refresh.setAccessible(true); recommend.setAccessible(true);
            runSafelyOnMainSync(() -> {
                try { refresh.invoke(current); recommend.invoke(current); }
                catch (Exception error) { throw new AssertionError(error); }
                check(current.findViewById(R.id.card_transfer).isShown(), "refresh hid import progress");
                check(!current.findViewById(R.id.btn_import).isEnabled(), "import shortcut re-enabled");
                check(!current.findViewById(R.id.main_navigation).isShown(), "import exposed tab navigation");
                check(!current.findViewById(R.id.btn_download_recommended).isEnabled(), "recommended action re-enabled during import");
            });
            runSafelyOnMainSync(() -> importListener.get().onFailure(ModelImportTask.Failure.IMPORT_FAILED));
            waitForIdleSync();
            closeCurrent();
            Files.delete(corrections.toPath());
            launchCorrections();
            getUiAutomation().waitForIdle(300, 5000);
            runSafelyOnMainSync(() -> {
                check(current.findViewById(R.id.personal_corrections_add).isShown(),
                        "empty dictionary did not show the correction controls");
                check(!current.findViewById(R.id.personal_corrections_load_error).isShown(),
                        "an empty corrections list showed a load error");
                check(((CompoundButton) current.findViewById(R.id.personal_corrections_enabled)).isChecked(),
                        "the first correction should work without flipping the switch");
            });
            closeCurrent();
            PersonalCorrections.write(files, "cedar field => CedarField\n");
            launchCorrections();
            runSafelyOnMainSync(() -> {
                check(!current.findViewById(R.id.personal_corrections_load_error).isShown(),
                        "a valid corrections list showed a load error");
                current.findViewById(R.id.personal_corrections_add).performClick();
            });
            java.lang.reflect.Field dialogField = CustomTermsActivity.class.getDeclaredField("entryDialog");
            dialogField.setAccessible(true);
            androidx.appcompat.app.AlertDialog draft = (androidx.appcompat.app.AlertDialog) dialogField.get(current);
            StringBuilder draftText = new StringBuilder();
            for (int line = 0; line < 6000; line++) {
                draftText.append("synthetic mishearing ").append(line).append('\n');
            }
            String unsaved = draftText.toString();
            runSafelyOnMainSync(() -> {
                ((android.widget.EditText) draft.findViewById(R.id.personal_correction_original)).setText(unsaved);
                ((android.widget.EditText) draft.findViewById(R.id.personal_correction_replacement)).setText("Synthetic Written");
            });
            ActivityMonitor monitor = addMonitor(CustomTermsActivity.class.getName(), null, false);
            runSafelyOnMainSync(() -> current.recreate());
            Activity restored = waitForMonitorWithTimeout(monitor, 8000);
            removeMonitor(monitor);
            check(restored != null && restored != current, "dictionary recreation not observed");
            current = restored;
            waitForIdleSync();
            androidx.appcompat.app.AlertDialog restoredDraft =
                    (androidx.appcompat.app.AlertDialog) dialogField.get(current);
            runSafelyOnMainSync(() -> {
                ListView rows = current.findViewById(R.id.personal_corrections_rows);
                check(rows.isShown() && rows.getCount() - rows.getHeaderViewsCount() - rows.getFooterViewsCount() == 1,
                        "rotation lost the Corrections section or saved rules");
                check(restoredDraft != null && restoredDraft.isShowing(), "rotation lost correction dialog");
                check(((android.widget.EditText) restoredDraft.findViewById(R.id.personal_correction_original))
                        .getText().toString().equals(unsaved), "rotation lost the multiline draft");
                restoredDraft.findViewById(android.R.id.button2).performClick();
                check(restoredDraft.isShowing(), "rotation lost unsaved draft discard guard");
            });
            closeCurrent();
            result.putBoolean("redesign_ui", true);
            result.putString("checks", "setup hierarchy; secondary recording/subtitles; nested Back; Preferred Words autosave and Clear; invalid corrections preserved");
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            result.putString("failure", error.toString());
            java.io.StringWriter trace = new java.io.StringWriter();
            error.printStackTrace(new java.io.PrintWriter(trace));
            result.putString("failure_stack", trace.toString());
        } finally {
            if (dictionaryLauncher != null && dictionaryLauncher != current) {
                Activity launcher = dictionaryLauncher;
                runSafelyOnMainSync(launcher::finish);
            }
            closeCurrent();
            try {
                try {
                    if (preferredWordsBefore != null) Files.write(preferredWords.toPath(), preferredWordsBefore);
                } finally {
                    if (ownsCorrections) {
                        try {
                            PersonalCorrections.setEnabled(files, true);
                        } finally {
                            Files.deleteIfExists(corrections.toPath());
                        }
                    }
                }
            }
            catch (Exception error) { code = Activity.RESULT_CANCELED; result.putString("cleanup_failure", error.toString()); }
        }
        finish(code, result);
    }

    private void testPreferredWordsAutosave(MainActivity home, File words, Bundle result) throws Exception {
        openDictionaryFromSettings(home);
        openBulkWordEditor();
        String initialText = "  North Ridge  \nCopper Finch";
        runSafelyOnMainSync(() -> {
            EditText editor = current.findViewById(R.id.custom_terms_editor);
            editor.setText(initialText);
            editor.setSelection(4);
        });
        waitForPreferredWordsIdle();
        check(readPreferredWords(words).equals("North Ridge\nCopper Finch\n"),
                "idle preferred words edit did not autosave canonical text");
        runSafelyOnMainSync(() -> {
            EditText editor = current.findViewById(R.id.custom_terms_editor);
            check(editor.getText().toString().equals(initialText) && editor.getSelectionStart() == 4,
                    "autosave rewrote the active preferred words editor");
            editor.setText("North Ridge\nSilver Reed");
            current.findViewById(R.id.dictionary_bulk_done).performClick();
        });
        waitForIdleSync();
        runSafelyOnMainSync(() -> {
            current.findViewById(R.id.dictionary_tab_corrections).performClick();
            check(readPreferredWords(words).equals("North Ridge\nSilver Reed\n"),
                    "leaving Preferred Words for Corrections did not flush the edit");
            current.findViewById(R.id.dictionary_tab_words).performClick();
        });
        openBulkWordEditor();
        String backText = "North Ridge\nBlue Spruce\n";
        runSafelyOnMainSync(() -> {
            EditText editor = current.findViewById(R.id.custom_terms_editor);
            editor.setText("North Ridge\nBlue Spruce");
            ((CustomTermsActivity) current).getOnBackPressedDispatcher().onBackPressed();
            check(!current.isFinishing() && current.findViewById(R.id.dictionary_add_word).isShown(),
                    "bulk editor Back did not return to saved words");
        });
        backToDictionarySettings(home, () -> {});
        check(readPreferredWords(words).equals(backText),
                "immediately leaving Dictionary with Back lost the preferred words edit");

        openDictionaryFromSettings(home);
        openBulkWordEditor();
        String invalidText = "North Ridge\n<|invalid|>";
        runSafelyOnMainSync(() -> {
            EditText editor = current.findViewById(R.id.custom_terms_editor);
            check(editor.getText().toString().equals(backText),
                    "reopening Dictionary did not restore the saved preferred words");
            editor.setText(invalidText);
        });
        waitForPreferredWordsIdle();
        check(readPreferredWords(words).equals(backText),
                "invalid preferred words replaced the last valid save");
        String fixedText = "North Ridge\nCopper Fern\n";
        runSafelyOnMainSync(() -> {
            EditText editor = current.findViewById(R.id.custom_terms_editor);
            TextInputLayout input = current.findViewById(R.id.custom_terms_input);
            check(input.getError() != null && editor.getText().toString().equals(invalidText),
                    "invalid preferred words draft or inline error was lost");
            editor.setText("North Ridge\nCopper Fern");
        });
        waitForPreferredWordsIdle();
        check(readPreferredWords(words).equals(fixedText), "fixing preferred words did not resume autosave");
        runSafelyOnMainSync(() -> {
            TextInputLayout input = current.findViewById(R.id.custom_terms_input);
            check(input.getError() == null, "valid preferred words kept the validation error");
            current.findViewById(R.id.dictionary_bulk_done).performClick();
        });
        waitForIdleSync();
        putDictionaryScreenshot(result, "preferred_words_png");
        openBulkWordEditor();

        confirmPreferredWordsClear("android:id/button2", android.R.string.cancel);
        check(readPreferredWords(words).equals(fixedText), "canceling Clear changed preferred words");
        confirmPreferredWordsClear("android:id/button1", R.string.custom_terms_clear);
        check(CustomTerms.read(words.getParentFile()).terms.isEmpty(),
                "confirming Clear did not remove the preferred words");
        runSafelyOnMainSync(() -> {
            EditText editor = current.findViewById(R.id.custom_terms_editor);
            check(editor.length() == 0, "confirming Clear did not empty the preferred words editor");
            current.findViewById(R.id.dictionary_bulk_done).performClick();
        });
        waitForIdleSync();
        checkPreferredWordRows(words);
        backToDictionarySettings(home, () -> {});
    }

    private void openBulkWordEditor() {
        waitForIdleSync();
        runSafelyOnMainSync(() -> {
            check(current.findViewById(R.id.dictionary_preferred_section).performClick(),
                    "missing Edit list action");
            check(current.findViewById(R.id.custom_terms_editor).isShown(),
                    "the bulk editor did not open");
        });
    }

    private void checkPreferredWordRows(File words) throws Exception {
        java.lang.reflect.Field field = CustomTermsActivity.class.getDeclaredField("entryDialog");
        field.setAccessible(true);
        runSafelyOnMainSync(() -> current.findViewById(R.id.dictionary_add_word).performClick());
        androidx.appcompat.app.AlertDialog add = (androidx.appcompat.app.AlertDialog) field.get(current);
        runSafelyOnMainSync(() -> {
            EditText word = add.findViewById(R.id.dictionary_word);
            word.setText("   ");
            add.findViewById(android.R.id.button1).performClick();
            check(add.isShowing(), "saved a blank preferred word");
            word.setText("  Silver   Reed  ");
            add.findViewById(android.R.id.button1).performClick();
            check(!add.isShowing(), "preferred word did not save");
        });
        waitForIdleSync();
        check(readPreferredWords(words).equals("Silver Reed\n"), "word was not normalized");
        runSafelyOnMainSync(() -> current.findViewById(R.id.dictionary_add_word).performClick());
        androidx.appcompat.app.AlertDialog second = (androidx.appcompat.app.AlertDialog) field.get(current);
        runSafelyOnMainSync(() -> {
            EditText word = second.findViewById(R.id.dictionary_word);
            word.setText("silver reed");
            second.findViewById(android.R.id.button1).performClick();
            check(second.isShowing() && readPreferredWords(words).equals("Silver Reed\n"),
                    "duplicate silently replaced another preferred word");
            word.setText("Blue Spruce");
            second.findViewById(android.R.id.button1).performClick();
            check(!second.isShowing(), "could not fix duplicate preferred word");
        });
        waitForIdleSync();
        runSafelyOnMainSync(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            rows.setSelectionFromTop(rows.getHeaderViewsCount(), 0);
        });
        waitForIdleSync();
        runSafelyOnMainSync(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            visibleDictionaryEntry(rows, 0).performClick();
        });
        androidx.appcompat.app.AlertDialog edit = (androidx.appcompat.app.AlertDialog) field.get(current);
        runSafelyOnMainSync(() -> {
            EditText word = edit.findViewById(R.id.dictionary_word);
            check(word.getText().toString().equals("Silver Reed"), "wrong preferred word opened");
            word.setText("SilverReed");
            edit.findViewById(android.R.id.button1).performClick();
            check(!edit.isShowing(), "word edit did not save");
        });
        check(readPreferredWords(words).equals("SilverReed\nBlue Spruce\n"),
                "editing one preferred word changed list order");
    }

    private static void waitForPreferredWordsIdle() throws InterruptedException {
        CountDownLatch elapsed = new CountDownLatch(1);
        // Wait beyond the autosave delay without navigating away and forcing a flush.
        new Handler(Looper.getMainLooper()).postDelayed(elapsed::countDown, 500);
        check(elapsed.await(5, TimeUnit.SECONDS), "preferred words editor did not reach its autosave idle window");
    }

    private static String readPreferredWords(File words) {
        try {
            return new String(Files.readAllBytes(words.toPath()), StandardCharsets.UTF_8);
        } catch (java.io.IOException error) {
            throw new AssertionError("could not read the preferred words fixture", error);
        }
    }

    private void confirmPreferredWordsClear(String buttonId, int labelResource) throws TimeoutException {
        UiAutomation automation = getUiAutomation();
        AccessibilityServiceInfo info = automation.getServiceInfo();
        int originalFlags = info.flags;
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        automation.setServiceInfo(info);
        String label = current.getString(labelResource);
        String title = current.getString(R.string.custom_terms_clear_title);
        try {
            runSafelyOnMainSync(() -> check(current.findViewById(R.id.custom_terms_clear).performClick(),
                    "preferred words Clear did not handle the click"));
            automation.waitForIdle(300, 5000);
            for (AccessibilityWindowInfo window : automation.getWindows()) {
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null || root.findAccessibilityNodeInfosByText(title).isEmpty()) continue;
                for (AccessibilityNodeInfo button : root.findAccessibilityNodeInfosByViewId(buttonId)) {
                    if (button.getText() != null && label.equalsIgnoreCase(button.getText().toString())
                            && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        waitForIdleSync();
                        return;
                    }
                }
            }
            throw new AssertionError("preferred words Clear confirmation is missing " + label);
        } finally {
            info.flags = originalFlags;
            automation.setServiceInfo(info);
        }
    }

    private void openDictionaryFromSettings(MainActivity home) {
        ActivityMonitor monitor = addMonitor(CustomTermsActivity.class.getName(), null, false);
        try {
            runSafelyOnMainSync(() -> {
                check(home.findViewById(R.id.page_settings).isShown(), "Dictionary launcher is not on Settings");
                BottomNavigationView navigation = home.findViewById(R.id.main_navigation);
                navigation.setSelectedItemId(R.id.navigation_dictionary);
            });
            Activity dictionary = waitForMonitorWithTimeout(monitor, 8000);
            check(dictionary != null, "Dictionary navigation did not open the editor");
            current = dictionary;
        } finally {
            removeMonitor(monitor);
        }
        waitForIdleSync();
        runSafelyOnMainSync(() -> check(current.findViewById(R.id.dictionary_preferred_section).isShown(),
                "Dictionary navigation did not open Preferred Words"));
    }

    private void backToDictionarySettings(MainActivity home, Runnable beforeBack) throws InterruptedException {
        CountDownLatch resumed = new CountDownLatch(1);
        LifecycleEventObserver observer = (source, event) -> {
            if (event == Lifecycle.Event.ON_RESUME) resumed.countDown();
        };
        Activity dictionary = current;
        try {
            runSafelyOnMainSync(() -> {
                home.getLifecycle().addObserver(observer);
                beforeBack.run();
                ((CustomTermsActivity) dictionary).getOnBackPressedDispatcher().onBackPressed();
                check(dictionary.isFinishing(), "Dictionary Back did not close the editor");
            });
            check(resumed.await(8, TimeUnit.SECONDS), "Dictionary Back did not resume its Settings launcher");
        } finally {
            runSafelyOnMainSync(() -> home.getLifecycle().removeObserver(observer));
        }
        current = home;
        waitForIdleSync();
        runSafelyOnMainSync(() -> check(home.findViewById(R.id.page_settings).isShown(),
                "Settings was not visible after its activity resumed"));
    }

    private void testCorrectionGroups() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_OK;
        File files = getTargetContext().getFilesDir();
        File corrections = new File(files, PersonalCorrections.FILE_NAME);
        boolean ownsFixture = false;
        try {
            check(getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                    "correction fixtures require isolated package");
            check(!corrections.exists() && PersonalCorrections.isEnabled(files),
                    "unexpected preexisting correction data");
            ownsFixture = true;
            PersonalCorrections.write(files, "cobalt felt => Cobalt Field\n"
                    + "cobalt fields => Cobalt Field\ncobalt filled => Cobalt Field\nipf => IPF\n");
            launchCorrections();
            runSafelyOnMainSync(() -> {
                ListView rows = current.findViewById(R.id.personal_corrections_rows);
                check(!current.findViewById(R.id.personal_corrections_load_error).isShown(),
                        "saved corrections showed a load error");
                check(rows.getCount() - rows.getHeaderViewsCount() - rows.getFooterViewsCount() == 2,
                        "one row should represent the three aliases");
                check(rows.getLastVisiblePosition() >= rows.getCount() - rows.getFooterViewsCount() - 1,
                        "correction rows are not visible");
            });
            putDictionaryScreenshot(result, "corrections_list_png");
            runSafelyOnMainSync(() -> {
                ListView rows = current.findViewById(R.id.personal_corrections_rows);
                visibleDictionaryEntry(rows, 0).findViewById(R.id.personal_correction_edit).performClick();
            });
            java.lang.reflect.Field dialogField = CustomTermsActivity.class.getDeclaredField("entryDialog");
            dialogField.setAccessible(true);
            androidx.appcompat.app.AlertDialog editor =
                    (androidx.appcompat.app.AlertDialog) dialogField.get(current);
            waitForIdleSync();
            runSafelyOnMainSync(() -> {
                android.widget.EditText heard = editor.findViewById(R.id.personal_correction_original);
                check(heard.getText().toString().equals("cobalt felt\ncobalt fields\ncobalt filled"),
                        "editor did not restore three separate aliases");
                android.widget.EditText written = editor.findViewById(R.id.personal_correction_replacement);
                check(written.getText().toString().equals("Cobalt Field"), "shared replacement lost");
            });
            putDictionaryScreenshot(result, "correction_editor_png");
            runSafelyOnMainSync(() -> {
                android.widget.EditText heard = editor.findViewById(R.id.personal_correction_original);
                heard.setText("cobalt felt\ncobalt fielded");
                editor.findViewById(android.R.id.button1).performClick();
                check(!editor.isShowing(), "valid group edit could not save");
            });
            check(PersonalCorrections.read(files).storedText.equals(
                    "cobalt felt => Cobalt Field\ncobalt fielded => Cobalt Field\nipf => IPF\n"),
                    "editing aliases did not leave the intended rules on disk");
            check(PersonalCorrections.isEnabled(files), "group edit disabled corrections");
            checkShortCorrectionWindow(files, dialogField);
            result.putBoolean("short_corrections_window", true);
            closeCurrent();
            checkInactiveCorrectionSave(files, dialogField);
            closeCurrent();
            StringBuilder full = new StringBuilder();
            for (int index = 0; index < PersonalCorrections.MAX_RULES; index++) {
                StringBuilder key = new StringBuilder();
                for (int value = index, place = 0; place < 3 || value > 0;
                        value /= 26, place++) {
                    key.append((char) ('a' + value % 26));
                }
                full.append(key).append(" => ")
                        .append(key.toString().toUpperCase(java.util.Locale.ROOT)).append('\n');
            }
            PersonalCorrections.write(files, full.toString());
            long start = SystemClock.elapsedRealtime();
            launchCorrections();
            result.putLong("full_list_open_ms", SystemClock.elapsedRealtime() - start);
            runSafelyOnMainSync(() -> {
                ListView rows = current.findViewById(R.id.personal_corrections_rows);
                check(rows.getCount() - rows.getHeaderViewsCount() - rows.getFooterViewsCount() == PersonalCorrections.MAX_RULES,
                        "maximum dictionary did not load");
                check(rows.getChildCount() > 0 && rows.getChildCount() < 50,
                        "the full dictionary must recycle rows");
                check(!current.findViewById(R.id.personal_corrections_add).isEnabled(),
                        "the editor accepted a new group at capacity");
                rows.setSelection(rows.getCount() - rows.getFooterViewsCount() - 1);
            });
            waitForIdleSync();
            runSafelyOnMainSync(() -> {
                ListView rows = current.findViewById(R.id.personal_corrections_rows);
                visibleDictionaryEntry(rows, PersonalCorrections.MAX_RULES - 1);
            });
            result.putBoolean("correction_groups", true);
        } catch (Throwable error) {
            code = Activity.RESULT_CANCELED;
            result.putString("failure", error.toString());
        } finally {
            closeCurrent();
            if (ownsFixture) {
                try {
                    PersonalCorrections.setEnabled(files, true);
                    Files.deleteIfExists(corrections.toPath());
                } catch (Exception error) {
                    code = Activity.RESULT_CANCELED;
                    result.putString("cleanup_failure", error.toString());
                }
            }
        }
        finish(code, result);
    }

    private void checkInactiveCorrectionSave(File files, java.lang.reflect.Field dialogField)
            throws Exception {
        PersonalCorrections.setEnabled(files, false);
        String legacy = "roughly ½ => Roughly Half\nblank target => \u00A0\n";
        DictionaryFiles.write(files, PersonalCorrections.FILE_NAME, legacy);
        launchCorrections();
        runSafelyOnMainSync(() -> {
            check(current.findViewById(R.id.personal_corrections_paused).isShown(),
                    "turning off corrections needs a visible paused notice");
            android.widget.TextView warning = current.findViewById(R.id.personal_corrections_load_error);
            check(warning.isShown() && warning.getText().toString().equals(
                    current.getString(R.string.dictionary_corrections_inactive_warning)),
                    "the legacy rule needs an actionable warning");
            current.findViewById(R.id.personal_corrections_add).performClick();
        });
        androidx.appcompat.app.AlertDialog edit = (androidx.appcompat.app.AlertDialog) dialogField.get(current);
        runSafelyOnMainSync(() -> {
            ((android.widget.EditText) edit.findViewById(R.id.personal_correction_original))
                    .setText("cedar field");
            ((android.widget.EditText) edit.findViewById(R.id.personal_correction_replacement))
                    .setText("CedarField");
            edit.findViewById(android.R.id.button1).performClick();
            check(!edit.isShowing(), "valid correction could not save beside the legacy rule");
        });
        check(!PersonalCorrections.isEnabled(files), "saving enabled exact corrections unexpectedly");
        waitForIdleSync();
        runSafelyOnMainSync(() -> {
            // The release target can strip Material's generated R classes.
            android.content.res.Resources resources = current.getResources();
            String resourcePackage = resources.getResourcePackageName(R.id.personal_corrections_add);
            int messageId = resources.getIdentifier("snackbar_text", "id", resourcePackage);
            int actionId = resources.getIdentifier("snackbar_action", "id", resourcePackage);
            check(messageId != 0 && actionId != 0, "saved-off message resources are missing");
            android.widget.TextView message = current.findViewById(messageId);
            check(message != null && message.getText().toString().equals(
                    current.getString(R.string.dictionary_corrections_saved_off)),
                    "saving while off needs visible guidance");
            View action = current.findViewById(actionId);
            check(action != null && action.performClick(), "saved-off message lacks its Turn on action");
        });
        check(PersonalCorrections.isEnabled(files), "Turn on did not persist");
        runSafelyOnMainSync(() ->
                check(!current.findViewById(R.id.personal_corrections_paused).isShown(),
                        "the paused notice did not clear when corrections resumed"));
        check(PersonalCorrections.read(files).storedText.equals(
                legacy + "cedar field => CedarField\n"),
                "Turn on changed the saved rules");
        runSafelyOnMainSync(() ->
                current.findViewById(R.id.personal_corrections_add).performClick());
        androidx.appcompat.app.AlertDialog blank =
                (androidx.appcompat.app.AlertDialog) dialogField.get(current);
        runSafelyOnMainSync(() -> {
            ((android.widget.EditText) blank.findViewById(R.id.personal_correction_original))
                    .setText("new blank target");
            ((android.widget.EditText) blank.findViewById(R.id.personal_correction_replacement))
                    .setText("\u00A0");
            blank.findViewById(android.R.id.button1).performClick();
            check(blank.isShowing(), "a new blank replacement was accepted");
        });
        check(PersonalCorrections.read(files).storedText.equals(
                legacy + "cedar field => CedarField\n"), "invalid save changed the file");
    }

    private void checkShortCorrectionWindow(File files, java.lang.reflect.Field dialogField)
            throws Exception {
        runSafelyOnMainSync(() -> {
            ViewGroup content = current.findViewById(android.R.id.content);
            View root = content.getChildAt(0);
            ViewGroup.LayoutParams layout = root.getLayoutParams();
            layout.height = Math.round(240 * current.getResources().getDisplayMetrics().density);
            root.setLayoutParams(layout);
        });
        awaitTd(() -> uiTest(() -> {
            ViewGroup content = current.findViewById(android.R.id.content);
            View root = content.getChildAt(0);
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            return root.getHeight() == root.getLayoutParams().height && rows.getHeight() > 0
                    && rows.canScrollVertically(1);
        }), "short window cannot scroll to correction rows");
        runSafelyOnMainSync(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            rows.setSelectionFromTop(rows.getHeaderViewsCount(), 0);
        });
        awaitTd(() -> uiTest(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            return !rows.isLayoutRequested() && rows.getFirstVisiblePosition() == rows.getHeaderViewsCount();
        }), "short window did not position the first correction");
        runSafelyOnMainSync(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            visibleDictionaryEntry(rows, 0).findViewById(R.id.personal_correction_edit).performClick();
        });
        androidx.appcompat.app.AlertDialog edit = (androidx.appcompat.app.AlertDialog) dialogField.get(current);
        runSafelyOnMainSync(() -> {
            check(edit != null && edit.isShowing(), "short window could not open the editor");
            ((android.widget.EditText) edit.findViewById(R.id.personal_correction_original))
                    .setText("cobalt fields");
            edit.findViewById(android.R.id.button1).performClick();
            check(!edit.isShowing(), "short window could not save the edit");
        });
        check(PersonalCorrections.read(files).storedText.equals("cobalt fields => Cobalt Field\nipf => IPF\n"),
                "short-window edit did not persist");
        runSafelyOnMainSync(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            rows.setSelectionFromTop(rows.getHeaderViewsCount(), 0);
        });
        awaitTd(() -> uiTest(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            return !rows.isLayoutRequested() && rows.getFirstVisiblePosition() == rows.getHeaderViewsCount();
        }), "short window did not position the first correction");
        runSafelyOnMainSync(() -> {
            ListView rows = current.findViewById(R.id.personal_corrections_rows);
            visibleDictionaryEntry(rows, 0).findViewById(R.id.personal_correction_edit).performClick();
        });
        androidx.appcompat.app.AlertDialog remove = (androidx.appcompat.app.AlertDialog) dialogField.get(current);
        runSafelyOnMainSync(() -> remove.findViewById(android.R.id.button3).performClick());
        getUiAutomation().waitForIdle(300, 5000);
        String label = current.getString(R.string.personal_corrections_remove);
        AccessibilityNodeInfo dialog = getUiAutomation().getRootInActiveWindow();
        check(dialog != null, "short window did not show the removal confirmation");
        boolean confirmed = false;
        for (AccessibilityNodeInfo button : dialog.findAccessibilityNodeInfosByText(label)) {
            if (button.isClickable() && button.getText() != null && label.equalsIgnoreCase(button.getText().toString())) {
                confirmed = button.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                if (confirmed) break;
            }
        }
        check(confirmed, "short window could not confirm removal");
        waitForIdleSync();
        check(PersonalCorrections.read(files).storedText.equals("ipf => IPF\n"),
                "short-window removal did not persist");
    }

    private static View visibleDictionaryEntry(ListView rows, int groupIndex) {
        int childIndex = rows.getHeaderViewsCount() + groupIndex - rows.getFirstVisiblePosition();
        View row = rows.getChildAt(childIndex);
        check(row != null, "correction group is outside the viewport");
        return row;
    }

    private void launchCorrections() {
        current = startActivitySync(new Intent(getTargetContext(), CustomTermsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        waitForIdleSync();
        runSafelyOnMainSync(() -> current.findViewById(R.id.dictionary_tab_corrections).performClick());
        waitForIdleSync();
    }

    private void putDictionaryScreenshot(Bundle result, String key) throws Exception {
        getUiAutomation().waitForIdle(300, 5000);
        android.graphics.Bitmap screenshot = getUiAutomation().takeScreenshot();
        check(screenshot != null, "dictionary screenshot unavailable");
        try (java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output),
                    "dictionary screenshot failed");
            result.putString(key, android.util.Base64.encodeToString(output.toByteArray(),
                    android.util.Base64.NO_WRAP));
        } finally {
            screenshot.recycle();
        }
    }

    private void launchMain() {
        current = startActivitySync(new Intent(getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        waitForIdleSync();
    }

    private void closeCurrent() {
        if (current == null) return;
        runSafelyOnMainSync(() -> current.finish());
        waitForIdleSync();
        current = null;
    }

    private static void verifyPackLanguageSearch(ModelsActivity activity, android.view.ViewGroup catalog,
                                                  androidx.activity.OnBackPressedDispatcher back) {
        check(catalog.findViewWithTag(ModelCatalog.TINY_ASR).performClick(), "TinyASR catalog missing");
        check(countPackRows(catalog) == 16, "catalog must show all 16 packs before searching");
        View find = activity.findViewById(R.id.models_pack_find_action);
        check(find.isShown() && find.performClick(), "find control must be visible and actionable");
        android.widget.EditText query = activity.findViewById(R.id.models_pack_query);
        query.setText("English");
        check(countPackRows(catalog) == 2 && catalog.findViewWithTag("tinyasr-en-es-it-pt") != null
                && catalog.findViewWithTag("tinyasr-en-ru-uk") != null, "English should find both packs");
        query.setText("Español");
        check(countPackRows(catalog) == 1, "Español should find one pack");
        check(catalog.findViewWithTag("tinyasr-en-es-it-pt").performClick(), "Spanish pack details missing");
        check(activity.findViewById(R.id.models_details).isShown(), "search result did not open details");
        back.onBackPressed();
        query = activity.findViewById(R.id.models_pack_query);
        check(query.getText().toString().equals("Español") && countPackRows(catalog) == 1,
                "returning from details lost the language filter");
        query.setText("Deutsch");
        check(countPackRows(catalog) == 1 && catalog.findViewWithTag("tinyasr-fr-de") != null,
                "Deutsch should find the French/German pack");
        query.setText("Afrikaans");
        ModelDescriptor nordic = ModelCatalog.findById("tinyasr-nl-sv-no-da-is-af");
        View pack = catalog.findViewWithTag(nordic.id);
        check(countPackRows(catalog) == 1 && pack != null, "Afrikaans should find the six-language pack");
        java.util.ArrayList<View> labels = new java.util.ArrayList<>();
        pack.findViewsWithText(labels, ModelPresentation.languageList(nordic), View.FIND_VIEWS_WITH_TEXT);
        check(pack.isFocusable() && pack.isClickable() && !labels.isEmpty(),
                "the matching row must retain its full language list and action");
        query.setText("Japan");
        labels.clear();
        catalog.findViewsWithText(labels, activity.getString(R.string.models_pack_no_matches),
                View.FIND_VIEWS_WITH_TEXT);
        check(countPackRows(catalog) == 0 && !labels.isEmpty(), "a missing language should show empty guidance");
        query.setText("");
        check(countPackRows(catalog) == 16, "clearing the field lost packs");
        back.onBackPressed();
        check(activity.findViewById(R.id.models_pack_query) == null && countPackRows(catalog) == 16,
                "back should close search and keep the catalog open");
        back.onBackPressed();
        check(catalog.findViewWithTag(ModelCatalog.TINY_ASR) != null, "back lost the families page");

        android.widget.LinearLayout header = new android.widget.LinearLayout(activity);
        android.widget.EditText largeInput = new ModelsUi(activity).packTitle(header, ModelCatalog.TINY_ASR,
                "Afrikaans", () -> {}, ignored -> {}, true, null);
        largeInput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 2 * largeInput.getTextSize());
        float density = activity.getResources().getDisplayMetrics().density;
        int width = Math.round(density * 272);
        header.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        header.layout(0, 0, width, header.getMeasuredHeight());
        View close = header.findViewById(R.id.models_pack_find_action);
        check(close.getWidth() >= Math.round(density * 48) && close.getHeight() >= Math.round(density * 48),
                "large text reduced the search action touch target");
        check(largeInput.getRight() <= close.getLeft() || close.getRight() <= largeInput.getLeft(),
                "large text made the search field and action overlap");
    }

    private static int countPackRows(android.view.ViewGroup catalog) {
        int rows = 0;
        for (int position = 0; position < catalog.getChildCount(); position++) {
            if (catalog.getChildAt(position).getId() == R.id.models_version) rows++;
        }
        return rows;
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
