//! Compile the real worker without JNI/native inference. Only its external
//! channel/JNI/engine adapters are fakes; capture, planning and padding are real.
extern crate self as crossbeam_channel;
extern crate self as jni;
extern crate self as log;
#[macro_export]
macro_rules! error { ($($args:tt)*) => { eprintln!($($args)*); }; }

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

pub struct Sender<T>(mpsc::Sender<T>);
pub struct Receiver<T>(Arc<Mutex<mpsc::Receiver<T>>>);
impl<T> Clone for Receiver<T> {
    fn clone(&self) -> Self {
        Self(self.0.clone())
    }
}
impl<T> Sender<T> {
    pub fn send(&self, value: T) -> Result<(), mpsc::SendError<T>> {
        self.0.send(value)
    }
}
impl<T> Receiver<T> {
    pub fn recv(&self) -> Result<T, mpsc::RecvError> {
        self.0.lock().unwrap().recv()
    }
    pub fn recv_timeout(&self, timeout: Duration) -> Result<T, mpsc::RecvTimeoutError> {
        self.0.lock().unwrap().recv_timeout(timeout)
    }
}
pub fn unbounded<T>() -> (Sender<T>, Receiver<T>) {
    let (tx, rx) = mpsc::channel();
    (Sender(tx), Receiver(Arc::new(Mutex::new(rx))))
}
pub fn bounded<T>(_: usize) -> (Sender<T>, Receiver<T>) {
    unbounded()
}

pub mod objects {
    pub struct JObject;
    pub struct GlobalRef;
    impl GlobalRef {
        pub fn as_obj(&self) -> &JObject {
            &JObject
        }
    }
    pub enum JValue {
        Long(i64),
        Int(i32),
    }
    pub struct Returned;
    impl Returned {
        pub fn j(&self) -> Result<i64, ()> {
            Ok(42)
        }
    }
}
static CLEARED: AtomicUsize = AtomicUsize::new(0);
pub struct JNIEnv;
impl JNIEnv {
    pub fn call_method(
        &mut self,
        _: &objects::JObject,
        name: &str,
        _: &str,
        _: &[objects::JValue],
    ) -> Result<objects::Returned, ()> {
        if name == "getTroubleshootingSessionId" {
            Ok(objects::Returned)
        } else {
            Err(())
        }
    }
    pub fn exception_clear(&mut self) -> Result<(), ()> {
        CLEARED.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }
}
pub struct JavaVM;
impl JavaVM {
    pub fn attach_current_thread(&self) -> Result<JNIEnv, ()> {
        Ok(JNIEnv)
    }
}

#[path = "../src/audio.rs"]
mod audio;
#[path = "../src/audio_finalization.rs"]
mod audio_finalization;
#[path = "../src/background_chunking.rs"]
mod background_chunking;
#[path = "../src/background_transcription.rs"]
mod background_transcription;
#[path = "../src/long_audio.rs"]
mod long_audio;

#[derive(Default)]
struct Control {
    tiny_asr: bool,
    calls: usize,
    decoded_lengths: Vec<usize>,
    refreshes: usize,
    request_terms: Vec<String>,
    request_language: Option<String>,
    request_model_identity: Option<String>,
    expected_model_identity: Option<String>,
    panic_on_refresh: bool,
    entered: bool,
    release: bool,
    block: bool,
    fail_at: Option<usize>,
    panic_at: Option<usize>,
}
type SharedControl = Arc<(Mutex<Control>, Condvar)>;

#[path = "../src/inference_gate.rs"]
mod inference_gate;
mod engine {
    pub(crate) static INFERENCE_GATE: std::sync::LazyLock<crate::inference_gate::Gate> =
        std::sync::LazyLock::new(crate::inference_gate::Gate::default);
    use super::*;
    use std::collections::VecDeque;
    static ENGINE: OnceLock<Mutex<Option<Arc<Mutex<Engine>>>>> = OnceLock::new();
    static COLD_LOADS: Mutex<VecDeque<ColdLoad>> = Mutex::new(VecDeque::new());
    static LOAD_STATUSES: Mutex<Vec<&'static str>> = Mutex::new(Vec::new());

