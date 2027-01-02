package dev.notune.transcribe;

import android.annotation.TargetApi;
import android.content.ContextParams;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.net.Uri;
import android.os.Process;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.RecognitionSupport;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Exposes the offline transcriber as a system speech-to-text provider via
 * {@link android.speech.RecognitionService}. This is the API that keyboards
 * (Microsoft SwiftKey, Gboard, …) use through {@link SpeechRecognizer} to find
 * and drive an on-device recognizer.
 *
 * <p>Because the service is declared in the manifest, it is discoverable at all
 * times — even when the app process is not running or has been force-stopped by
 * the OS — so {@code SpeechRecognizer.isRecognitionAvailable()} stays true and
 * keyboards no longer report that "Google Speech Services aren't installed".
 *
 * <p>The heavy lifting (capture, silence endpointing, model inference) happens in
 * native code ({@code src/recog_service.rs}); this class only bridges the
 * {@link RecognitionService.Callback} to it.
 *
 * <p>Two independent request slots: one microphone request and one caller-audio
 * request ({@link RecognizerIntent#EXTRA_AUDIO_SOURCE}). Caller audio opens no
 * microphone and is transcribed as background work on the shared engine, so a
 * long one neither blocks nor is cancelled by a microphone request from another
 * app (or by OSTT's own keyboard). A second caller-audio request while one runs
 * receives {@link SpeechRecognizer#ERROR_RECOGNIZER_BUSY}.
 */
public class VoiceRecognitionService extends RecognitionService {

    private static final String TAG = "OfflineVoiceInput";
    /** Rate the model runs at, and the assumed rate when a caller sends audio without saying. */
    private static final int SAMPLE_RATE_HZ = 16000;

    /** Reject a request when its explicit language cannot be verified or honored. */
    public static final String EXTRA_REQUIRE_LANGUAGE =
            "app.offlinespeechtotext.extra.REQUIRE_LANGUAGE";

    static {
        try {
            NativeLibraries.load();
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native libraries", e);
        }
    }

    /** Concurrent sessions: one microphone request plus one caller-audio request. */
    private static final int MAX_SESSIONS = 2;

    private static final int CALLER_JOB_NONE = 0;
    private static final int CALLER_JOB_INPUT_CLOSED = 2;
    private static final long CALLER_WATCH_MS = 2_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** One request slot. Fields are written on the main thread. */
    private static final class Slot {
        final String route;
        volatile Callback callback;
        long generation;
        /** Calling app of the live request, or -1 when unknown (before API 28). */
        int uid = -1;
        volatile TroubleshootingSession troubleshooting;

        Slot(String route) {
            this.route = route;
        }
    }

    private final Slot mic = new Slot("microphone");
    private final Slot caller = new Slot("caller_audio");
    private final Slot file = new Slot("file");
    private FileRequest fileRequest;

    @Override
    public void onCreate() {
        super.onCreate();
        DiagnosticLog.event(getFilesDir(), "service_state",
                "state=created,version_code=" + BuildConfig.VERSION_CODE);
    }

    @Override
    @TargetApi(33)
    public void onCheckRecognitionSupport(Intent intent, SupportCallback callback) {
        RecognitionSupport support = null;
        int error = SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT;
        try {
            // The file extension depends on grants belonging to the caller. The API 33
            // callback has no caller identity, so permission is checked at start.
            if (!intent.hasExtra(FileTranscriptionContract.EXTRA_AUDIO_URI)) {
                RecognitionModelReadiness readiness = modelReadiness(intent, true);
                List<String> languages = Collections.singletonList(readiness.languageTag == null
                        ? RecognitionModelReadiness.DEFAULT_LANGUAGE : readiness.languageTag);
                switch (readiness.state) {
                    case READY:
                        support = new RecognitionSupport.Builder()
                                .setInstalledOnDeviceLanguages(languages).build();
                        break;
                    case PENDING:
                        support = new RecognitionSupport.Builder()
                                .setPendingOnDeviceLanguages(languages).build();
                        break;
                    case SETUP_REQUIRED:
                        support = new RecognitionSupport.Builder()
                                .setSupportedOnDeviceLanguages(languages).build();
                        break;
                    case COMMITTED_FILE_MISSING:
                        if (readiness.languageTag == null) {
                            support = new RecognitionSupport.Builder()
                                    .setSupportedOnDeviceLanguages(languages).build();
                        }
                        break;
                    case UNSUPPORTED:
                        error = SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED;
                        break;
                    case INVALID:
                        error = SpeechRecognizer.ERROR_CLIENT;
                        break;
                    default:
                        break;
                }
            }
        } catch (IOException unavailable) {
            Log.d(TAG, "model selection unavailable for support check");
        } catch (RuntimeException malformed) {
            error = SpeechRecognizer.ERROR_CLIENT;
        }
        try {
            if (support == null) callback.onError(error);
            else callback.onSupportResult(support);
        } catch (RuntimeException disconnected) {
            Log.d(TAG, "support callback unavailable", disconnected);
        }
    }

    private RecognitionModelReadiness modelReadiness(Intent intent, boolean requireLanguage)
            throws IOException {
        ModelDescriptor transfer = inProgressModel();
        try (NativeSelectionBridge.Guard selection = NativeSelectionBridge.enter(getFilesDir())) {
            return modelReadiness(intent, requireLanguage, transfer, selection);
        }
    }

    private static ModelDescriptor inProgressModel() {
        ModelDownloadLifecycle.Snapshot download = ModelDownloadService.OWNER.snapshot();
        return download.state == ModelDownloadLifecycle.State.RUNNING
                ? ModelCatalog.findById(download.modelId) : null;
    }

    private RecognitionModelReadiness modelReadiness(
            Intent intent, boolean requireLanguage, ModelDescriptor transfer,
            NativeSelectionBridge.Guard selection) throws IOException {
        String requested = null;
        if (intent.hasExtra(RecognizerIntent.EXTRA_LANGUAGE)) {
            requested = intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE);
            if (requested == null) requested = "";
        }
        return RecognitionModelReadiness.evaluateRequest(getFilesDir(), BuildConfig.HAS_BUNDLED_MODEL,
                transfer, requested, requireLanguage, selection::tinyAsrRoutes);
    }

    private static int readinessError(RecognitionModelReadiness readiness) {
        switch (readiness.state) {
            case READY: return 0;
            case INVALID: return SpeechRecognizer.ERROR_CLIENT;
            case UNSUPPORTED: return SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED;
            // Keep user's existing recognition path for imports with unknown language support.
            case UNKNOWN: return readiness.languageTag == null
                    ? 0 : SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED;
            default: return SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE;
        }
    }

    private static String pinModel(RecognitionModelReadiness readiness, long revision) {
        if (readiness.modelFile == null) return null;
        try {
            String identity = snapshotModelIdentity(readiness.modelFile.getPath());
            return identity == null ? null : revision + "|" + identity;
        } catch (UnsatisfiedLinkError unavailable) {
            return null;
        }
    }

    private static String nativeLanguage(RecognitionModelReadiness readiness) {
        return readiness.languageTag == null
                ? null : Locale.forLanguageTag(readiness.languageTag).getLanguage();
    }

    /**
     * Android 13+ admits at most this many sessions at once (the default is one);
     * the slots below decide what each may do.
     */
    @Override
    public int getMaxConcurrentSessionsCount() {
        return MAX_SESSIONS;
    }

    @Override
    protected void onStartListening(Intent recognizerIntent, Callback callback) {
        ParcelFileDescriptor callerAudio = callerAudioSource(recognizerIntent);
        RecognitionModelReadiness readiness;
        String modelIdentity;
        try {
            if (recognizerIntent == null) throw new IllegalArgumentException();
            boolean requireLanguage = recognizerIntent.getBooleanExtra(EXTRA_REQUIRE_LANGUAGE, false);
            ModelDescriptor transfer = inProgressModel();
            try (NativeSelectionBridge.Guard selection = NativeSelectionBridge.enter(getFilesDir())) {
                readiness = modelReadiness(recognizerIntent, requireLanguage, transfer, selection);
                modelIdentity = pinModel(readiness, selection.revision);
            }
        } catch (IOException unavailable) {
            closeQuietly(callerAudio);
            try { callback.error(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE); }
            catch (RemoteException ignored) {}
            return;
        } catch (RuntimeException malformed) {
            closeQuietly(callerAudio);
            try { callback.error(SpeechRecognizer.ERROR_CLIENT); } catch (RemoteException ignored) {}
            return;
        }
        int requesterUid = callingUid(callback);
        FailureReasonProvider.clear(requesterUid);
        if (readiness.state == RecognitionModelReadiness.State.COMMITTED_FILE_MISSING) {
            closeQuietly(callerAudio);
            FailureReasonProvider.record(requesterUid, RecognitionFailure.Reason.NO_MODEL);
            try { callback.error(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE); }
            catch (RemoteException ignored) {}
            return;
        }
        // The caller's own words for this request; handed to its native job and nowhere else.
        String biasingWords = biasingWords(recognizerIntent);
        if (hasExtra(recognizerIntent, RecognizerIntent.EXTRA_AUDIO_SOURCE) && callerAudio == null) {
            try { callback.error(SpeechRecognizer.ERROR_CLIENT); } catch (RemoteException ignored) {}
            return;
        }
        int modelRejection = readiness.modelFile != null && modelIdentity == null
                ? SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE : readinessError(readiness);
        String language = nativeLanguage(readiness);
        if (hasExtra(recognizerIntent, FileTranscriptionContract.EXTRA_AUDIO_URI)) {
            boolean ambiguous = callerAudio != null;
            closeQuietly(callerAudio);
            Uri audio = uriExtra(recognizerIntent, FileTranscriptionContract.EXTRA_AUDIO_URI);
            boolean outputRequested = hasExtra(recognizerIntent, FileTranscriptionContract.EXTRA_OUTPUT_URI);
            Uri output = outputRequested
                    ? uriExtra(recognizerIntent, FileTranscriptionContract.EXTRA_OUTPUT_URI) : null;
            // Check the request before it may take over a finished caller job,
            // so a request that will fail anyway never costs that job its result.
            int rejection = fileRequestRejection(audio, output, outputRequested, callback, ambiguous);
            if (rejection == 0) rejection = modelRejection;
            if (rejection == 0) preemptFinishedCallerJob(callingUid(callback));
            if (file.callback != null || caller.callback != null) {
                refuseBusy("file", file.callback != null ? file : caller, callback);
                return;
            }
            NativeCallbacks target = claim(file, callback);
            startListeningFromFile(audio, output, callback, rejection, target,
                    biasingWords, language, modelIdentity);
            return;
        }
        if (callerAudio != null && modelRejection == 0) preemptFinishedCallerJob(callingUid(callback));
        Callback previous = mic.callback;
        RecognitionSessionPolicy.Action action = RecognitionSessionPolicy.admit(
                callerAudio != null, caller.callback != null || file.callback != null,
                previous != null && previous != callback);
        if (action == RecognitionSessionPolicy.Action.REFUSE_BUSY) {
            // One caller-audio job at a time; never cancel the running one.
            closeQuietly(callerAudio);
            refuseBusy("caller_audio", caller.callback != null ? caller : file, callback);
            return;
        }
        if (action == RecognitionSessionPolicy.Action.START_BACKGROUND) {
            NativeCallbacks target = claim(caller, callback);
            Log.i(TAG, "service caller_audio: start");
            startListeningFromCallerAudio(recognizerIntent, callback, callerAudio, target,
                    biasingWords, language, modelIdentity, modelRejection);
            if (caller.callback == callback && caller.generation == target.generation) {
                watchCallerJob(callback, target.generation, false);
            }
            return;
        }

        // Android can deliver a replacement request before the dead caller's
        // cancellation reaches us (for example during a fast app/editor
        // switch). Retire the previous microphone request first so the new one
        // never receives a false error from the stale process-wide owner, and
        // tell the replaced caller (busy, as a refused request is told) so it
        // never waits for a result that cannot come. A caller-audio job in the
        // other slot is left alone.
        retire(mic, "replaced");
        try {
            cancelNative();
        } catch (Throwable t) {
            Log.e(TAG, "stale-session cleanup failed", t);
        }
        if (action == RecognitionSessionPolicy.Action.REPLACE_MICROPHONE) {
            Log.i(TAG, "service microphone: replacing the previous request (busy sent to it)");
            DiagnosticLog.recognizerError(getFilesDir(), SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
            FailureReasonProvider.record(callingUid(previous), RecognitionFailure.Reason.BUSY);
            try { previous.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY); } catch (RemoteException ignored) {}
        }
        NativeCallbacks target = claim(mic, callback);
        Log.i(TAG, "service microphone: start" + (caller.callback != null
                ? " (caller-audio job keeps running)" : ""));

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO not granted — open the app to grant it");
            safeError(mic, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
            return;
        }

        if (modelRejection != 0) {
            safeError(mic, modelRejection);
            return;
        }
        try {
            startListening(target, biasingWords, language, modelIdentity);
            mainHandler.postDelayed(() -> {
                if (mic.callback == callback && mic.generation == target.generation && !target.readyDelivered) {
                    try { cancelNative(); } catch (Throwable ignored) { }
                    // Never ready within 15 s: the cause (capture or engine) is not known here, so
                    // the code stays ERROR_AUDIO and no cause is claimed beyond the capture.
                    safeError(mic, SpeechRecognizer.ERROR_AUDIO, RecognitionFailure.Reason.MIC_UNAVAILABLE);
                }
            }, 15_000L);
        } catch (Throwable t) {
            Log.e(TAG, "startListening failed", t);
            safeError(mic, SpeechRecognizer.ERROR_CLIENT);
        }
    }

    /** Refuses a background request with busy; logcat names the holder, diagnostics stay content-free. */
    private void refuseBusy(String route, Slot holder, Callback requester) {
        int requesterUid = callingUid(requester);
        Log.i(TAG, "service " + route + ": busy, refusing a second request; held by " + holder.route
                + " for " + appLabel(holder.uid) + ", requested by " + appLabel(requesterUid));
        FailureReasonProvider.record(requesterUid, RecognitionFailure.Reason.BUSY);
        try { requester.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY); } catch (RemoteException ignored) {}
        DiagnosticLog.recognizerError(getFilesDir(), SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
    }

    /**
     * A caller-audio job whose input already ended only has decoding left. A request from a
     * different app takes over its slot instead of being refused; the old caller hears busy.
     */
    private void preemptFinishedCallerJob(int requesterUid) {
        Callback holder = caller.callback;
        if (holder == null) return;
        boolean inputClosed;
        try {
            inputClosed = callerJobState() == CALLER_JOB_INPUT_CLOSED;
        } catch (Throwable t) {
            return;
        }
        if (!RecognitionSessionPolicy.mayPreempt(inputClosed, caller.uid, requesterUid)) return;
        Log.i(TAG, "service caller_audio: input ended, " + appLabel(requesterUid)
                + " takes over from " + appLabel(caller.uid) + " (busy sent to it)");
        deliverError(caller, holder, SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
        try {
            cancelCallerAudio();
        } catch (Throwable t) {
            Log.e(TAG, "cancelCallerAudio failed", t);
        }
    }

    /**
     * Ends a caller-audio request whose native job is gone without a delivered callback, so a
     * lost result can never hold the slot. Two misses in a row: native clears its job just
     * before it posts the final callback, which then lands within milliseconds.
     */
    private void watchCallerJob(Callback callback, long generation, boolean missedOnce) {
        mainHandler.postDelayed(() -> {
            if (caller.callback != callback || caller.generation != generation) return;
            boolean missing;
            try {
                missing = callerJobState() == CALLER_JOB_NONE;
            } catch (Throwable t) {
                missing = false;
            }
            if (missing && missedOnce) {
                Log.w(TAG, "service caller_audio: native job ended without a callback");
                deliverError(caller, callback, SpeechRecognizer.ERROR_SERVER,
                        RecognitionFailure.Reason.JOB_LOST);
                return;
            }
            watchCallerJob(callback, generation, missing);
        }, CALLER_WATCH_MS);
    }

    private static int callingUid(Callback callback) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? callback.getCallingUid() : -1;
    }

    /** Logcat-only identity of a calling app; never written to diagnostics. */
    private String appLabel(int uid) {
        if (uid < 0) return "unknown app";
        String name = null;
        try { name = getPackageManager().getNameForUid(uid); } catch (RuntimeException ignored) {}
        return (name != null ? name : "unknown") + " (uid " + uid + ")";
    }

    /** Installs {@code callback} in {@code slot} and returns the exact native target for it. */
    private NativeCallbacks claim(Slot slot, Callback callback) {
        ++slot.generation;
        slot.callback = callback;
        slot.uid = callingUid(callback);
        slot.troubleshooting = TroubleshootingSession.start(this, "service", slot.route);
        return new NativeCallbacks(slot, callback);
    }

    /** Releases {@code slot} immediately and returns its troubleshooting session to finish. */
    private TroubleshootingSession detach(Slot slot) {
        ++slot.generation;
        slot.callback = null;
        slot.uid = -1;
        TroubleshootingSession session = slot.troubleshooting;
        slot.troubleshooting = null;
        if (slot == file) cancelFileRequest();
        return session;
    }

    /** Empties {@code slot}; late native callbacks for its old request are dropped. */
    private void retire(Slot slot, String reason) {
        TroubleshootingSession session = detach(slot);
        if (session != null) session.finish(reason);
    }

    private static void closeQuietly(ParcelFileDescriptor descriptor) {
        if (descriptor == null) return;
        try { descriptor.close(); } catch (java.io.IOException ignored) {}
    }

    /**
     * Caller audio only: this many milliseconds at the start of the supplied audio come from
     * the caller's previous request for the same recording. They are never transcribed into this
     * result; they only show whether its first word continues a sentence. Accepted range: 0 to 5000.
     * Send it only to a build whose service declares the meta-data
     * {@code app.offlinespeechtotext.capability.CALLER_AUDIO_CONTEXT_EDGES}.
     */
    public static final String EXTRA_LEADING_CONTEXT_MS =
            "app.offlinespeechtotext.extra.LEADING_CONTEXT_MS";

    /**
     * Caller audio only: this many milliseconds at the end of the supplied audio come from the
     * caller's next request for the same recording. They are never transcribed into this result;
     * they only show whether its last words end a sentence. Close the descriptor after writing
     * the complete request including its context. An interrupted framed request returns an
     * audio error. Accepted range: 0 to 8000.
     */
    public static final String EXTRA_TRAILING_CONTEXT_MS =
            "app.offlinespeechtotext.extra.TRAILING_CONTEXT_MS";

    private static int contextDuration(Intent intent, String extra) {
        return intent.hasExtra(extra) ? intent.getIntExtra(extra, -1) : 0;
    }

    /**
     * Transcribes audio the caller captured itself, read from
     * {@link RecognizerIntent#EXTRA_AUDIO_SOURCE}, instead of opening the microphone here.
     *
     * <p>This is the only path by which an ordinary app can drive this recognizer on a device where
     * it is not the system-selected one. {@code SpeechRecognitionManagerServiceImpl.checkPrivilege}
     * grants {@code BIND_INCLUDE_CAPABILITIES} only to the component named in
     * {@code Settings.Secure.VOICE_RECOGNITION_SERVICE}, the configured on-device recognizer, or a
     * preinstalled one. Every other recognizer is bound with plain {@code BIND_AUTO_CREATE} and so
     * never holds the while-in-use microphone capability that a "only while using the app"
     * RECORD_AUDIO grant requires, which makes the RECORD_AUDIO proxy note in
     * {@code RecognitionService.dispatchStartListening} fail and the caller receive
     * {@code ERROR_INSUFFICIENT_PERMISSIONS}. Since Android 17 removed the recognizer picker from
     * Settings, most users cannot select this app at all, so that describes every third-party
     * caller. Taking the audio from the caller sidesteps it: the caller already holds the
     * microphone it is recording with, and this service opens no microphone of its own.
     *
     * <p>The caller owns the endpoint on this path: the utterance ends when it closes the
     * descriptor or calls {@code stopListening}, never on a pause. Trailing-silence endpointing is
     * a microphone-mode heuristic, and applying it to supplied audio would truncate any recording
     * that contains one. Requests with declared edge context require the complete stream and EOF.
     */
    private void startListeningFromCallerAudio(Intent recognizerIntent, Callback callback,
            ParcelFileDescriptor callerAudio, NativeCallbacks target, String biasingWords,
            String language, String modelIdentity, int rejection) {
        attributeSessionToCaller(callback);

        if (rejection != 0) {
            closeQuietly(callerAudio);
            safeError(caller, rejection);
            return;
        }

        int sampleRate;
        int channelCount;
        int encoding;
        int leadingMs;
        int trailingMs;
        try {
            sampleRate = recognizerIntent.getIntExtra(
                    RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE_HZ);
            channelCount = recognizerIntent.getIntExtra(
                    RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
            encoding = recognizerIntent.getIntExtra(
                    RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            leadingMs = contextDuration(recognizerIntent, EXTRA_LEADING_CONTEXT_MS);
            trailingMs = contextDuration(recognizerIntent, EXTRA_TRAILING_CONTEXT_MS);
        } catch (RuntimeException malformed) {
            closeQuietly(callerAudio);
            safeError(caller, SpeechRecognizer.ERROR_CLIENT);
            return;
        }

        int fd;
        try {
            fd = callerAudio.detachFd();
        } catch (RuntimeException unusable) {
            closeQuietly(callerAudio);
            Log.e(TAG, "audio source descriptor unusable", unusable);
            safeError(caller, SpeechRecognizer.ERROR_AUDIO);
            return;
        }

        try {
            // Native owns the descriptor as soon as the JNI entry point runs, even on failure.
            boolean started = startListeningFromAudioSource(target, fd, sampleRate, channelCount,
                    encoding, biasingWords, language, modelIdentity, leadingMs, trailingMs);
            if (!started) {
                Log.e(TAG, "service caller_audio: native start failed before any callback");
                safeError(caller, SpeechRecognizer.ERROR_SERVER, RecognitionFailure.Reason.ENGINE_FAILED);
            }
        } catch (UnsatisfiedLinkError unavailable) {
            closeQuietly(ParcelFileDescriptor.adoptFd(fd));
            Log.e(TAG, "caller audio backend unavailable", unavailable);
            safeError(caller, SpeechRecognizer.ERROR_SERVER, RecognitionFailure.Reason.ENGINE_FAILED);
        } catch (RuntimeException failed) {
            Log.e(TAG, "startListeningFromAudioSource failed", failed);
            safeError(caller, SpeechRecognizer.ERROR_CLIENT);
        }
    }

    /** Returns the error a file request would fail with, or 0 when it can start. */
    private int fileRequestRejection(Uri audio, Uri output, boolean outputRequested,
            Callback callback, boolean hasCallerAudio) {
        boolean callerIsSelf = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && callback.getCallingUid() == Process.myUid();
        if (!FileTranscriptionContract.acceptRequest(
                FileTranscriptionAccess.scheme(audio), FileTranscriptionAccess.isOwnProvider(this, audio),
                FileTranscriptionAccess.scheme(output), FileTranscriptionAccess.isOwnProvider(this, output),
                outputRequested && output == null, hasCallerAudio, callerIsSelf)) {
            return SpeechRecognizer.ERROR_CLIENT;
        }
        int uid = callingUid(callback);
        if (!FileTranscriptionAccess.callerCanAccess(this, audio, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                || (outputRequested && !FileTranscriptionAccess.callerCanAccess(
                        this, output, uid, Intent.FLAG_GRANT_WRITE_URI_PERMISSION))) {
            return SpeechRecognizer.ERROR_CLIENT;
        }
        return 0;
    }

    /**
     * Transcribes an existing audio file named by {@link FileTranscriptionContract#EXTRA_AUDIO_URI}.
     *
     * <p>The caller grants read access to a {@code content:} Uri before {@code startListening};
     * nothing here opens a microphone or launches an activity, so a caller running as a
     * foreground service with the screen locked is served the same way. The session is
     * attributed to the caller for the same reason as caller-supplied audio: the platform's
     * RECORD_AUDIO data-delivery note guards a microphone this path never opens.
     *
     * <p>Decoding and inference use the bounded file pipeline shared with the share screen,
     * with no interactive timeout, silence stop or session cap. The final transcript arrives
     * through {@code onResults}; when {@link FileTranscriptionContract#EXTRA_OUTPUT_URI} is
     * present it is first written there as UTF-8, and a failed write fails the request.
     * {@code stopListening} does not end a file request early; {@code cancel} discards it.
     */
    private void startListeningFromFile(Uri audio, Uri output, Callback callback, int rejection,
            NativeCallbacks target, String biasingWords, String language, String modelIdentity) {
        attributeSessionToCaller(callback);
        if (rejection != 0) {
            safeError(file, rejection);
            return;
        }

        FileRequest request = new FileRequest(target, biasingWords, language, modelIdentity);
        fileRequest = request;
        // Provider calls may block on another process: keep them off the main thread.
        Thread opener = new Thread(() -> request.open(audio, output), "transcribe-file-open");
        opener.start();
    }

    private void cancelFileRequest() {
        FileRequest request = fileRequest;
        fileRequest = null;
        if (request != null) request.cancel();
    }

    private static boolean hasExtra(Intent intent, String name) {
        try {
            return intent != null && intent.hasExtra(name);
        } catch (Throwable t) {
            // Unparcelable extras from another process make the whole request malformed.
            return false;
        }
    }
    @SuppressWarnings("deprecation")
    private static Uri uriExtra(Intent intent, String name) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return intent.getParcelableExtra(name, Uri.class);
            }
            Object value = intent.getParcelableExtra(name);
            return value instanceof Uri ? (Uri) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** One file request. Every terminal path goes through the request's exact callbacks. */
    private final class FileRequest implements FileTranscription.Listener {
        private final NativeCallbacks target;
        private final String biasingWords;
        private final String language;
        private final String modelIdentity;
        private volatile boolean cancelled;
        private FileTranscription job;
        private ParcelFileDescriptor output;

        FileRequest(NativeCallbacks target, String biasingWords, String language, String modelIdentity) {
            this.target = target;
            this.biasingWords = biasingWords;
            this.language = language;
            this.modelIdentity = modelIdentity;
        }

        /** Worker thread: separate a missing grant from undecodable audio, then start. */
        void open(Uri audio, Uri outputUri) {
            if (!FileTranscriptionAccess.canRead(VoiceRecognitionService.this, audio)) {
                finishWithFailure(FileTranscriptionContract.Failure.CLIENT);
                return;
            }
            ParcelFileDescriptor opened = null;
            if (outputUri != null) {
                // Open before decoding so an unwritable destination fails in milliseconds,
                // not after a long file has been transcribed. It stays empty until success.
                opened = FileTranscriptionAccess.openForWrite(VoiceRecognitionService.this, outputUri);
                if (opened == null) {
                    finishWithFailure(FileTranscriptionContract.Failure.CLIENT);
                    return;
                }
            }
            FileTranscription created = new FileTranscription(
                    VoiceRecognitionService.this, audio, false, this, biasingWords,
                    language, modelIdentity);
            synchronized (this) {
                if (cancelled) {
                    closeQuietly(opened);
                    return;
                }
                output = opened;
                job = created;
            }
            created.start();
        }

        void cancel() {
            FileTranscription running;
            ParcelFileDescriptor pending;
            synchronized (this) {
                cancelled = true;
                running = job;
                pending = output;
                job = null;
                output = null;
            }
            if (running != null) running.cancel();
            closeQuietly(pending);
        }

        private synchronized ParcelFileDescriptor takeOutput() {
            ParcelFileDescriptor taken = output;
            output = null;
            return taken;
        }

        private void finishWithFailure(FileTranscriptionContract.Failure failure) {
            closeQuietly(takeOutput());
            if (cancelled) return;
            int outcome = failure == FileTranscriptionContract.Failure.NO_SPEECH ? 2 : 3;
            if (failure != FileTranscriptionContract.Failure.NO_MODEL
                    && failure != FileTranscriptionContract.Failure.BUSY
                    && failure != FileTranscriptionContract.Failure.ENGINE) {
                target.onRecognitionOutcome(outcome, 0);
            }
            target.onError(FileTranscriptionContract.recognizerError(failure));
        }

        @Override public void onStatus(String status) {
            target.onStatusUpdate(status);
        }
        @Override public void onReady() {
            if (!cancelled) target.onReadyForSpeech();
        }
        @Override public void onPartial(String text) { }
        @Override public void onProgress(long decodedSamples, long durationUs) { }
        @Override public void onDecodeComplete() {
            if (!cancelled) target.onEndOfSpeech();
        }
        @Override public void onResult(String text, long audioMs, long computeMs) {
            ParcelFileDescriptor destination = takeOutput();
            if (cancelled) {
                closeQuietly(destination);
                return;
            }
            if (destination != null && !FileTranscriptionAccess.write(destination, text)) {
                finishWithFailure(FileTranscriptionContract.Failure.CLIENT);
                return;
            }
            if (cancelled) return;
            target.onTranscriptionMetrics(audioMs, computeMs, 0);
            target.onRecognitionOutcome(0, audioMs);
            target.onResults(text);
        }
        @Override public void onFailure(FileTranscriptionContract.Failure failure) {
            finishWithFailure(failure);
        }
    }

    /**
     * The words the caller sent for this request ({@code RecognizerIntent.EXTRA_BIASING_STRINGS},
     * accepted on every Android version), cleaned and bounded, or null. They are merged with
     * the user's own preferred words for this one request. They are never stored, shown,
     * logged or returned, so nothing about them is reported here either.
     */
    private static String biasingWords(Intent recognizerIntent) {
        try {
            return BiasingWords.sanitize(recognizerIntent.getStringArrayListExtra(BiasingWords.EXTRA));
        } catch (Throwable t) {
            // A list of another type, or one that cannot be read, is no list.
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private ParcelFileDescriptor callerAudioSource(Intent recognizerIntent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return recognizerIntent.getParcelableExtra(
                        RecognizerIntent.EXTRA_AUDIO_SOURCE, ParcelFileDescriptor.class);
            }
            return recognizerIntent.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE);
        } catch (Throwable t) {
            Log.w(TAG, "audio source extra unreadable", t);
            return null;
        }
    }

    /**
     * Declares that this session's sensitive data is attributed to the caller.
     *
     * <p>{@code RecognitionService} treats the creation of a caller attribution context as the
     * service taking over blame, and skips its own RECORD_AUDIO proxy note for the session. That
     * note is what fails for a recognizer the platform has not selected, and on this path there is
     * nothing left for it to guard: the caller opened the microphone, and the audio arrives as a
     * descriptor it already owns.
     */
    private void attributeSessionToCaller(Callback callback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        try {
            createContext(
                    new ContextParams.Builder()
                            .setNextAttributionSource(callback.getCallingAttributionSource())
                            .build());
        } catch (Throwable t) {
            Log.w(TAG, "caller attribution refused", t);
        }
    }

    @Override
    protected void onStopListening(Callback callback) {
        if (callback == null) return;
        if (callback == file.callback) return;
        if (callback == caller.callback) {
            try {
                stopCallerAudio();
            } catch (Throwable t) {
                Log.e(TAG, "stopCallerAudio failed", t);
            }
            return;
        }
        if (callback != mic.callback) return;
        if (mic.troubleshooting != null) mic.troubleshooting.event("processing", "stop");
        try {
            stopListening();
        } catch (Throwable t) {
            Log.e(TAG, "stopListening failed", t);
        }
    }

    @Override
    protected void onCancel(Callback callback) {
        if (callback == null) return;
        if (callback == file.callback) {
            retire(file, "cancel");
            return;
        }
        if (callback == caller.callback) {
            Log.i(TAG, "service caller_audio: cancelled by the caller");
            retire(caller, "cancel");
            try {
                cancelCallerAudio();
            } catch (Throwable t) {
                Log.e(TAG, "cancelCallerAudio failed", t);
            }
            return;
        }
        if (callback != mic.callback) return;
        Log.i(TAG, "service microphone: cancelled by the caller");
        retire(mic, "cancel");
        try {
            cancelNative();
        } catch (Throwable t) {
            Log.e(TAG, "cancel failed", t);
        }
    }

    @Override
    public void onDestroy() {
        // A live request must not wait for a result that can no longer come.
        int gone = RecognitionSessionPolicy.destroyedError(Build.VERSION.SDK_INT);
        for (Slot slot : new Slot[] { mic, caller, file }) {
            Callback cb = slot.callback;
            retire(slot, "destroy");
            if (cb != null) {
                Log.i(TAG, "service " + slot.route + ": error " + gone + " (service destroyed)");
                FailureReasonProvider.record(callingUid(cb), RecognitionFailure.Reason.SERVICE_STOPPED);
                try { cb.error(gone); } catch (RemoteException ignored) {}
            }
        }
        try {
            destroyNative();
        } catch (Throwable t) {
            Log.e(TAG, "destroyNative failed", t);
        }
        super.onDestroy();
    }

    // --- Callbacks invoked from native code, delivered on the main thread -----
    // Each is called through a request's NativeCallbacks, which has already
    // checked that the slot still belongs to that request.

    private void deliverReadyForSpeech(Callback cb) {
        try { cb.readyForSpeech(new Bundle()); } catch (RemoteException ignored) {}
    }

    private void deliverBeginningOfSpeech(Callback cb) {
        try { cb.beginningOfSpeech(); } catch (RemoteException ignored) {}
    }

    private void deliverRmsChanged(Callback cb, float rmsdB) {
        try { cb.rmsChanged(rmsdB); } catch (RemoteException ignored) {}
    }

    private void deliverEndOfSpeech(Slot slot, Callback cb) {
        if (slot.troubleshooting != null) slot.troubleshooting.event("processing", "end");
        try { cb.endOfSpeech(); } catch (RemoteException ignored) {}
    }

    private void deliverResults(Slot slot, Callback cb, String text) {
        // Release the slot before Binder IPC and diagnostic I/O so an immediate follow-up
        // request from the caller can never observe a stale busy slot.
        TroubleshootingSession troubleshooting = detach(slot);
        ArrayList<String> hypotheses = new ArrayList<>();
        hypotheses.add(text);
        Bundle bundle = new Bundle();
        bundle.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, hypotheses);
        bundle.putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, new float[] { -1.0f });
        boolean delivered = false;
        try { cb.results(bundle); delivered = true; } catch (RemoteException ignored) {}
        String reason = delivered ? "delivered" : "callback_failed";
        Log.i(TAG, "service " + slot.route + ": results " + reason);
        DiagnosticLog.event(getFilesDir(), "callback_delivery", "process=service,reason=" + reason);
        if (troubleshooting != null) troubleshooting.finish(reason);
    }

    private void deliverError(Slot slot, Callback cb, int errorCode) {
        deliverError(slot, cb, errorCode, RecognitionFailure.forCode(errorCode));
    }

    /** Sends the framework code and records the finer reason the caller may query afterwards. */
    private void deliverError(Slot slot, Callback cb, int errorCode, RecognitionFailure.Reason reason) {
        int uid = callingUid(cb);
        TroubleshootingSession troubleshooting = detach(slot);
        FailureReasonProvider.record(uid, reason);
        Log.i(TAG, "service " + slot.route + ": error " + errorCode + " (" + reason.wire + ")");
        DiagnosticLog.recognizerError(getFilesDir(), errorCode);
        try { cb.error(errorCode); } catch (RemoteException ignored) {}
        if (troubleshooting != null) troubleshooting.finish("error");
    }

    /** Invoked by the shared engine loader during model warm-up; UI-less here. */
    public void onStatusUpdate(String status) {
        DiagnosticLog.event(getFilesDir(), "service_state",
                "state=" + NativeStatus.diagnosticLabel(status));
    }

    /** Content-free timing emitted only when the user opted into diagnostics. */
    public void onTranscriptionMetrics(long audioMs, long computeMs, int threads) {
        DiagnosticLog.transcriptionTiming(getFilesDir(), "service", audioMs, computeMs, threads);
    }

    /**
     * Where a caller-audio request's time went, alongside the timing line above: first
     * byte and end of input (since start), model warm-up, inference queueing, decode, and
     * end of input to result. Negative means the stage never happened and is omitted.
     */
    public void onCallerAudioTiming(long firstInputMs, long inputMs, long warmupMs,
            long gateWaitMs, long decodeMs, long stopWaitMs) {
        StringBuilder detail = new StringBuilder("process=service,route=caller_audio");
        appendTiming(detail, "first_input_ms", firstInputMs);
        appendTiming(detail, "input_ms", inputMs);
        appendTiming(detail, "warmup_ms", warmupMs);
        appendTiming(detail, "gate_wait_ms", gateWaitMs);
        appendTiming(detail, "decode_ms", decodeMs);
        appendTiming(detail, "stop_wait_ms", stopWaitMs);
        DiagnosticLog.event(getFilesDir(), "timing", detail.toString());
    }

    private static void appendTiming(StringBuilder detail, String key, long ms) {
        if (ms >= 0) detail.append(',').append(key).append('=').append(ms);
    }

    private static long troubleshootingId(Slot slot) {
        TroubleshootingSession session = slot.troubleshooting;
        return session == null ? 0L : session.id();
    }

    private void onWindowPlan(Slot slot, long sessionId, long rawLimitMs, int plannedWindows) {
        TroubleshootingSession session = slot.troubleshooting;
        if (session != null && session.id() == sessionId) session.windowPlan(rawLimitMs, plannedWindows);
    }

    private void onPipelineMetrics(Slot slot, long sessionId, long prepareMs, long decodeMs, long postprocessMs, long stopWaitMs, int windows, int family, int warm) {
        TroubleshootingSession session = slot.troubleshooting;
        if (session != null && session.id() == sessionId) session.pipeline(prepareMs, decodeMs, postprocessMs, stopWaitMs, windows, family, warm);
    }

    /** Fixed numeric native outcome; never implies that empty recognition was silent audio. */
    private void onRecognitionOutcome(Slot slot, int reason, long audioMs) {
        DiagnosticLog.recognitionOutcome(getFilesDir(), reason, audioMs);
        if (slot.troubleshooting != null) {
            String[] reasons = {"text", "insufficient_audio", "empty_decode", "input_error"};
            if (reason >= 0 && reason < reasons.length) slot.troubleshooting.event("processing", reasons[reason]);
        }
    }

    /** Synchronous error for a request that never reached native code. */
    private void safeError(Slot slot, int errorCode) {
        safeError(slot, errorCode, RecognitionFailure.forCode(errorCode));
    }

    private void safeError(Slot slot, int errorCode, RecognitionFailure.Reason reason) {
        Callback cb = slot.callback;
        if (cb == null) return;
        deliverError(slot, cb, errorCode, reason);
    }

    /** JNI holds this exact request target, never a mutable current callback. */
    private final class NativeCallbacks extends android.content.ContextWrapper {
        private final Slot slot;
        private final Callback callback;
        private final long sessionId;
        private final long generation;
        private final String transcriptDiagnosticToken;
        private boolean readyDelivered;
        NativeCallbacks(Slot slot, Callback callback) {
            super(VoiceRecognitionService.this);
            this.slot = slot;
            this.callback = callback;
            this.generation = slot.generation;
            this.sessionId = troubleshootingId(slot);
            this.transcriptDiagnosticToken =
                    slot == caller ? captureTranscriptDiagnosticToken() : null;
        }
        private String captureTranscriptDiagnosticToken() {
            try {
                return TranscriptDiagnostics.captureToken(getFilesDir());
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        private void deliver(Runnable action) {
            mainHandler.post(() -> {
                if (slot.callback == callback && slot.generation == generation) action.run();
            });
        }
        public boolean wantsTranscriptDiagnostic() { return transcriptDiagnosticToken != null; }
        public void onReadyForSpeech() { deliver(() -> { readyDelivered = true; deliverReadyForSpeech(callback); }); }
        public void onBeginningOfSpeech() { deliver(() -> deliverBeginningOfSpeech(callback)); }
        public void onEndOfSpeech() { deliver(() -> deliverEndOfSpeech(slot, callback)); }
        public void onRmsChanged(float value) { deliver(() -> deliverRmsChanged(callback, value)); }
        public void onResults(String text) { deliver(() -> deliverResults(slot, callback, text)); }
        /**
         * Single main-handler delivery for an opted-in caller-audio request: enqueues the
         * bounded stage trace (raw text is assembled pre-cleanup after context-edge
         * punctuation settlement) immediately before delivering the full recognition result.
         */
        public void onResultsWithTranscriptDiagnostic(
                String text,
                String model,
                String outputLanguage,
                int corrections,
                int preferred,
                int requestTerms,
                int vocabulary,
                String raw,
                String afterCorrections,
                String afterPreferred,
                String afterRequest,
                String traceResult) {
            deliver(() -> {
                if (slot == caller && transcriptDiagnosticToken != null) {
                    long diagnosticSessionId = sessionId != 0L ? sessionId : generation;
                    try {
                        TranscriptDiagnostics.enqueue(
                                getFilesDir(),
                                transcriptDiagnosticToken,
                                diagnosticSessionId,
                                model,
                                outputLanguage,
                                corrections,
                                preferred,
                                requestTerms,
                                vocabulary,
                                raw,
                                afterCorrections,
                                afterPreferred,
                                afterRequest,
                                traceResult);
                    } catch (RuntimeException ignored) {
                        // Never allow optional diagnostics to interfere with result delivery.
                    }
                }
                deliverResults(slot, callback, text);
            });
        }
        public void onError(int code) { deliver(() -> deliverError(slot, callback, code)); }
        public void onStatusUpdate(String status) { deliver(() -> VoiceRecognitionService.this.onStatusUpdate(status)); }
        public void onTranscriptionMetrics(long audio, long compute, int threads) { deliver(() -> VoiceRecognitionService.this.onTranscriptionMetrics(audio, compute, threads)); }
        public void onCallerAudioTiming(long first, long input, long warmup, long gate, long decode, long stopWait) {
            deliver(() -> VoiceRecognitionService.this.onCallerAudioTiming(first, input, warmup, gate, decode, stopWait));
        }
        public long getTroubleshootingSessionId() { return sessionId; }
        public void onRecognitionOutcome(int reason, long audio) { deliver(() -> VoiceRecognitionService.this.onRecognitionOutcome(slot, reason, audio)); }
        public void onWindowPlan(long id, long rawLimitMs, int plannedWindows) {
            deliver(() -> VoiceRecognitionService.this.onWindowPlan(slot, id, rawLimitMs, plannedWindows));
        }
        public void onPipelineMetrics(long id, long prepare, long decode, long post, long wait, int windows, int family, int warm) {
            deliver(() -> VoiceRecognitionService.this.onPipelineMetrics(slot, id, prepare, decode, post, wait, windows, family, warm));
        }
    }

    // --- Native methods (implemented in src/recog_service.rs) ----------------

    private static native String snapshotModelIdentity(String path);

    /** {@code biasingWords}: one word per line from {@link BiasingWords#sanitize}, or null. */
    private native void startListening(android.content.Context service, String biasingWords,
            String language, String modelIdentity);
    /** False when native code could not start and will deliver nothing for this request. */
    private native boolean startListeningFromAudioSource(
            android.content.Context service,
            int fd,
            int sampleRate,
            int channelCount,
            int encoding,
            String biasingWords,
            String language,
            String modelIdentity,
            int leadingContextMs,
            int trailingContextMs);
    /** Microphone request only. */
    private native void stopListening();
    /** Microphone request only. */
    private native void cancelNative();
    private native void stopCallerAudio();
    private native void cancelCallerAudio();
    /** {@link #CALLER_JOB_NONE}, 1 while receiving audio, or {@link #CALLER_JOB_INPUT_CLOSED}. */
    private native int callerJobState();
    private native void destroyNative();
}
