//! Native backend for `VoiceRecognitionService`, the `android.speech.RecognitionService`
//! implementation that lets *other* keyboards/apps (SwiftKey, Gboard, …) use this app
//! as their offline speech-to-text provider via the system `SpeechRecognizer` API.
//!
//! Unlike the IME / `RecognizeActivity` surfaces (which have their own UI and a manual
//! "tap to stop" control via `voice_session`), a `RecognitionService` has no UI of its
//! own: the calling keyboard expects *us* to decide when the user has finished speaking.
//! So this module adds trailing-silence endpointing on top of the same `engine` model,
//! and finalises automatically (it also honours an explicit `stopListening`/`cancel`).
//!
//! Caller-supplied audio (`EXTRA_AUDIO_SOURCE`) is a separate job slot: it opens no
//! microphone, so it never claims the process-wide capture owner, and it is decoded
//! window by window as background work behind `INFERENCE_GATE` (see
//! `caller_audio_job.rs`). The voice keyboard, the popup and a microphone request
//! from another app therefore keep working while a long caller transcription runs;
//! their final decodes take the engine between the caller's windows. Only the last
//! decode after the caller closed its input is admitted as foreground work (see
//! `decode_caller_window`). A second
//! caller-audio request while one runs is answered with `ERROR_RECOGNIZER_BUSY`.

use std::fs::File;
use std::io::{self, ErrorKind};
use std::os::fd::{FromRawFd, AsRawFd};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use cpal::traits::HostTrait;
use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use once_cell::sync::Lazy;

use crate::background_chunking::CaptureBuffer;
use crate::background_transcription::{BackgroundTranscriber, Completion};
use crate::caller_audio_input::{self, EndReason, InputEnd, Readiness, SourceState};
use crate::engine;
use crate::voice_session::{
    claim_session_owner, release_session_owner, SendStream, OWNER_RECOGNITION_SERVICE,
};

// --- Endpointing / VAD tuning -------------------------------------------------
// These are deliberately simple heuristics on the smoothed mic level. Mic gain
// varies a lot between devices, so they may need tuning; finalisation always
// transcribes whatever was captured, so a mis-tuned threshold only affects the
// auto-stop *timing*, never whether text is returned.
//
/// Trailing silence after speech that triggers auto-finalisation.
const SILENCE_MS: u64 = 1500;
/// If no speech is ever detected, finalise after this long anyway.
const NO_SPEECH_TIMEOUT_MS: u64 = 7000;
/// Hard cap on a single microphone utterance (the engine internally chunks long audio).
/// Caller-supplied audio has its own bound, `caller_audio_input::MAX_SESSION_MS`.
const MAX_SESSION_MS: u64 = 60000;
/// Throttle interval for `rmsChanged` UI callbacks.
const LEVEL_UPDATE_MS: u64 = 100;
const ENDPOINT_MONITOR_MS: u64 = 250;

// --- Caller-supplied audio (RecognizerIntent.EXTRA_AUDIO_SOURCE) --------------
/// Rate the model runs at; caller audio is resampled to it.
const TARGET_SAMPLE_RATE: u32 = 16000;

// Mirror of the android.media.AudioFormat encodings a caller may name.
const ENCODING_PCM_16BIT: i32 = 2;
const ENCODING_PCM_8BIT: i32 = 3;
const ENCODING_PCM_FLOAT: i32 = 4;

// Mirror of android.speech.SpeechRecognizer error codes we report.
const ERROR_AUDIO: i32 = 3;
const ERROR_SERVER: i32 = 4;
const ERROR_NO_MATCH: i32 = 7;
const ERROR_RECOGNIZER_BUSY: i32 = 8;

/// State shared between the audio callback, the endpoint-monitor thread and the
/// finaliser. Deliberately does NOT hold the cpal stream, to avoid an Arc cycle
/// (the stream's callback holds an `Arc<Endpoint>`).
struct Endpoint {
    audio_buffer: Mutex<CaptureBuffer>,
    background: Arc<BackgroundTranscriber>,
    /// Milliseconds since `started_at`; this avoids timing mutexes in the
    /// latency-sensitive audio callback.
    last_voice_ms: AtomicU64,
    speech_started: AtomicBool,
    finalized: AtomicBool,
    cancelled: AtomicBool,
    inference_running: AtomicBool,
    started_at: Instant,
    capture_ready_ms: AtomicU64,
    jvm: Arc<jni::JavaVM>,
    target: GlobalRef,
}

/// Analysis state has exactly one producer per session: either the microphone
/// callback or the caller-audio reader. It therefore stays local and lock-free.
struct AudioAnalyzer {
    endpointer: crate::endpoint::Endpointer,
    last_level_sent: Instant,
}

impl AudioAnalyzer {
    fn new() -> Self {
        Self {
            endpointer: crate::endpoint::Endpointer::new(),
            last_level_sent: Instant::now(),
        }
    }
}

struct Session {
    shared: Arc<Endpoint>,
    stream: Arc<Mutex<Option<SendStream>>>,
}

static SESSION: Lazy<Mutex<Option<Session>>> = Lazy::new(|| Mutex::new(None));

/// One caller-supplied-audio transcription. Independent of `SESSION` and of the
/// capture owner: it holds no microphone.
struct CallerJob {
    queue: crate::caller_audio_job::Queue,
    cancelled: AtomicBool,
    /// No more input will be read (EOF, stop drained, safety cap, failure).
    input_closed: AtomicBool,
    /// The one terminal callback (results or error) has been claimed.
    terminal: AtomicBool,
    speech_started: AtomicBool,
    /// Caller stop drains already-readable bytes; it must not finalize on the Java thread.
    /// Also the one claim Stop, the no-data limit and the cap race for (see `caller_audio_input`).
    stop_after_ms: AtomicU64,
    /// `started_at`-relative time of the last bytes read; drives the no-data timeout.
    last_data_ms: AtomicU64,
    /// `started_at`-relative time of the first bytes read; `u64::MAX` until then.
    first_data_ms: AtomicU64,
    /// `started_at`-relative time the input ended; `u64::MAX` until then.
    input_end_ms: AtomicU64,
    /// The one published `EndReason` (0 until the input ends); set by whoever
    /// finalizes the input, and the only source of the tail's priority.
    end_reason: AtomicU8,
    request: engine::RecognitionRequest,
    /// Audio from neighbouring requests the caller declared as context only.
    edges: Mutex<crate::context_edges::EdgeAudio>,
    /// Whether the request's Java callback captured an opt-in transcript diagnostic token.
    trace_transcript: bool,
    started_at: Instant,
    jvm: Arc<jni::JavaVM>,
    target: GlobalRef,
}

static CALLER_JOB: Lazy<Mutex<Option<Arc<CallerJob>>>> = Lazy::new(|| Mutex::new(None));

// --- JNI callbacks into VoiceRecognitionService -------------------------------

fn call_void(env: &mut JNIEnv, obj: &JObject, method: &str) {
    let _ = env.call_method(obj, method, "()V", &[]);
}

fn call_rms(env: &mut JNIEnv, obj: &JObject, rms_db: f32) {
    let _ = env.call_method(obj, "onRmsChanged", "(F)V", &[rms_db.into()]);
}

fn call_error(env: &mut JNIEnv, obj: &JObject, code: i32) {
    let _ = env.call_method(obj, "onError", "(I)V", &[code.into()]);
}

fn call_outcome(env: &mut JNIEnv, obj: &JObject, reason: i32, audio_ms: u64) {
    let result = env.call_method(
        obj,
        "onRecognitionOutcome",
        "(IJ)V",
        &[JValue::Int(reason), JValue::Long(audio_ms as i64)],
    );
    if result.is_err() || env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
    }
}

fn call_results(env: &mut JNIEnv, obj: &JObject, text: &str) {
    if let Ok(jtxt) = env.new_string(text) {
        let _ = env.call_method(obj, "onResults", "(Ljava/lang/String;)V", &[(&jtxt).into()]);
    }
}