    pub(super) struct ColdLoad {
        pub statuses: &'static [&'static str],
        pub result: Result<Arc<Mutex<Engine>>, &'static str>,
        pub started: mpsc::Sender<()>,
        pub resume: Option<mpsc::Receiver<()>>,
    }

    pub(super) fn set_cold_loads(loads: impl IntoIterator<Item = ColdLoad>) {
        *ENGINE.get_or_init(|| Mutex::new(None)).lock().unwrap() = None;
        *COLD_LOADS.lock().unwrap() = loads.into_iter().collect();
        LOAD_STATUSES.lock().unwrap().clear();
    }

    pub(super) fn load_statuses() -> Vec<&'static str> {
        LOAD_STATUSES.lock().unwrap().clone()
    }

    fn load(report_status: bool) -> Result<Arc<Mutex<Engine>>, String> {
        let attempt = COLD_LOADS.lock().unwrap().pop_front();
        let Some(attempt) = attempt else {
            return get_engine().ok_or_else(|| "not loaded".into());
        };
        if report_status {
            LOAD_STATUSES.lock().unwrap().extend(attempt.statuses);
        }
        let _ = attempt.started.send(());
        if let Some(resume) = attempt.resume {
            resume.recv_timeout(Duration::from_secs(5)).unwrap();
        }
        attempt.result.map_err(str::to_string)
    }
    pub struct Engine {
        pub limit: Option<usize>,
        pub control: SharedControl,
    }
    #[derive(Default)]
    pub(crate) struct RecognitionRequest {
        pub(crate) terms: Vec<String>,
        pub(crate) language: Option<String>,
        pub(crate) model_identity: Option<String>,
    }

    pub struct TranscriptionJob {
        count: usize,
        text: String,
    }
    impl TranscriptionJob {
        pub fn finish(self) -> String {
            self.text + " | cleaned once"
        }
    }
    pub fn install(engine: Engine) {
        *ENGINE.get_or_init(|| Mutex::new(None)).lock().unwrap() =
            Some(Arc::new(Mutex::new(engine)));
    }
    pub fn get_engine() -> Option<Arc<Mutex<Engine>>> {
        ENGINE
            .get_or_init(|| Mutex::new(None))
            .lock()
            .unwrap()
            .clone()
    }
    #[allow(dead_code)] // Used by the regression's pre-fix control.
    pub fn load_current_engine_from_thread(
        _: &Arc<JavaVM>,
        _: &objects::GlobalRef,
    ) -> Result<Arc<Mutex<Engine>>, String> {
        load(true)
    }
    pub fn load_current_engine_silently_from_thread(
        _: &Arc<JavaVM>,
        _: &objects::GlobalRef,
    ) -> Result<Arc<Mutex<Engine>>, String> {
        load(false)
    }
    pub fn pin_current_engine(_: &mut JNIEnv, _: &objects::JObject) -> Result<Arc<Mutex<Engine>>, String> {
        get_engine().ok_or_else(|| "not loaded".into())
    }
    impl Engine {
        pub fn background_window_limit(&self) -> Option<usize> {
            self.limit
        }
        pub fn tiny_asr_background_window_limit(&self) -> Option<usize> {
            self.limit.filter(|_| self.control.0.lock().unwrap().tiny_asr)
        }
        pub fn diagnostic_family(&self) -> i32 {
            2
        }
        pub fn refresh_final_terms(&self, _: &mut TranscriptionJob) {
            let mut state = self.control.0.lock().unwrap();
            state.refreshes += 1;
            let panic = state.panic_on_refresh;
            drop(state);
            assert!(!panic, "injected term refresh panic");
        }
        pub fn begin_request_transcription(&self, request: &RecognitionRequest)
            -> Result<TranscriptionJob, String>
        {
            self.validate_recognition_request(request)?;
            let mut control = self.control.0.lock().unwrap();
            control.request_terms.clone_from(&request.terms);
            control.request_language.clone_from(&request.language);
            control.request_model_identity.clone_from(&request.model_identity);
            Ok(TranscriptionJob {
                count: 0,
                text: String::new(),
            })
        }

        pub fn validate_recognition_request(&self, request: &RecognitionRequest) -> Result<(), String> {
            let control = self.control.0.lock().unwrap();
            if request.model_identity.is_some() && control.expected_model_identity.is_some()
                && request.model_identity != control.expected_model_identity
            {
                return Err("The speech model changed; try again".into());
            }
            Ok(())
        }

        pub fn prepared_window_count(job: &TranscriptionJob) -> usize {
            job.count
        }
        fn decode(&mut self, samples: &[f32]) -> Result<String, String> {
            let (state, changed) = &*self.control;
            let mut state = state.lock().unwrap();
            state.calls += 1;
            state.decoded_lengths.push(samples.len());
            let call = state.calls;
            state.entered = true;
            changed.notify_all();
            while state.block && !state.release {
                let (next, timeout) = changed.wait_timeout(state, Duration::from_secs(5)).unwrap();
                state = next;
                assert!(!timeout.timed_out(), "test did not release decode");
            }
            let fail = state.fail_at == Some(call);
            let panic = state.panic_at == Some(call);
            drop(state);
            assert!(!panic, "injected decode panic");
            if fail {
                return Err("injected window failure".into());
            }
            // A reproducible decoder sensitive to every sample and padding.
            let hash = samples.iter().fold(0u64, |hash, sample| {
                hash.wrapping_mul(31).wrapping_add(sample.to_bits() as u64)
            });
            Ok(format!("window {:x} has {} samples", hash, samples.len()))
        }
        pub fn prepare_complete_window(
            &mut self,
            job: &mut TranscriptionJob,
            mut audio: Vec<f32>,
        ) -> Result<(), String> {
            audio_finalization::append_final_decode_silence(&mut audio);
            // Deliberately reproduce the former take/restore panic hazard.
            // Worker panic recovery must discard this arbitrarily mutated job.
            let previous = std::mem::take(&mut job.text);
            let text = match self.decode(&audio) {
                Ok(text) => text,
                Err(error) => {
                    job.text = previous;
                    return Err(error);
                }
            };
            job.text = long_audio::stitch(&previous, &text);
            job.count += 1;
            Ok(())
        }
        pub fn transcribe_into(
            &mut self,
            job: &mut TranscriptionJob,
            samples: &[f32],
            pad_final: bool,
        ) -> Result<(), String> {
            let windows = self
                .limit
                .map(|limit| long_audio::windows(samples, limit))
                .unwrap_or_else(|| vec![0..samples.len()]);
            assert!(job.count < windows.len());
            for (index, window) in windows.iter().enumerate().skip(job.count) {
                let mut audio = samples[window.clone()].to_vec();
                if index + 1 < windows.len() || pad_final {
                    audio_finalization::append_final_decode_silence(&mut audio);
                }
                let text = self.decode(&audio)?;
                job.text = long_audio::stitch(&job.text, &text);
            }
            Ok(())
        }
    }
}

