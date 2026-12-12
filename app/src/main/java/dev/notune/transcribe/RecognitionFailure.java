package dev.notune.transcribe;

/**
 * Why a recognition request ended with an error, without any text or audio. The framework error
 * code a caller receives is coarse (several causes share ERROR_SERVER); this adds the cause a
 * caller can act on. Integers mirror {@code android.speech.SpeechRecognizer} so this runs in host
 * tests.
 */
final class RecognitionFailure {
    static final int ERROR_AUDIO = 3;
    static final int ERROR_SERVER = 4;
    static final int ERROR_CLIENT = 5;
    static final int ERROR_INSUFFICIENT_PERMISSIONS = 9;
    static final int ERROR_RECOGNIZER_BUSY = 8;
    static final int ERROR_SERVER_DISCONNECTED = 11;
    static final int ERROR_LANGUAGE_NOT_SUPPORTED = 12;
    static final int ERROR_LANGUAGE_UNAVAILABLE = 13;

    /** Wire names are a stable contract with callers; add values, never rename them. */
    enum Reason {
        NO_MODEL("no_model", true),
        MODEL_LOAD_FAILED("model_load_failed", true),
        LANGUAGE_NOT_SUPPORTED("language_not_supported", true),
        ENGINE_FAILED("engine_failed", false),
        JOB_LOST("job_lost", false),
        SERVICE_STOPPED("service_stopped", false),
        BUSY("busy", false),
        MIC_UNAVAILABLE("mic_unavailable", false),
        INPUT_FAILED("input_failed", false),
        INVALID_REQUEST("invalid_request", false),
        PERMISSION_DENIED("permission_denied", true),
        UNKNOWN("unknown", false);

        final String wire;
        /** True when opening the OSTT app can resolve it (download a model, grant microphone). */
        final boolean fixableInApp;

        Reason(String wire, boolean fixableInApp) {
            this.wire = wire;
            this.fixableInApp = fixableInApp;
        }
    }

    private RecognitionFailure() {}

    /** Best reason for a code when the call site knows nothing more specific. */
    static Reason forCode(int code) {
        switch (code) {
            case ERROR_AUDIO: return Reason.INPUT_FAILED;
            case ERROR_CLIENT: return Reason.INVALID_REQUEST;
            case ERROR_INSUFFICIENT_PERMISSIONS: return Reason.PERMISSION_DENIED;
            case ERROR_RECOGNIZER_BUSY: return Reason.BUSY;
            case ERROR_SERVER_DISCONNECTED: return Reason.SERVICE_STOPPED;
            case ERROR_LANGUAGE_NOT_SUPPORTED: return Reason.LANGUAGE_NOT_SUPPORTED;
            case ERROR_LANGUAGE_UNAVAILABLE: return Reason.NO_MODEL;
            case ERROR_SERVER: return Reason.ENGINE_FAILED;
            default: return Reason.UNKNOWN;
        }
    }

    /** Framework code to send for a reason, using the most specific standard code that exists. */
    static int codeFor(Reason reason) {
        switch (reason) {
            case NO_MODEL:
            case MODEL_LOAD_FAILED: return ERROR_LANGUAGE_UNAVAILABLE;
            case LANGUAGE_NOT_SUPPORTED: return ERROR_LANGUAGE_NOT_SUPPORTED;
            case SERVICE_STOPPED: return ERROR_SERVER_DISCONNECTED;
            case BUSY: return ERROR_RECOGNIZER_BUSY;
            case MIC_UNAVAILABLE:
            case INPUT_FAILED: return ERROR_AUDIO;
            case INVALID_REQUEST: return ERROR_CLIENT;
            case PERMISSION_DENIED: return ERROR_INSUFFICIENT_PERMISSIONS;
            default: return ERROR_SERVER;
        }
    }
}