fn call_wants_transcript_diagnostic(env: &mut JNIEnv, obj: &JObject) -> bool {
    let result = env
        .call_method(obj, "wantsTranscriptDiagnostic", "()Z", &[])
        .and_then(|value| value.z());
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return false;
    }
    match result {
        Ok(flag) => flag,
        Err(_) => {
            let _ = env.exception_clear();
            false
        }
    }
}

fn saturating_jint(count: usize) -> jint {
    jint::try_from(count).unwrap_or(jint::MAX)
}

/// Delivers the opt-in transcript diagnostic trace and final result in one JNI call
/// (one main-handler delivery). Returns `false` if JNI failed before invocation so
/// the caller can fall back to plain `onResults`.
fn call_results_with_transcript_diagnostic(
    env: &mut JNIEnv,
    obj: &JObject,
    text: &str,
    trace: &engine::TranscriptDiagnosticTrace,
) -> bool {
    let called = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
        let jtext = env.new_string(text)?;
        let jmodel = env.new_string(&trace.model)?;
        let jlang = env.new_string(trace.output_language.as_str())?;
        let jraw = env.new_string(&trace.stages.raw_before_cleanup)?;
        let jafter_corrections = env.new_string(&trace.stages.after_corrections)?;
        let jafter_preferred = env.new_string(&trace.stages.after_preferred)?;
        let jafter_request = env.new_string(&trace.stages.after_request)?;
        let jtrace_result_owned = if trace.stages.result != text {
            Some(env.new_string(&trace.stages.result)?)
        } else {
            None
        };
        let jtrace_result = jtrace_result_owned.as_ref().unwrap_or(&jtext);
        env.call_method(
            obj,
            "onResultsWithTranscriptDiagnostic",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;IIIILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
            &[
                (&jtext).into(),
                (&jmodel).into(),
                (&jlang).into(),
                JValue::Int(saturating_jint(trace.corrections)),
                JValue::Int(saturating_jint(trace.preferred)),
                JValue::Int(saturating_jint(trace.request_terms)),
                JValue::Int(saturating_jint(trace.vocabulary)),
                (&jraw).into(),
                (&jafter_corrections).into(),
                (&jafter_preferred).into(),
                (&jafter_request).into(),
                jtrace_result.into(),
            ],
        )?;
        Ok(())
    });
    if called.is_err() || env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return false;
    }
    true
}

#[cfg(test)]
mod transcript_diagnostic_tests {
    use super::saturating_jint;

    #[test]
    fn saturating_jint_clamps_overflow() {
        assert_eq!(saturating_jint(0), 0);
        assert_eq!(saturating_jint(42), 42);
        assert_eq!(saturating_jint(usize::MAX), jni::sys::jint::MAX);
    }
}

/// Where a caller job's time went; `-1` for a stage that never happened.
fn call_caller_timing(env: &mut JNIEnv, obj: &JObject, job: &CallerJob, timing: &CallerTiming, result_ms: u64) {
    let values = caller_timing_values(
        job.first_data_ms.load(Ordering::SeqCst),
        job.input_end_ms.load(Ordering::SeqCst),
        timing,
        result_ms,
    );
    let result = env.call_method(
        obj,
        "onCallerAudioTiming",
        "(JJJJJJ)V",
        &values.map(JValue::Long),
    );
    if result.is_err() || env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
    }
}

fn call_metrics(env: &mut JNIEnv, obj: &JObject, audio_ms: u64, compute_ms: u64) {
    let result = env.call_method(
        obj,
        "onTranscriptionMetrics",
        "(JJI)V",
        &[
            JValue::Long(audio_ms as i64),
            JValue::Long(compute_ms as i64),
            JValue::Int(engine::active_thread_count()),
        ],
    );
    if result.is_err() || env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_snapshotModelIdentity(
    mut env: JNIEnv,
    _class: jni::objects::JClass,
    path: JString,
) -> jni::sys::jstring {
    let path: String = match env.get_string(&path) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(file) = crate::granite_acoustic::ModelFile::snapshot(std::path::Path::new(&path)) else {
        return std::ptr::null_mut();
    };
    env.new_string(file.identity.request_key())
        .map_or(std::ptr::null_mut(), |identity| identity.into_raw())
}

/// JNI inputs are scoped to this request. Terms were sanitized by Java, and
/// are bounded again here. Language/model options came from local admission.
pub(crate) fn recognition_request(
    env: &mut JNIEnv,
    words: &JString,
    language: &JString,
    model_identity: &JString,
) -> engine::RecognitionRequest {
    fn optional_string(env: &mut JNIEnv, value: &JString) -> Option<String> {
        if value.is_null() {
            return None;
        }
        match env.get_string(value) {
            Ok(raw) => Some(String::from(raw)),
            Err(_) => {
                let _ = env.exception_clear();
                None
            }
        }
    }

    engine::RecognitionRequest {
        terms: optional_string(env, words).as_deref()
            .map(crate::custom_terms::parse_request_terms).unwrap_or_default(),
        language: optional_string(env, language),
        model_identity: optional_string(env, model_identity),
    }
}

// --- JNI entry points ---------------------------------------------------------

/// Starts model loading alongside microphone capture. A support-only bind
/// does not start loading.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_warmModel(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
) {
    android_logger::init_once(
        android_logger::Config::default().with_max_level(log::LevelFilter::Off),
    );

    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(_) => return,
    };
    let target_ref = match env.new_global_ref(&service) {
        Ok(r) => r,
        Err(_) => return,
    };

    std::thread::spawn(move || {
        let _ = engine::ensure_loaded_from_thread(&jvm, &target_ref);
    });
}

/// Called from `onStartListening`. Begins microphone capture and arms the
/// silence-based endpoint monitor.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_startListening(
    mut env: JNIEnv,
    _class: JClass,
    service: JObject,
    biasing_words: JString,
    language: JString,
    model_identity: JString,
) {
    let request = recognition_request(&mut env, &biasing_words, &language, &model_identity);
    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(_) => return,
    };
    let target = match env.new_global_ref(&service) {
        Ok(r) => r,
        Err(_) => return,
    };

    let (shared, stream_holder) = match begin_session(&jvm, target, request) {
        Some(session) => session,
        None => return,
    };

    // Claim synchronously, but never block the Android main looper on routing.
    let route_class = crate::bluetooth_mic::route_class(&mut env);
    if shared.cancelled.load(Ordering::SeqCst) || shared.finalized.load(Ordering::SeqCst) { return; }
    // Open the microphone (16 kHz mono, matching the model + voice_session).
    let host = cpal::default_host();
    let _device = match host.default_input_device() {
        Some(d) => d,
        None => {
            let mut env2 = jvm.attach_current_thread().unwrap();
            fail_microphone(&mut env2, &shared);
            return;
        }
    };
    // Optional Bluetooth microphone, held by the capture (see managed_capture.rs).
    let cb_shared = shared.clone();
    let mut analyzer = AudioAnalyzer::new();
    let stream = crate::managed_capture::ManagedCapture::open_with_class(
        &mut env,
        &jvm,
        shared.target.as_obj(),
        move |data: &[f32]| audio_callback(&cb_shared, data, &mut analyzer),
        {
            let failure = shared.clone();
            move |e: String| {
                log::error!("RecognitionService stream error: {}", e);
                if !failure.cancelled.load(Ordering::SeqCst) && !failure.finalized.swap(true, Ordering::SeqCst) {
                    if let Ok(mut env) = failure.jvm.attach_current_thread() {
                        call_error(&mut env, failure.target.as_obj(), ERROR_AUDIO);
                    }
                    clear_session(&failure);
                }
            }
        },
        route_class,
        Some(Box::new({
            let ready = shared.clone();
            move || {
                if !ready.cancelled.load(Ordering::SeqCst) && !ready.finalized.load(Ordering::SeqCst) {
                    ready.capture_ready_ms.store(ready.started_at.elapsed().as_millis() as u64, Ordering::SeqCst);
                    if let Ok(mut env) = ready.jvm.attach_current_thread() {
                        call_void(&mut env, ready.target.as_obj(), "onReadyForSpeech");
                    }
                }
            }
        })),
    );

    match stream {
        Ok(s) => {
            let s = SendStream(s);
            if shared.cancelled.load(Ordering::SeqCst) {
                return;
            }
            if let Err(e) = s.0.play() {
                log::error!("Failed to start microphone: {}", e);
                let mut env2 = jvm.attach_current_thread().unwrap();
                fail_microphone(&mut env2, &shared);
                return;
            }
            if shared.cancelled.load(Ordering::SeqCst) {
                drop(s);
                return;
            }
            let mut holder = stream_holder.lock().unwrap();
            if shared.cancelled.load(Ordering::SeqCst) || shared.finalized.load(Ordering::SeqCst) { return; }
            *holder = Some(s);
        }
        Err(e) => {
            log::error!("Failed to open microphone: {}", e);
            let mut env2 = jvm.attach_current_thread().unwrap();
            fail_microphone(&mut env2, &shared);
            return;
        }
    }

    // Endpoint monitor.
    let mon_shared = shared.clone();
    let mon_stream = stream_holder.clone();
    std::thread::spawn(move || endpoint_monitor(mon_shared, mon_stream));
}