static TEST_LOCK: Mutex<()> = Mutex::new(());
fn setup(
    limit: Option<usize>,
    fail_at: Option<usize>,
    panic_at: Option<usize>,
    block: bool,
) -> (
    background_transcription::BackgroundTranscriber,
    Arc<Mutex<background_chunking::CaptureBuffer>>,
    SharedControl,
) {
    setup_with_preparation(limit, fail_at, panic_at, block,
        background_transcription::CapturePreparation::BoundedModels)
}

fn setup_with_preparation(
    limit: Option<usize>,
    fail_at: Option<usize>,
    panic_at: Option<usize>,
    block: bool,
    policy: background_transcription::CapturePreparation,
) -> (
    background_transcription::BackgroundTranscriber,
    Arc<Mutex<background_chunking::CaptureBuffer>>,
    SharedControl,
) {
    let control = Arc::new((
        Mutex::new(Control {
            fail_at,
            panic_at,
            block,
            ..Control::default()
        }),
        Condvar::new(),
    ));
    engine::install(engine::Engine {
        limit,
        control: control.clone(),
    });
    let capture = Arc::new(Mutex::new(background_chunking::CaptureBuffer::default()));
    let worker = background_transcription::BackgroundTranscriber::start_with_capture(
        Arc::new(JavaVM),
        objects::GlobalRef,
        Some((capture.clone(), policy)),
    );
    (worker, capture, control)
}
fn audio() -> Vec<f32> {
    (0..55_000)
        .map(|i| ((i % 37) as f32 - 18.0) / 20.0)
        .collect()
}
fn wait_for(control: &SharedControl, calls: usize) {
    let (state, changed) = &**control;
    let mut state = state.lock().unwrap();
    while state.calls < calls {
        let (next, timeout) = changed.wait_timeout(state, Duration::from_secs(5)).unwrap();
        state = next;
        assert!(!timeout.timed_out(), "worker did not decode");
    }
}
fn release(control: &SharedControl) {
    let mut state = control.0.lock().unwrap();
    state.release = true;
    control.1.notify_all();
}
fn finish(
    worker: &background_transcription::BackgroundTranscriber,
    capture: &Arc<Mutex<background_chunking::CaptureBuffer>>,
) -> (String, usize) {
    let mut capture = capture.lock().unwrap();
    let count = capture.total_samples();
    let samples = capture.take_tail();
    drop(capture);
    match worker
        .finish(samples, count)
        .unwrap()
        .recv_timeout(Duration::from_secs(5))
        .unwrap()
    {
        background_transcription::Completion::Finished { text, pipeline, .. } => {
            (text.unwrap(), pipeline.prepared_windows)
        }
        _ => panic!("unexpected cancellation"),
    }
}

#[test]
fn preparation_matches_deferred_audio_and_cleans_only_once() {
    let _serial = TEST_LOCK.lock().unwrap();
    let original = audio();
    let (plain, capture, _) = setup(Some(16_000), None, None, false);
    capture.lock().unwrap().push(&original);
    let (expected, _) = finish(&plain, &capture);
    let (early, capture, control) = setup(Some(16_000), None, None, false);
    capture.lock().unwrap().push(&original);
    early.request_preparation();
    wait_for(&control, 1);
    let (actual, prepared) = finish(&early, &capture);
    assert_eq!(actual, expected);
    assert_eq!(prepared, 1);
    assert_eq!(control.0.lock().unwrap().refreshes, 1);
    assert_eq!(actual.matches("cleaned once").count(), 1);
}

#[test]
fn tiny_asr_capture_reuses_the_completed_window_at_stop() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (worker, capture, control) = setup_with_preparation(Some(16_000), None, None, false,
        background_transcription::CapturePreparation::TinyAsr);
    control.0.lock().unwrap().tiny_asr = true;
    capture.lock().unwrap().push(&audio());
    worker.request_preparation();
    wait_for(&control, 1);
    assert_eq!(finish(&worker, &capture).1, 1);
}

#[test]
fn failed_preparation_retains_original_and_retries_only_at_stop() {
    let _serial = TEST_LOCK.lock().unwrap();
    for panic_at in [None, Some(1)] {
        let (plain, capture, _) = setup(Some(16_000), None, None, false);
        capture.lock().unwrap().push(&audio());
        let (expected, _) = finish(&plain, &capture);
        let (early, capture, control) = setup(Some(16_000), Some(1), panic_at, false);
        capture.lock().unwrap().push(&audio());
        early.request_preparation();
        wait_for(&control, 1);
        let (actual, prepared) = finish(&early, &capture);
        assert_eq!(actual, expected);
        assert_eq!(prepared, 0);
        assert_eq!(
            control.0.lock().unwrap().refreshes,
            usize::from(panic_at.is_none()),
            "even zero-window capture jobs must refresh terms at Stop"
        );
    }
}