/// Called from `onStartListening` when the caller passed
/// `RecognizerIntent.EXTRA_AUDIO_SOURCE`. Transcribes the audio arriving on `fd` instead of
/// opening the microphone, which is what lets an app that is not the system-selected recognizer's
/// owner use this engine at all — see the Java side for why the microphone path cannot serve it.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_startListeningFromAudioSource(
    mut env: JNIEnv,
    _class: JClass,
    service: JObject,
    fd: jint,
    sample_rate: jint,
    channel_count: jint,
    encoding: jint,
    biasing_words: JString,
    language: JString,
    model_identity: JString,
    leading_context_ms: jint,
    trailing_context_ms: jint,
) -> jboolean {
    // JNI_FALSE: nothing was or will be delivered, so Java must end the request itself.
    if fd < 0 {
        return JNI_FALSE;
    }
    let source = File::from_raw_fd(fd);
    let request = recognition_request(&mut env, &biasing_words, &language, &model_identity);
    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(_) => {
            log::error!("caller audio: no Java VM handle");
            return JNI_FALSE;
        }
    };
    let target = match env.new_global_ref(&service) {
        Ok(r) => r,
        Err(_) => {
            log::error!("caller audio: no callback reference");
            return JNI_FALSE;
        }
    };

    let format = match SourceFormat::new(sample_rate, channel_count, encoding) {
        Some(format) => format,
        None => {
            log::error!(
                "unsupported audio source: {} Hz, {} channels, encoding {}",
                sample_rate,
                channel_count,
                encoding
            );
            return deliver_start_error(&jvm, &target, ERROR_AUDIO);
        }
    };

    let Some(edges) = crate::context_edges::EdgeAudio::new(leading_context_ms, trailing_context_ms) else {
        return deliver_start_error(&jvm, &target, ERROR_AUDIO);
    };
    let trace_transcript = call_wants_transcript_diagnostic(&mut env, target.as_obj());

    let job = {
        let mut slot = CALLER_JOB.lock().unwrap();
        if slot.is_some() {
            drop(slot);
            log::info!("caller audio: native job still running, refusing");
            return deliver_start_error(&jvm, &target, ERROR_RECOGNIZER_BUSY);
        }
        let job = Arc::new(CallerJob {
            queue: crate::caller_audio_job::Queue::default(),
            cancelled: AtomicBool::new(false),
            input_closed: AtomicBool::new(false),
            terminal: AtomicBool::new(false),
            speech_started: AtomicBool::new(false),
            stop_after_ms: AtomicU64::new(u64::MAX),
            last_data_ms: AtomicU64::new(0),
            first_data_ms: AtomicU64::new(u64::MAX),
            input_end_ms: AtomicU64::new(u64::MAX),
            end_reason: AtomicU8::new(0),
            request,
            edges: Mutex::new(edges),
            trace_transcript,
            started_at: Instant::now(),
            jvm: jvm.clone(),
            target,
        });
        *slot = Some(job.clone());
        job
    };
    if let Ok(mut env2) = jvm.attach_current_thread() {
        call_void(&mut env2, job.target.as_obj(), "onReadyForSpeech");
    }

    let reader = job.clone();
    std::thread::spawn(move || read_caller_audio(reader, source, format));
    let decoder = job.clone();
    std::thread::spawn(move || decode_caller_audio(decoder));
    std::thread::spawn(move || caller_cap_monitor(job));
    JNI_TRUE
}

/// An error for a request refused before its job existed; JNI_FALSE if it could not be sent.
fn deliver_start_error(jvm: &jni::JavaVM, target: &GlobalRef, code: i32) -> jboolean {
    match jvm.attach_current_thread() {
        Ok(mut env) => {
            call_error(&mut env, target.as_obj(), code);
            JNI_TRUE
        }
        Err(_) => JNI_FALSE,
    }
}

/// Caller job state for the Java slot: 0 none, 1 receiving audio, 2 input closed (decoding).
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_callerJobState(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    match CALLER_JOB.lock().unwrap().as_ref() {
        None => 0,
        Some(job) if job.input_closed.load(Ordering::SeqCst) => 2,
        Some(_) => 1,
    }
}

/// `onStopListening` for caller audio: drain what is readable (bounded to 500 ms
/// even if the caller keeps writing), then transcribe. Only the reader ends input.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_stopCallerAudio(
    _env: JNIEnv,
    _class: JClass,
) {
    let job = CALLER_JOB.lock().unwrap().clone();
    if let Some(job) = job {
        let deadline = (job.started_at.elapsed().as_millis() as u64).saturating_add(500);
        // A no-op if the input already ended or the no-data limit claimed it first.
        if caller_audio_input::request_stop(&job.stop_after_ms, deadline) {
            // A reader held by a full queue must reach its drain within that budget.
            job.queue.drain_for_stop();
        }
    }
}

/// `onCancel` for caller audio: discard it. A window already decoding finishes
/// behind the engine mutex; nothing is delivered and the slot is free at once.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_cancelCallerAudio(
    _env: JNIEnv,
    _class: JClass,
) {
    cancel_caller_job();
}

fn cancel_caller_job() {
    let job = CALLER_JOB.lock().unwrap().take();
    if let Some(job) = job {
        job.cancelled.store(true, Ordering::SeqCst);
        job.input_closed.store(true, Ordering::SeqCst);
        job.queue.stop();
    }
}

/// Called from `onStopListening`: the keyboard asked us to finish now. Finalise
/// with whatever we've captured so far.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_stopListening(
    _env: JNIEnv,
    _class: JClass,
) {
    let session = SESSION
        .lock()
        .unwrap()
        .as_ref()
        .map(|s| (s.shared.clone(), s.stream.clone()));
    if let Some((shared, stream)) = session {
        std::thread::spawn(move || finalize(shared, stream));
    }
}

/// Called from `onCancel`: discard everything, return nothing.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_cancelNative(
    _env: JNIEnv,
    _class: JClass,
) {
    let session = SESSION
        .lock()
        .unwrap()
        .as_ref()
        .map(|session| (session.shared.clone(), session.stream.clone()));
    let Some((shared, stream)) = session else {
        return;
    };
    shared.cancelled.store(true, Ordering::SeqCst);
    if shared
        .finalized
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        // The caller may disappear just after EOF moved the request into
        // finalization. The cancellation flag above suppresses that old
        // result; detach its process-wide ownership as well so a replacement
        // request does not see a false ERROR_AUDIO while native inference
        // finishes behind the engine mutex.
        clear_session(&shared);
        return;
    }
    shared.inference_running.store(true, Ordering::SeqCst);
    *stream.lock().unwrap() = None;
    let completion = shared.background.cancel();
    // Cancellation has no result to protect. Release capture ownership now so
    // an app/editor switch can start its replacement request immediately. A
    // non-interruptible native run may still wind down, but model access stays
    // serialized by the engine mutex and must not masquerade as an audio or
    // permission failure for the next caller.
    clear_session(&shared);
    if let Some(completion) = completion {
        std::thread::spawn(move || {
            let _ = completion.recv();
            shared.inference_running.store(false, Ordering::SeqCst);
        });
    } else {
        shared.inference_running.store(false, Ordering::SeqCst);
    }
}