#[test]
fn failure_after_one_success_preserves_cached_prefix_without_duplication() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (plain, capture, _) = setup(Some(16_000), None, None, false);
    capture.lock().unwrap().push(&audio());
    let (expected, _) = finish(&plain, &capture);
    let (worker, capture, control) = setup(Some(16_000), Some(2), None, false);
    capture.lock().unwrap().push(&audio());
    worker.request_preparation();
    wait_for(&control, 1);
    worker.request_preparation();
    wait_for(&control, 2);
    let (actual, prepared) = finish(&worker, &capture);
    assert_eq!(actual, expected);
    assert_eq!(prepared, 1);
}

#[test]
fn panic_after_a_success_discards_mutated_cache_and_decodes_every_word() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (plain, capture, _) = setup(Some(16_000), None, None, false);
    capture.lock().unwrap().push(&audio());
    let (expected, _) = finish(&plain, &capture);
    let (worker, capture, control) = setup(Some(16_000), None, Some(2), false);
    capture.lock().unwrap().push(&audio());
    worker.request_preparation();
    wait_for(&control, 1);
    worker.request_preparation();
    wait_for(&control, 2);
    let (actual, prepared) = finish(&worker, &capture);
    assert_eq!(actual, expected);
    assert_eq!(prepared, 0);
}

#[test]
fn recognition_options_reach_only_their_own_job() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (_, _, control) = setup(None, None, None, false);
    let words = vec!["Droneboard".to_string(), "Zapstore".to_string()];
    let worker = background_transcription::BackgroundTranscriber::start_recognition_request(
        Arc::new(JavaVM),
        objects::GlobalRef,
        engine::RecognitionRequest {
            terms: words.clone(),
            language: Some("de".into()),
            model_identity: Some("model.gguf".into()),
        },
    );
    let completion = worker.finish(audio(), 55_000).unwrap();
    assert!(matches!(
        completion.recv_timeout(Duration::from_secs(5)).unwrap(),
        background_transcription::Completion::Finished { .. }
    ));
    {
        let control = control.0.lock().unwrap();
        assert_eq!(control.request_terms, words);
        assert_eq!(control.request_language.as_deref(), Some("de"));
        assert_eq!(control.request_model_identity.as_deref(), Some("model.gguf"));
    }
    // The next request sent no options.
    let worker = background_transcription::BackgroundTranscriber::start(
        Arc::new(JavaVM),
        objects::GlobalRef,
    );
    let completion = worker.finish(audio(), 55_000).unwrap();
    assert!(matches!(
        completion.recv_timeout(Duration::from_secs(5)).unwrap(),
        background_transcription::Completion::Finished { .. }
    ));
    let control = control.0.lock().unwrap();
    assert!(control.request_terms.is_empty());
    assert!(control.request_language.is_none());
    assert!(control.request_model_identity.is_none());
}