/// Called from `onDestroy`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_VoiceRecognitionService_destroyNative(
    env: JNIEnv,
    class: JClass,
) {
    cancel_caller_job();
    Java_dev_notune_transcribe_VoiceRecognitionService_cancelNative(env, class);
}

fn fail_microphone(env: &mut JNIEnv, shared: &Arc<Endpoint>) {
    if !shared.cancelled.load(Ordering::SeqCst)
        && !shared.finalized.swap(true, Ordering::SeqCst) {
        call_error(env, shared.target.as_obj(), ERROR_AUDIO);
    }
    clear_session(shared);
}

// --- Session lifecycle --------------------------------------------------------

/// Claims the sole process-wide capture/model owner and tells the caller we are ready.
/// Returns `None` when another surface owns it or the JVM cannot be attached.
fn begin_session(
    jvm: &Arc<jni::JavaVM>,
    target: GlobalRef,
    request: engine::RecognitionRequest,
) -> Option<(Arc<Endpoint>, Arc<Mutex<Option<SendStream>>>)> {
    // A second wrapper start must never replace the process-global owner.
    // Busy, not an audio fault: the keyboard, popup or long recording holds
    // the microphone and model owner, and the caller may simply retry.
    if SESSION.lock().unwrap().is_some() {
        if let Ok(mut env) = jvm.attach_current_thread() {
            call_error(&mut env, target.as_obj(), ERROR_RECOGNIZER_BUSY);
        }
        return None;
    }

    if !claim_session_owner(OWNER_RECOGNITION_SERVICE) {
        if let Ok(mut env) = jvm.attach_current_thread() {
            call_error(&mut env, target.as_obj(), ERROR_RECOGNIZER_BUSY);
        }
        return None;
    }

    let now = Instant::now();
    let background = Arc::new(BackgroundTranscriber::start_recognition_request(
        jvm.clone(),
        target.clone(),
        request,
    ));
    let shared = Arc::new(Endpoint {
        audio_buffer: Mutex::new(CaptureBuffer::default()),
        background,
        last_voice_ms: AtomicU64::new(0),
        speech_started: AtomicBool::new(false),
        finalized: AtomicBool::new(false),
        cancelled: AtomicBool::new(false),
        inference_running: AtomicBool::new(false),
        started_at: now,
        capture_ready_ms: AtomicU64::new(u64::MAX),
        jvm: jvm.clone(),
        target,
    });

    // Keep this thread attached for the session setup below.
    let _attached = match jvm.attach_current_thread() {
        Ok(env) => env,
        Err(_) => {
            release_session_owner(OWNER_RECOGNITION_SERVICE);
            return None;
        }
    };
    let stream = Arc::new(Mutex::new(None));
    *SESSION.lock().unwrap() = Some(Session {
        shared: shared.clone(),
        stream: stream.clone(),
    });

    // Actual microphone readiness is delivered only after capture setup, before
    // its data gate opens. Caller-supplied PCM has its own immediate readiness.

    Some((shared, stream))
}

// --- Caller-supplied audio ----------------------------------------------------

/// The PCM layout a caller declared for `EXTRA_AUDIO_SOURCE`.
struct SourceFormat {
    sample_rate: u32,
    channels: usize,
    bytes_per_sample: usize,
    encoding: i32,
}

impl SourceFormat {
    fn new(sample_rate: i32, channels: i32, encoding: i32) -> Option<Self> {
        let bytes_per_sample = match encoding {
            ENCODING_PCM_8BIT => 1,
            ENCODING_PCM_16BIT => 2,
            ENCODING_PCM_FLOAT => 4,
            _ => return None,
        };
        if !(4000..=192_000).contains(&sample_rate) || !(1..=8).contains(&channels) {
            return None;
        }
        Some(Self {
            sample_rate: sample_rate as u32,
            channels: channels as usize,
            bytes_per_sample,
            encoding,
        })
    }

    fn frame_bytes(&self) -> usize {
        self.bytes_per_sample * self.channels
    }
}

/// Feeds the caller job from its descriptor until the audio is closed, the job is
/// cancelled, or reading fails. Closing the descriptor ends the utterance, the same
/// end of audio the microphone path gets from its own recorder stopping.
fn read_caller_audio(job: Arc<CallerJob>, source: File, format: SourceFormat) {
    // SAFETY: the descriptor was detached from the caller's ParcelFileDescriptor, so this File is
    // its sole owner and closes it on drop.
    let fd = source.as_raw_fd();
    let mut resampler = Resampler::new(format.sample_rate, TARGET_SAMPLE_RATE);
    let mut carry: Vec<u8> = Vec::new();
    let mut mono: Vec<f32> = Vec::new();
    let mut frames: Vec<f32> = Vec::new();
    let mut own = Vec::new();
    let mut analyzer = AudioAnalyzer::new();

    let end = caller_audio_input::drain(
        source,
        || wait_readable(fd, &job),
        |bytes| {
            let now = elapsed_ms(&job);
            let _ = job
                .first_data_ms
                .compare_exchange(u64::MAX, now, Ordering::SeqCst, Ordering::SeqCst);
            job.last_data_ms.store(now, Ordering::SeqCst);
            carry.extend_from_slice(bytes);
            mono.clear();
            drain_mono_frames(&mut carry, &format, &mut mono);
            frames.clear();
            resampler.push(&mono, &mut frames);
            if !frames.is_empty() {
                caller_audio_callback(&job, &frames, &mut analyzer, &mut own);
            }
        },
    );
    match end {
        // Cancelled, or the safety cap claimed and ended the input.
        Ok(InputEnd::Cancelled) => {}
        Ok(InputEnd::Closed) if carry.is_empty() => {
            let complete_frame = lock_edges(&job).close();
            if complete_frame {
                end_caller_input(&job, EndReason::Closed);
            } else {
                fail_caller_audio(&job);
            }
        }
        Ok(InputEnd::Drained) if carry.is_empty() => {
            end_caller_input(&job, EndReason::Stopped)
        }
        Ok(InputEnd::Idle) if carry.is_empty() => {
            log::info!(
                "caller audio: no data for {} ms, ending input",
                caller_source_state(&job).no_data_limit_ms()
            );
            end_caller_input(&job, EndReason::Idle);
        }
        _ => fail_caller_audio(&job),
    }
}

/// No more input will be queued. Only the first reason (reader or session cap) is
/// published and finalizes the input; the queue's tail is released after it.
fn end_caller_input(job: &CallerJob, reason: EndReason) {
    caller_audio_input::end_input(&job.end_reason, &job.input_closed, reason, || {
        release_caller_tail(job)
    });
}

/// Records when the input ended and lets the decoder take the tail.
fn release_caller_tail(job: &CallerJob) {
    job.input_end_ms.store(elapsed_ms(job), Ordering::SeqCst);
    job.queue.end();
}

/// A malformed or failed source must not turn a partial recording into success.
fn fail_caller_audio(job: &Arc<CallerJob>) {
    job.input_closed.store(true, Ordering::SeqCst);
    job.queue.stop();
    if claim_terminal(job) {
        clear_caller(job);
        if let Ok(mut env) = job.jvm.attach_current_thread() {
            let audio_ms = job.queue.total_samples().saturating_mul(1000) / 16000;
            call_outcome(&mut env, job.target.as_obj(), 3, audio_ms);
            call_error(&mut env, job.target.as_obj(), ERROR_AUDIO);
        }
    }
    clear_caller(job);
}

fn context_input_interrupted(job: &CallerJob) -> bool {
    let end = job.end_reason.load(Ordering::SeqCst);
    end != 0 && end != EndReason::Closed as u8 && lock_edges(job).is_active()
}

fn lock_edges(job: &CallerJob) -> std::sync::MutexGuard<'_, crate::context_edges::EdgeAudio> {
    job.edges.lock().unwrap_or_else(|p| p.into_inner())
}

/// Separates declared context from the request's own audio, then queues the latter.
fn caller_audio_callback(
    job: &Arc<CallerJob>,
    data: &[f32],
    analyzer: &mut AudioAnalyzer,
    own: &mut Vec<f32>,
) {
    {
        let mut edges = lock_edges(job);
        if !edges.is_active() {
            drop(edges);
            return queue_own_audio(job, data, analyzer);
        }
        edges.admit(data, own);
    }
    if !own.is_empty() {
        queue_own_audio(job, own, analyzer);
        own.clear();
    }
}

/// Level and beginning-of-speech callbacks for supplied audio, then queue it.
fn queue_own_audio(job: &Arc<CallerJob>, data: &[f32], analyzer: &mut AudioAnalyzer) {
    if job.input_closed.load(Ordering::SeqCst) {
        return;
    }
    let mut sum = 0.0f32;
    for &x in data {
        sum += x * x;
    }
    let rms = (sum / (data.len().max(1) as f32)).sqrt();
    let level = (rms * 6.0).clamp(0.0, 1.0);
    analyzer.endpointer.push(data);
    if analyzer.endpointer.is_voiced()
        && job
            .speech_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
    {
        if let Ok(mut env) = job.jvm.attach_current_thread() {
            call_void(&mut env, job.target.as_obj(), "onBeginningOfSpeech");
        }
    }
    job.queue.push(data);
    if analyzer.last_level_sent.elapsed() >= Duration::from_millis(LEVEL_UPDATE_MS) {
        analyzer.last_level_sent = Instant::now();
        if let Ok(mut env) = job.jvm.attach_current_thread() {
            call_rms(&mut env, job.target.as_obj(), level * 10.0);
        }
    }
}

/// The hard cap bounds how long a caller may keep its input open; it ends the
/// input (what arrived is still transcribed), as the microphone path's cap does.
/// A live stream normally ends long before it: by EOF, Stop, Cancel or a stalled writer.
fn caller_cap_monitor(job: Arc<CallerJob>) {
    loop {
        std::thread::sleep(Duration::from_millis(ENDPOINT_MONITOR_MS));
        if job.cancelled.load(Ordering::SeqCst) || job.input_closed.load(Ordering::SeqCst) {
            return;
        }
        if job.started_at.elapsed() >= Duration::from_millis(caller_audio_input::MAX_SESSION_MS) {
            // A Stop or no-data claim already made owns the end; its drain still runs.
            caller_audio_input::end_input_on_cap(
                &job.stop_after_ms,
                &job.end_reason,
                &job.input_closed,
                || release_caller_tail(&job),
            );
            return;
        }
    }
}

/// Decodes the caller's audio window by window while it arrives, each window
/// admitted as background work, then the tail, and delivers the one result.
fn decode_caller_audio(job: Arc<CallerJob>) {
    let mut timing = CallerTiming::default();
    let result = run_caller_decode(&job, &mut timing);
    let result_ms = elapsed_ms(&job);
    job.input_closed.store(true, Ordering::SeqCst);
    job.queue.stop();
    // Whoever stopped the queue (cancel or input failure) owns the terminal callback.
    if matches!(result, CallerDecode::Stopped) || !claim_terminal(&job) {
        clear_caller(&job);
        return;
    }
    let result = if context_input_interrupted(&job) {
        CallerDecode::IncompleteContextFrame
    } else {
        result
    };
    // A result that cannot reach Java must not hold the slot: the service's liveness
    // check sees the job gone and ends the request with an error.
    let Some(mut env) = attach_with_retry(&job.jvm) else {
        log::error!("caller audio: cannot attach to deliver the result");
        clear_caller(&job);
        return;
    };
    clear_caller(&job);
    let target = job.target.as_obj();
    call_caller_timing(&mut env, target, &job, &timing, result_ms);
    match result {
        CallerDecode::Stopped => {}
        CallerDecode::TooShort(total) => {
            call_outcome(&mut env, target, 1, total.saturating_mul(1000) / 16000);
            call_error(&mut env, target, ERROR_NO_MATCH);
        }
        CallerDecode::IncompleteContextFrame => {
            call_outcome(&mut env, target, 3, job.queue.total_samples().saturating_mul(1000) / 16000);
            call_error(&mut env, target, ERROR_AUDIO);
        }
        CallerDecode::Failed(error) => {
            log::error!("caller audio transcription failed: {}", error);
            call_outcome(&mut env, target, 3, job.queue.total_samples().saturating_mul(1000) / 16000);
            call_error(&mut env, target, ERROR_SERVER);
        }
        CallerDecode::Text { text, audio_ms, trace } => {
            call_metrics(&mut env, target, audio_ms, timing.decode_ms.unwrap_or(0));
            if text.trim().is_empty() {
                call_outcome(&mut env, target, 2, audio_ms);
                call_error(&mut env, target, ERROR_NO_MATCH);
            } else {
                call_outcome(&mut env, target, 0, audio_ms);
                let delivered = match trace {
                    Some(trace) if !job.cancelled.load(Ordering::SeqCst) => {
                        call_results_with_transcript_diagnostic(&mut env, target, &text, &trace)
                    }
                    _ => false,
                };
                if !delivered {
                    call_results(&mut env, target, &text);
                }
            }
        }
    }
    clear_caller(&job);
}

fn attach_with_retry(jvm: &jni::JavaVM) -> Option<jni::AttachGuard<'_>> {
    for attempt in 0..3 {
        if let Ok(env) = jvm.attach_current_thread() {
            return Some(env);
        }
        if attempt < 2 {
            std::thread::sleep(Duration::from_millis(50));
        }
    }
    None
}

enum CallerDecode {
    /// Cancelled or failed elsewhere; that path owns the terminal callback.
    Stopped,
    TooShort(u64),
    IncompleteContextFrame,
    Failed(String),
    Text {
        text: String,
        audio_ms: u64,
        trace: Option<engine::TranscriptDiagnosticTrace>,
    },
}

/// Caller job time spent outside waiting for input; `None` for a stage never entered.
#[derive(Default)]
struct CallerTiming {
    /// Model load (if not already warm) and transcription setup, including a failed one.
    warmup_ms: Option<u64>,
    /// Queued behind other work at `INFERENCE_GATE`.
    gate_wait_ms: Option<u64>,
    /// Window decodes plus final assembly (the existing `duration_ms`).
    decode_ms: Option<u64>,
}

/// Adds the time since `started` to `stage` and marks the stage as entered.
fn add_stage(stage: &mut Option<u64>, started: Instant) {
    let ms = started.elapsed().as_millis() as u64;
    *stage = Some(stage.unwrap_or(0).saturating_add(ms));
}

/// `onCallerAudioTiming` arguments: first input, input end, warm-up, gate wait,
/// decode, stop-to-result; `-1` where the stage never happened.
fn caller_timing_values(first_data_ms: u64, input_end_ms: u64, timing: &CallerTiming, result_ms: u64) -> [i64; 6] {
    let known = |ms: u64| if ms == u64::MAX { -1 } else { ms as i64 };
    let stage = |ms: Option<u64>| ms.map_or(-1, |ms| ms as i64);
    let stop_wait = if input_end_ms == u64::MAX { -1 } else { result_ms.saturating_sub(input_end_ms) as i64 };
    [
        known(first_data_ms),
        known(input_end_ms),
        stage(timing.warmup_ms),
        stage(timing.gate_wait_ms),
        stage(timing.decode_ms),
        stop_wait,
    ]
}