#[test]
fn selection_change_after_short_capture_starts_keeps_its_admitted_engine() {
    let _serial = TEST_LOCK.lock().unwrap();
    use background_transcription::{BackgroundTranscriber, Completion};

    for model_identity in [None, Some("4|old model".to_string())] {
        let (_, _, admitted) = setup(None, None, None, false);
        admitted.0.lock().unwrap().expected_model_identity = Some("4|old model".to_string());
        let worker = match model_identity {
            Some(identity) => BackgroundTranscriber::start_recognition_request(
                Arc::new(JavaVM),
                objects::GlobalRef,
                engine::RecognitionRequest {
                    language: Some("de".into()),
                    model_identity: Some(identity),
                    ..engine::RecognitionRequest::default()
                },
            ),
            None => BackgroundTranscriber::start_with_capture(Arc::new(JavaVM), objects::GlobalRef, None),
        };

        // Simulate the downloader committing a later engine before Stop. No
        // utterance window has been prepared and the worker need not have run.
        let (_, _, next) = setup(None, None, None, false);
        next.0.lock().unwrap().expected_model_identity = Some("5|new model".to_string());
        let completion = worker.finish(vec![0.1; 4000], 4000).unwrap();
        let result = completion.recv_timeout(Duration::from_secs(5)).unwrap();
        let Completion::Finished { text, pipeline, .. } = result else {
            panic!("expected a transcript");
        };
        assert!(text.unwrap().ends_with("cleaned once"));
        assert_eq!(pipeline.prepared_windows, 0);
        assert_eq!(admitted.0.lock().unwrap().calls, 1);
        assert_eq!(next.0.lock().unwrap().calls, 0);
    }
}

#[test]
fn named_short_capture_refuses_an_engine_that_was_replaced_before_admission() {
    let _serial = TEST_LOCK.lock().unwrap();
    use background_transcription::{BackgroundTranscriber, Completion};

    let (_, _, current) = setup(None, None, None, false);
    current.0.lock().unwrap().expected_model_identity = Some("5|new model".to_string());
    let worker = BackgroundTranscriber::start_recognition_request(
        Arc::new(JavaVM),
        objects::GlobalRef,
        engine::RecognitionRequest {
            language: Some("de".into()),
            model_identity: Some("4|old model".into()),
            ..engine::RecognitionRequest::default()
        },
    );
    let completion = worker.finish(vec![0.1; 4000], 4000).unwrap();
    let result = completion.recv_timeout(Duration::from_secs(5)).unwrap();
    assert!(matches!(result, Completion::Finished { text: Err(error), .. }
        if error == "The speech model changed; try again"));
    assert_eq!(current.0.lock().unwrap().calls, 0);
}

#[test]
fn cold_capture_pins_the_loaded_revision_and_keeps_fallback_silent() {
    let _serial = TEST_LOCK.lock().unwrap();
    use background_transcription::{BackgroundTranscriber, Completion};

    let (_, _, admitted) = setup(None, None, None, false);
    admitted.0.lock().unwrap().expected_model_identity = Some("4|old model".into());
    let (started, loading) = mpsc::channel();
    engine::set_cold_loads([engine::ColdLoad {
        statuses: &["Waiting for model...", "Error loading selected model; using built-in model", "Ready"],
        result: Ok(engine::get_engine().unwrap()),
        started,
        resume: None,
    }]);
    let worker = BackgroundTranscriber::start_recognition_request(
        Arc::new(JavaVM),
        objects::GlobalRef,
        engine::RecognitionRequest {
            language: Some("de".into()),
            model_identity: Some("4|old model".into()),
            ..engine::RecognitionRequest::default()
        },
    );
    loading.recv_timeout(Duration::from_secs(5)).unwrap();
    assert!(engine::load_statuses().is_empty());

    let (_, _, replacement) = setup(None, None, None, false);
    replacement.0.lock().unwrap().expected_model_identity = Some("5|new model".into());
    let completion = worker.finish(vec![0.1; 4000], 4000).unwrap();
    assert!(matches!(completion.recv_timeout(Duration::from_secs(5)).unwrap(),
        Completion::Finished { text: Ok(_), .. }));
    assert_eq!(admitted.0.lock().unwrap().calls, 1);
    assert_eq!(replacement.0.lock().unwrap().calls, 0);
    assert!(engine::load_statuses().is_empty());
}

#[test]
fn a_cold_load_failure_retries_at_stop_and_reports_one_completion() {
    let _serial = TEST_LOCK.lock().unwrap();
    use background_transcription::{BackgroundTranscriber, Completion};

    let (started, loading) = mpsc::channel();
    let (release, resume) = mpsc::channel();
    let (retried, retry) = mpsc::channel();
    engine::set_cold_loads([
        engine::ColdLoad {
            statuses: &["Waiting for model...", "Error: no model installed"],
            result: Err("no model installed"),
            started,
            resume: Some(resume),
        },
        engine::ColdLoad {
            statuses: &["Checking assets...", "Error: model unavailable"],
            result: Err("model unavailable"),
            started: retried,
            resume: None,
        },
    ]);
    let worker = BackgroundTranscriber::start(Arc::new(JavaVM), objects::GlobalRef);
    loading.recv_timeout(Duration::from_secs(5)).unwrap();
    let prewarm_statuses = engine::load_statuses();
    release.send(()).unwrap();
    assert!(prewarm_statuses.is_empty());
    assert!(matches!(retry.try_recv(), Err(mpsc::TryRecvError::Empty)));

    let completion = worker.finish(vec![0.1; 4000], 4000).unwrap();
    retry.recv_timeout(Duration::from_secs(5)).unwrap();
    assert!(matches!(completion.recv_timeout(Duration::from_secs(5)).unwrap(),
        Completion::Finished { text: Err(error), .. } if error == "model unavailable"));
    assert!(engine::load_statuses().is_empty());
    assert!(worker.finish(vec![0.1; 4000], 4000).is_none());
    assert!(matches!(completion.recv_timeout(Duration::from_secs(5)),
        Err(mpsc::RecvTimeoutError::Disconnected)));
}

#[test]
fn cancel_during_cold_loading_does_not_notify_or_wait_for_request_validation() {
    let _serial = TEST_LOCK.lock().unwrap();
    use background_transcription::{BackgroundTranscriber, Completion};

    let (_, _, control) = setup(None, None, None, false);
    let loaded = engine::get_engine().unwrap();
    let held_engine = loaded.lock().unwrap();
    let (started, loading) = mpsc::channel();
    let (release, resume) = mpsc::channel();
    engine::set_cold_loads([engine::ColdLoad {
        statuses: &["Waiting for model...", "Ready"],
        result: Ok(loaded.clone()),
        started,
        resume: Some(resume),
    }]);
    let worker = BackgroundTranscriber::start_recognition_request(
        Arc::new(JavaVM),
        objects::GlobalRef,
        engine::RecognitionRequest {
            language: Some("de".into()),
            ..engine::RecognitionRequest::default()
        },
    );
    loading.recv_timeout(Duration::from_secs(5)).unwrap();
    let completion = worker.cancel().unwrap();
    assert!(worker.finish(vec![0.1; 4000], 4000).is_none());
    release.send(()).unwrap();
    let result = completion.recv_timeout(Duration::from_secs(5));
    drop(held_engine);
    assert!(matches!(result, Ok(Completion::Cancelled)));
    assert!(engine::load_statuses().is_empty());
    assert_eq!(control.0.lock().unwrap().calls, 0);
}

#[test]
fn default_worker_stop_then_discard_still_delivers_cleanup() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (_, _, control) = setup(None, None, None, true);
    let worker = background_transcription::BackgroundTranscriber::start(
        Arc::new(JavaVM),
        objects::GlobalRef,
    );
    let completion = worker.finish(audio(), 55_000).unwrap();
    wait_for(&control, 1);
    assert!(worker.cancel().is_none());
    release(&control);
    assert!(matches!(
        completion.recv_timeout(Duration::from_secs(5)).unwrap(),
        background_transcription::Completion::Finished { .. }
    ));
}