fn run_caller_decode(job: &Arc<CallerJob>, timing: &mut CallerTiming) -> CallerDecode {
    let warmup_started = Instant::now();
    let warm = (|| {
        if engine::get_engine().is_none() {
            engine::ensure_loaded_from_thread(&job.jvm, &job.target)?;
        }
        let eng = engine::get_engine().ok_or_else(|| "model not loaded".to_string())?;
        let setup = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let guard = eng.lock().unwrap_or_else(|p| p.into_inner());
            let model_basename = if job.trace_transcript {
                Some(guard.loaded_model_basename())
            } else {
                None
            };
            Ok::<_, String>((
                guard.file_window_limit(),
                guard.begin_request_transcription(&job.request)?,
                model_basename,
            ))
        }))
        .map_err(|_| "transcription setup failed unexpectedly".to_string())??;
        Ok((eng, setup))
    })();
    // Recorded on failure too, so a slow failed load is visible.
    add_stage(&mut timing.warmup_ms, warmup_started);
    let (eng, (limit, mut transcription, model_basename)) = match warm {
        Ok(warm) => warm,
        Err(error) => return CallerDecode::Failed(error),
    };
    if limit > 60 * 16_000 {
        return CallerDecode::Failed("model window exceeds caller queue capacity".to_string());
    }
    let mut assembled = String::new();
    loop {
        match job.queue.next(limit) {
            crate::caller_audio_job::Work::Stop => return CallerDecode::Stopped,
            crate::caller_audio_job::Work::Window(window) => {
                if context_input_interrupted(job) {
                    return CallerDecode::IncompleteContextFrame;
                }
                if let Err(error) =
                    decode_caller_window(job, &eng, &mut transcription, &window, &mut assembled, timing, false)
                {
                    job.queue.stop();
                    return CallerDecode::Failed(error);
                }
            }
            crate::caller_audio_job::Work::Tail(tail, total) => {
                if job.cancelled.load(Ordering::SeqCst) {
                    return CallerDecode::Stopped;
                }
                // Without EOF the held tail can contain either owned or neighbouring audio.
                if context_input_interrupted(job) {
                    return CallerDecode::IncompleteContextFrame;
                }
                // ~0.2 s minimum of audio to bother transcribing.
                if total < 3200 {
                    return CallerDecode::TooShort(total);
                }
                if job.speech_started.load(Ordering::SeqCst) {
                    if let Ok(mut env) = job.jvm.attach_current_thread() {
                        call_void(&mut env, job.target.as_obj(), "onEndOfSpeech");
                    }
                }
                if !tail.is_empty() {
                    // Published before the queue released this tail, so it is final.
                    let interactive = caller_audio_input::ended_by_caller(&job.end_reason);
                    if let Err(error) =
                        decode_caller_window(job, &eng, &mut transcription, &tail, &mut assembled, timing, interactive)
                    {
                        return CallerDecode::Failed(error);
                    }
                }
                if job.cancelled.load(Ordering::SeqCst) {
                    return CallerDecode::Stopped;
                }
                settle_context_edges(job, &eng, &transcription, &mut assembled, timing);
                if job.cancelled.load(Ordering::SeqCst) {
                    return CallerDecode::Stopped;
                }
                let started = Instant::now();
                let (text, trace) = match model_basename {
                    Some(model) => {
                        let (text, trace) = engine::Engine::finish_file_job_with_trace(
                            transcription,
                            assembled,
                            model,
                        );
                        (text, Some(trace))
                    }
                    None => (engine::Engine::finish_file_job(transcription, assembled), None),
                };
                add_stage(&mut timing.decode_ms, started);
                return CallerDecode::Text {
                    text,
                    audio_ms: total.saturating_mul(1000) / 16000,
                    trace,
                };
            }
        }
    }
}

fn decode_caller_window(
    job: &Arc<CallerJob>,
    eng: &Arc<Mutex<engine::Engine>>,
    transcription: &mut engine::TranscriptionJob,
    audio: &[f32],
    assembled: &mut String,
    timing: &mut CallerTiming,
    interactive: bool,
) -> Result<(), String> {
    // Windows decoded while audio still arrives are background work: a waiting
    // keyboard/popup final decode goes first. The tail after the caller closed its
    // input (or tapped Stop) is the request's final decode and someone is waiting on
    // it, so it is admitted as foreground like the keyboard's own final decode. That
    // cannot starve the keyboard: foreground admissions are served in arrival order,
    // so a keyboard final decode already waiting goes before any later caller tail,
    // and each caller job (one at a time, `CALLER_JOB`) makes this foreground
    // admission at most once, for a tail no longer than one model window. Interim
    // windows stay background, so a long caller stream cannot hold foreground
    // priority; keyboard preparation windows wait for at most one tail per request.
    let queued = Instant::now();
    let _permit = engine::INFERENCE_GATE.acquire(interactive);
    add_stage(&mut timing.gate_wait_ms, queued);
    if job.cancelled.load(Ordering::SeqCst) || context_input_interrupted(job) {
        return Ok(());
    }
    let started = Instant::now();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        eng.lock()
            .unwrap_or_else(|p| p.into_inner())
            .decode_window(transcription, audio, true, assembled)
    }))
    .unwrap_or_else(|_| Err("transcription failed unexpectedly".to_string()));
    add_stage(&mut timing.decode_ms, started);
    result
}

/// Settles punctuation and case at the request's edges from the caller's declared
/// context (see `context_edges`). A probe that fails or finds no evidence leaves the
/// text unchanged; neither probe text nor audio is kept or logged.
fn settle_context_edges(
    job: &Arc<CallerJob>,
    eng: &Arc<Mutex<engine::Engine>>,
    transcription: &engine::TranscriptionJob,
    assembled: &mut String,
    timing: &mut CallerTiming,
) {
    let (leading, trailing) = {
        let mut edges = std::mem::take(&mut *lock_edges(job));
        if !edges.is_active() {
            return;
        }
        // Text no rule could change costs no probe decode.
        (
            crate::context_edges::may_settle_leading_edge(assembled)
                .then(|| edges.leading_probe())
                .flatten(),
            crate::context_edges::may_settle_trailing_edge(assembled)
                .then(|| edges.trailing_probe())
                .flatten(),
        )
    };
    let interactive = caller_audio_input::ended_by_caller(&job.end_reason);
    let mut probe = |audio: &mut Vec<f32>| -> Option<String> {
        if job.cancelled.load(Ordering::SeqCst) {
            return None;
        }
        let queued = Instant::now();
        let _permit = engine::INFERENCE_GATE.acquire(interactive);
        add_stage(&mut timing.gate_wait_ms, queued);
        if job.cancelled.load(Ordering::SeqCst) {
            return None;
        }
        let started = Instant::now();
        let text = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            eng.lock().unwrap_or_else(|p| p.into_inner()).probe(transcription, audio)
        }))
        .ok()
        .and_then(Result::ok);
        add_stage(&mut timing.decode_ms, started);
        text
    };
    let mut settled = (false, false);
    if let Some(edge) = trailing.and_then(|audio| {
        audio.settle(assembled, crate::context_edges::Edge::Trailing, &mut probe)
    }) {
        *assembled = edge;
        settled.1 = true;
    }
    let start = assembled.len() - assembled.trim_start().len();
    if let Some(edge) = leading.and_then(|audio| {
        audio.settle(&assembled[start..], crate::context_edges::Edge::Leading, &mut probe)
    }) {
        assembled.replace_range(start.., &edge);
        settled.0 = true;
    }
    log::info!("caller audio: context edges settled leading={} trailing={}", settled.0, settled.1);
}

fn claim_terminal(job: &Arc<CallerJob>) -> bool {
    !job.cancelled.load(Ordering::SeqCst) && !job.terminal.swap(true, Ordering::SeqCst)
}

/// Free the caller slot, but only if it still holds *this* job.
fn clear_caller(job: &Arc<CallerJob>) {
    let mut slot = CALLER_JOB.lock().unwrap();
    if slot.as_ref().is_some_and(|current| Arc::ptr_eq(current, job)) {
        *slot = None;
    }
}

fn elapsed_ms(job: &CallerJob) -> u64 {
    job.started_at.elapsed().as_millis() as u64
}

fn caller_source_state(job: &CallerJob) -> SourceState {
    SourceState {
        cancelled: job.cancelled.load(Ordering::SeqCst),
        finalized: job.input_closed.load(Ordering::SeqCst),
        elapsed_ms: elapsed_ms(job),
        stop_after_ms: job.stop_after_ms.load(Ordering::SeqCst),
        idle_ms: elapsed_ms(job).saturating_sub(job.last_data_ms.load(Ordering::SeqCst)),
        received_data: job.first_data_ms.load(Ordering::SeqCst) != u64::MAX,
    }
}

/// Stop drains currently readable data without waiting for an unclosed writer.
/// Cancellation, safety limits, and poll errors have distinct outcomes.
fn wait_readable(fd: i32, job: &Arc<CallerJob>) -> io::Result<Readiness> {
    caller_audio_input::wait_ready_or_stop(
        &job.stop_after_ms,
        || caller_source_state(job),
        |timeout| {
            let mut poll_fd = libc::pollfd {
                fd,
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: initialized pollfd naming the descriptor owned by this reader.
            let ready = unsafe { libc::poll(&mut poll_fd, 1, timeout) };
            if ready < 0 {
                return Err(io::Error::last_os_error());
            }
            if poll_fd.revents & (libc::POLLERR | libc::POLLNVAL) != 0 {
                return Err(io::Error::from(ErrorKind::BrokenPipe));
            }
            // POLLHUP drains remaining bytes before read() reports EOF.
            Ok(ready > 0)
        },
    )
}

/// Decodes every whole frame buffered in `carry` into mono samples, leaving a partial frame behind.
fn drain_mono_frames(carry: &mut Vec<u8>, format: &SourceFormat, out: &mut Vec<f32>) {
    let frame_bytes = format.frame_bytes();
    let complete = carry.len() / frame_bytes;
    if complete == 0 {
        return;
    }

    for frame in carry[..complete * frame_bytes].chunks_exact(frame_bytes) {
        let mut sum = 0.0f32;
        for sample in frame.chunks_exact(format.bytes_per_sample) {
            sum += decode_sample(sample, format.encoding);
        }
        out.push(sum / format.channels as f32);
    }

    carry.drain(..complete * frame_bytes);
}

fn decode_sample(bytes: &[u8], encoding: i32) -> f32 {
    match encoding {
        ENCODING_PCM_8BIT => (bytes[0] as f32 - 128.0) / 128.0,
        ENCODING_PCM_FLOAT => f32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]),
        _ => i16::from_le_bytes([bytes[0], bytes[1]]) as f32 / 32768.0,
    }
}

/// Linear resampler that keeps its fractional read position across chunks, so a caller sending
/// something other than 16 kHz still produces a continuous stream for the model.
struct Resampler {
    step: f64,
    pos: f64,
    pending: Vec<f32>,
}

impl Resampler {
    fn new(from: u32, to: u32) -> Self {
        Self {
            step: from as f64 / to as f64,
            pos: 0.0,
            pending: Vec::new(),
        }
    }