#[test]
fn cancel_during_preparation_suppresses_delivery_and_finish() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (worker, capture, control) = setup(Some(16_000), None, None, true);
    capture.lock().unwrap().push(&audio());
    worker.request_preparation();
    wait_for(&control, 1);
    let cancelled = worker.cancel().unwrap();
    assert!(worker.finish(audio(), 55_000).is_none());
    release(&control);
    assert!(matches!(
        cancelled.recv_timeout(Duration::from_secs(5)).unwrap(),
        background_transcription::Completion::Cancelled
    ));
}

#[test]
fn stop_setup_panic_sends_one_error_and_never_decodes_or_finishes_again() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (worker, capture, control) = setup(Some(16_000), None, None, false);
    capture.lock().unwrap().push(&audio());
    worker.request_preparation();
    wait_for(&control, 1);
    control.0.lock().unwrap().panic_on_refresh = true;
    let receiver = worker.finish(audio(), 55_000).unwrap();
    match receiver.recv_timeout(Duration::from_secs(5)).unwrap() {
        background_transcription::Completion::Finished { text, .. } => {
            assert_eq!(text.unwrap_err(), "transcription setup failed unexpectedly")
        }
        _ => panic!("missing setup error completion"),
    }
    assert_eq!(control.0.lock().unwrap().calls, 1);
    assert!(receiver.recv_timeout(Duration::from_millis(10)).is_err());
}

#[test]
fn stop_then_discard_preserves_final_cleanup_callback() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (worker, capture, control) = setup(Some(16_000), None, None, true);
    capture.lock().unwrap().push(&audio());
    worker.request_preparation();
    wait_for(&control, 1);
    let completion = worker.finish(audio(), 55_000).unwrap();
    assert!(worker.cancel().is_none());
    release(&control);
    assert!(matches!(
        completion.recv_timeout(Duration::from_secs(5)).unwrap(),
        background_transcription::Completion::Finished { .. }
    ));
}

#[test]
fn short_audio_and_whisper_never_decode_during_capture() {
    let _serial = TEST_LOCK.lock().unwrap();
    for limit in [None, Some(60 * 16_000)] {
        let (worker, capture, control) = setup(limit, None, None, false);
        capture.lock().unwrap().push(&audio());
        for _ in 0..100 {
            worker.request_preparation();
        }
        let (_, prepared) = finish(&worker, &capture);
        assert_eq!(prepared, 0);
        assert_eq!(control.0.lock().unwrap().calls, 1);
    }
}

#[test]
fn final_padding_cannot_create_an_extra_window_below_raw_audio_limit() {
    let _serial = TEST_LOCK.lock().unwrap();
    let limit = 59 * 16_000 + 8_000;
    let (worker, capture, control) = setup(Some(limit), None, None, false);
    // 59.2s fits the raw59.5s budget; adding500ms before planning used to split it.
    capture.lock().unwrap().push(&vec![0.25; 59 * 16_000 + 3_200]);
    let (_, prepared) = finish(&worker, &capture);
    assert_eq!(prepared, 0);
    let state = control.0.lock().unwrap();
    assert_eq!(state.calls, 1);
    assert_eq!(state.decoded_lengths, vec![59 * 16_000 + 3_200 + 8_000]);
}

#[test]
fn capture_lock_contention_does_not_block_the_monitor() {
    let _serial = TEST_LOCK.lock().unwrap();
    let (worker, capture, _) = setup(Some(16_000), None, None, false);
    let held = capture.lock().unwrap();
    worker.request_preparation();
    drop(held);
    capture.lock().unwrap().push(&audio());
    let (_, prepared) = finish(&worker, &capture);
    assert_eq!(prepared, 0);
}

#[test]
fn missing_optional_pipeline_method_clears_jni_exception() {
    let before = CLEARED.load(Ordering::SeqCst);
    background_transcription::notify_pipeline(
        &mut JNIEnv,
        &objects::JObject,
        &background_transcription::PipelineMetrics {
            session_id: 42,
            ..Default::default()
        },
    );
    assert!(CLEARED.load(Ordering::SeqCst) > before);
}