    fn push(&mut self, input: &[f32], out: &mut Vec<f32>) {
        if self.step == 1.0 {
            out.extend_from_slice(input);
            return;
        }

        self.pending.extend_from_slice(input);
        while self.pos + 1.0 < self.pending.len() as f64 {
            let index = self.pos as usize;
            let frac = (self.pos - index as f64) as f32;
            out.push(self.pending[index] * (1.0 - frac) + self.pending[index + 1] * frac);
            self.pos += self.step;
        }

        let consumed = self.pos as usize;
        if consumed > 0 {
            self.pending.drain(..consumed);
            self.pos -= consumed as f64;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn assert_samples_eq(actual: &[f32], expected: &[f32]) {
        assert_eq!(actual.len(), expected.len());
        for (index, (actual, expected)) in actual.iter().zip(expected).enumerate() {
            assert!(
                (actual - expected).abs() < 1e-6,
                "sample {index}: expected {expected}, got {actual}"
            );
        }
    }

    #[test]
    fn caller_timing_omits_stages_never_entered() {
        // A warm-up that failed after 1.5 s: it is reported; gate and decode are not.
        let mut timing = CallerTiming::default();
        add_stage(&mut timing.warmup_ms, Instant::now() - Duration::from_millis(1_500));
        let values = caller_timing_values(u64::MAX, 2_000, &timing, 3_600);
        assert_eq!(values[0], -1);
        assert_eq!(values[1], 2_000);
        assert!(values[2] >= 1_500);
        assert_eq!(&values[3..], &[-1, -1, 1_600]);
        // An entered stage reports its time even when it is 0 ms, and accumulates.
        add_stage(&mut timing.gate_wait_ms, Instant::now() + Duration::from_secs(1));
        add_stage(&mut timing.decode_ms, Instant::now() - Duration::from_millis(40));
        add_stage(&mut timing.decode_ms, Instant::now() - Duration::from_millis(60));
        let values = caller_timing_values(300, u64::MAX, &timing, 3_600);
        assert_eq!(values[0], 300);
        assert_eq!(values[1], -1);
        assert_eq!(values[3], 0);
        assert!(values[4] >= 100);
        assert_eq!(values[5], -1);
    }

    #[test]
    fn source_format_rejects_unsupported_declarations() {
        assert!(SourceFormat::new(3_999, 1, ENCODING_PCM_16BIT).is_none());
        assert!(SourceFormat::new(192_001, 1, ENCODING_PCM_16BIT).is_none());
        assert!(SourceFormat::new(16_000, 0, ENCODING_PCM_16BIT).is_none());
        assert!(SourceFormat::new(16_000, 9, ENCODING_PCM_16BIT).is_none());
        assert!(SourceFormat::new(16_000, 1, -1).is_none());
    }

    #[test]
    fn source_format_accepts_boundary_rates_channels_and_encodings() {
        let low = SourceFormat::new(4_000, 1, ENCODING_PCM_8BIT).unwrap();
        let high = SourceFormat::new(192_000, 8, ENCODING_PCM_FLOAT).unwrap();
        let pcm16 = SourceFormat::new(16_000, 2, ENCODING_PCM_16BIT).unwrap();

        assert_eq!(low.frame_bytes(), 1);
        assert_eq!(high.frame_bytes(), 32);
        assert_eq!(pcm16.frame_bytes(), 4);
    }

    #[test]
    fn decode_sample_normalizes_supported_pcm_encodings() {
        assert_samples_eq(
            &[
                decode_sample(&[0], ENCODING_PCM_8BIT),
                decode_sample(&[128], ENCODING_PCM_8BIT),
                decode_sample(&[255], ENCODING_PCM_8BIT),
            ],
            &[-1.0, 0.0, 127.0 / 128.0],
        );
        assert_samples_eq(
            &[
                decode_sample(&i16::MIN.to_le_bytes(), ENCODING_PCM_16BIT),
                decode_sample(&0i16.to_le_bytes(), ENCODING_PCM_16BIT),
                decode_sample(&i16::MAX.to_le_bytes(), ENCODING_PCM_16BIT),
            ],
            &[-1.0, 0.0, i16::MAX as f32 / 32768.0],
        );
        assert_samples_eq(
            &[decode_sample(&0.25f32.to_le_bytes(), ENCODING_PCM_FLOAT)],
            &[0.25],
        );
    }

    #[test]
    fn drain_mono_frames_downmixes_multichannel_pcm() {
        let format = SourceFormat::new(16_000, 2, ENCODING_PCM_16BIT).unwrap();
        let mut carry = Vec::new();
        carry.extend_from_slice(&16_384i16.to_le_bytes());
        carry.extend_from_slice(&(-16_384i16).to_le_bytes());
        carry.extend_from_slice(&8_192i16.to_le_bytes());
        carry.extend_from_slice(&16_384i16.to_le_bytes());
        let mut out = Vec::new();

        drain_mono_frames(&mut carry, &format, &mut out);

        assert_samples_eq(&out, &[0.0, 0.375]);
        assert!(carry.is_empty());
    }

    #[test]
    fn drain_mono_frames_preserves_partial_frames_between_chunks() {
        let format = SourceFormat::new(16_000, 2, ENCODING_PCM_16BIT).unwrap();
        let frame = [1_024i16.to_le_bytes(), 3_072i16.to_le_bytes()].concat();
        let mut carry = frame[..3].to_vec();
        let mut out = Vec::new();

        drain_mono_frames(&mut carry, &format, &mut out);
        assert!(out.is_empty());
        assert_eq!(carry, frame[..3]);

        carry.extend_from_slice(&frame[3..]);
        drain_mono_frames(&mut carry, &format, &mut out);
        assert_samples_eq(&out, &[0.0625]);
        assert!(carry.is_empty());
    }

    #[test]
    fn resampler_passes_through_target_rate_audio() {
        let mut resampler = Resampler::new(16_000, 16_000);
        let mut out = Vec::new();

        resampler.push(&[0.0, 0.25], &mut out);
        resampler.push(&[0.5, 1.0], &mut out);

        assert_samples_eq(&out, &[0.0, 0.25, 0.5, 1.0]);
    }

    #[test]
    fn resampler_upsamples_continuously_across_chunks() {
        let mut resampler = Resampler::new(8_000, 16_000);
        let mut out = Vec::new();

        resampler.push(&[0.0, 1.0, 2.0], &mut out);
        resampler.push(&[3.0], &mut out);

        assert_samples_eq(&out, &[0.0, 0.5, 1.0, 1.5, 2.0, 2.5]);
    }

    #[test]
    fn resampler_downsamples_continuously_across_chunks() {
        let mut resampler = Resampler::new(32_000, 16_000);
        let mut out = Vec::new();

        resampler.push(&[0.0, 1.0, 2.0, 3.0, 4.0], &mut out);
        resampler.push(&[5.0, 6.0], &mut out);

        assert_samples_eq(&out, &[0.0, 2.0, 4.0]);
    }
}

// --- Audio + endpointing ------------------------------------------------------

fn audio_callback(shared: &Arc<Endpoint>, data: &[f32], analyzer: &mut AudioAnalyzer) {
    if shared.finalized.load(Ordering::SeqCst) {
        return;
    }

    // RMS -> smoothed level in 0..1 (same scaling as voice_session).
    let mut sum = 0.0f32;
    for &x in data {
        sum += x * x;
    }
    let rms = (sum / (data.len().max(1) as f32)).sqrt();
    let level = (rms * 6.0).clamp(0.0, 1.0);

    analyzer.endpointer.push(data);
    let is_speech = analyzer.endpointer.is_voiced();

    shared.audio_buffer.lock().unwrap().push(data);

    if is_speech {
        shared.last_voice_ms.store(
            (shared.started_at.elapsed().as_millis() as u64).saturating_sub(shared.capture_ready_ms.load(Ordering::SeqCst)),
            Ordering::Relaxed,
        );
        // First detected speech -> notify beginningOfSpeech exactly once.
        if shared
            .speech_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
        {
            if let Ok(mut env) = shared.jvm.attach_current_thread() {
                call_void(&mut env, shared.target.as_obj(), "onBeginningOfSpeech");
            }
        }
    }

    // Throttled mic-level updates for the keyboard's waveform UI.
    if analyzer.last_level_sent.elapsed() >= Duration::from_millis(LEVEL_UPDATE_MS) {
        analyzer.last_level_sent = Instant::now();
        if let Ok(mut env) = shared.jvm.attach_current_thread() {
            call_rms(&mut env, shared.target.as_obj(), level * 10.0);
        }
    }
}

fn endpoint_monitor(shared: Arc<Endpoint>, stream: Arc<Mutex<Option<SendStream>>>) {
    loop {
        std::thread::sleep(Duration::from_millis(ENDPOINT_MONITOR_MS));

        if shared.cancelled.load(Ordering::SeqCst) || shared.finalized.load(Ordering::SeqCst) {
            return;
        }

        let ready = shared.capture_ready_ms.load(Ordering::SeqCst);
        if ready == u64::MAX { continue; }
        let elapsed = shared.started_at.elapsed().saturating_sub(Duration::from_millis(ready));
        let speech = shared.speech_started.load(Ordering::SeqCst);
        let silence = Duration::from_millis(
            (elapsed.as_millis() as u64)
                .saturating_sub(shared.last_voice_ms.load(Ordering::Relaxed)),
        );

        let done = (speech && silence >= Duration::from_millis(SILENCE_MS))
            || elapsed >= Duration::from_millis(MAX_SESSION_MS)
            || (!speech && elapsed >= Duration::from_millis(NO_SPEECH_TIMEOUT_MS));

        if done {
            finalize(shared, stream);
            return;
        }
    }
}

/// Stop capture, run the model on the buffered audio and deliver results/error.
/// Idempotent: only the first caller (monitor or explicit stop) does the work.
fn finalize(shared: Arc<Endpoint>, stream: Arc<Mutex<Option<SendStream>>>) {
    if shared
        .finalized
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return; // already finalised/cancelled
    }
    shared.inference_running.store(true, Ordering::SeqCst);

    // Stop the microphone (also drops the audio callback's Arc<Endpoint>).
    *stream.lock().unwrap() = None;

    let (tail, total_samples) = {
        let mut capture = shared.audio_buffer.lock().unwrap();
        (capture.take_tail(), capture.total_samples())
    };
    let speech = shared.speech_started.load(Ordering::SeqCst);

    let mut env = match shared.jvm.attach_current_thread() {
        Ok(e) => e,
        Err(_) => {
            shared.inference_running.store(false, Ordering::SeqCst);
            clear_session(&shared);
            return;
        }
    };
    let target = shared.target.as_obj();

    if speech && !shared.cancelled.load(Ordering::SeqCst) {
        call_void(&mut env, target, "onEndOfSpeech");
    }

    // ~0.2s minimum of audio to bother transcribing.
    if total_samples < 3200 {
        if !shared.cancelled.load(Ordering::SeqCst) {
            call_outcome(
                &mut env,
                target,
                1,
                total_samples.saturating_mul(1000) / 16000,
            );
            call_error(&mut env, target, ERROR_NO_MATCH);
        }
        if let Some(completion) = shared.background.cancel() {
            let _ = completion.recv();
        }
        shared.inference_running.store(false, Ordering::SeqCst);
        clear_session(&shared);
        return;
    }

    let Some(completion) = shared.background.finish(tail, total_samples) else {
        if !shared.cancelled.load(Ordering::SeqCst) {
            call_error(&mut env, target, ERROR_SERVER);
        }
        shared.inference_running.store(false, Ordering::SeqCst);
        clear_session(&shared);
        return;
    };
    match completion.recv() {
        Ok(Completion::Finished {
            text,
            audio_ms,
            compute_ms,
            pipeline,
        }) if !shared.cancelled.load(Ordering::SeqCst) => {
            crate::background_transcription::notify_pipeline(&mut env, target, &pipeline);
            call_metrics(&mut env, target, audio_ms, compute_ms);
            match text {
                _ if shared.cancelled.load(Ordering::SeqCst) => {}
                Ok(text) if !text.trim().is_empty() => {
                    call_outcome(&mut env, target, 0, audio_ms);
                    call_results(&mut env, target, &text);
                }
                Ok(_) => {
                    call_outcome(&mut env, target, 2, audio_ms);
                    call_error(&mut env, target, ERROR_NO_MATCH);
                }
                Err(e) => {
                    log::error!("Transcription failed: {}", e);
                    call_error(&mut env, target, ERROR_SERVER);
                }
            }
        }
        Ok(Completion::Cancelled) | Ok(Completion::Finished { .. }) => {}
        Err(_) if !shared.cancelled.load(Ordering::SeqCst) => {
            call_error(&mut env, target, ERROR_SERVER)
        }
        Err(_) => {}
    }

    shared.inference_running.store(false, Ordering::SeqCst);
    clear_session(&shared);
}

/// Clear the global session, but only if it is still *this* session — a newer
/// `startListening` may already have installed a fresh one.
fn clear_session(shared: &Arc<Endpoint>) {
    let mut guard = SESSION.lock().unwrap();
    if let Some(s) = guard.as_ref() {
        if Arc::ptr_eq(&s.shared, shared) {
            *guard = None;
            release_session_owner(OWNER_RECOGNITION_SERVICE);
        }
    }
}
