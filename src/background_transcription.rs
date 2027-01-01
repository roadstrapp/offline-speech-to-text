//! Lossless decoding for complete dictation, with identical long-window work
//! moved into capture time where the window is already immutable.
//!
//! Capture and inference deliberately stay separate: the real-time audio
//! callback only appends samples. One process-private worker receives the
//! complete utterance at stop and performs one engine job. Independent
//! pause-sized runs are intentionally forbidden because they lose linguistic
//! context and can insert false punctuation between parts of one sentence;
//! only the engine may apply bounded, overlapping long-input windows.

use std::ops::ControlFlow;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Instant;

use crossbeam_channel::{Receiver, Sender};
use jni::objects::GlobalRef;

use crate::background_chunking::CaptureBuffer;
use crate::engine;

const SAMPLE_RATE: u64 = 16_000;

enum Command {
    Prepare,
    Finish(Vec<f32>, u64, Instant),
    Cancel,
}

pub(crate) enum Completion {
    Finished {
        text: Result<String, String>,
        audio_ms: u64,
        compute_ms: u64,
        pipeline: PipelineMetrics,
    },
    Cancelled,
}

#[derive(Default)]
pub(crate) struct PipelineMetrics {
    pub session_id: i64,
    pub prepare_ms: u64,
    pub decode_ms: u64,
    pub postprocess_ms: u64,
    pub stop_wait_ms: u64,
    pub prepared_windows: usize,
    pub planned_windows: usize,
    pub raw_window_limit_ms: u64,
    pub model_family: i32,
    pub model_warm: i32,
}

/// Fixed numeric metadata only. Older callback targets may omit this optional
/// method; clearing that lookup exception preserves normal result delivery.
pub(crate) fn notify_pipeline(
    env: &mut jni::JNIEnv,
    target: &jni::objects::JObject,
    metrics: &PipelineMetrics,
) {
    if metrics.session_id == 0 {
        return;
    }
    if env
        .call_method(
            target,
            "onPipelineMetrics",
            "(JJJJJIII)V",
            &[
                jni::objects::JValue::Long(metrics.session_id),
                jni::objects::JValue::Long(metrics.prepare_ms as i64),
                jni::objects::JValue::Long(metrics.decode_ms as i64),
                jni::objects::JValue::Long(metrics.postprocess_ms as i64),
                jni::objects::JValue::Long(metrics.stop_wait_ms as i64),
                jni::objects::JValue::Int(metrics.prepared_windows as i32),
                jni::objects::JValue::Int(metrics.model_family),
                jni::objects::JValue::Int(metrics.model_warm),
            ],
        )
        .is_err()
    {
        let _ = env.exception_clear();
    }
    // Separate optional callback preserves compatibility with older Java targets.
    if env.call_method(target, "onWindowPlan", "(JJI)V", &[
        jni::objects::JValue::Long(metrics.session_id),
        jni::objects::JValue::Long(metrics.raw_window_limit_ms as i64),
        jni::objects::JValue::Int(metrics.planned_windows as i32),
    ]).is_err() {
        let _ = env.exception_clear();
    }
}

pub(crate) struct BackgroundTranscriber {
    commands: Sender<Command>,
    completion: Receiver<Completion>,
    cancelled: Arc<AtomicBool>,
    terminal_sent: Arc<AtomicBool>,
    preparation_requested: Arc<AtomicBool>,
    capture: Option<(Arc<Mutex<CaptureBuffer>>, CapturePreparation)>,
    engine: Arc<OnceLock<Weak<Mutex<engine::Engine>>>>,
    window_limit: Mutex<Option<Option<usize>>>,
    next_sample: Arc<AtomicUsize>,
}

#[derive(Clone, Copy)]
pub(crate) enum CapturePreparation {
    BoundedModels,
    TinyAsr,
}

impl BackgroundTranscriber {
    #[cfg(test)]
    pub(crate) fn start(jvm: Arc<jni::JavaVM>, target: GlobalRef) -> Self {
        Self::start_with_capture(jvm, target, None)
    }

    pub(crate) fn start_recognition_request(
        jvm: Arc<jni::JavaVM>,
        target: GlobalRef,
        request: engine::RecognitionRequest,
    ) -> Self {
        Self::spawn(jvm, target, None, request)
    }

    pub(crate) fn start_with_capture(
        jvm: Arc<jni::JavaVM>,
        target: GlobalRef,
        capture: Option<(Arc<Mutex<CaptureBuffer>>, CapturePreparation)>,
    ) -> Self {
        Self::spawn(jvm, target, capture, engine::RecognitionRequest::default())
    }

    fn spawn(
        jvm: Arc<jni::JavaVM>,
        target: GlobalRef,
        capture: Option<(Arc<Mutex<CaptureBuffer>>, CapturePreparation)>,
        request: engine::RecognitionRequest,
    ) -> Self {
        let (command_tx, command_rx) = crossbeam_channel::unbounded();
        let (completion_tx, completion_rx) = crossbeam_channel::bounded(1);
        let cancelled = Arc::new(AtomicBool::new(false));
        let worker_cancelled = cancelled.clone();
        let terminal_sent = Arc::new(AtomicBool::new(false));
        let preparation_requested = Arc::new(AtomicBool::new(false));
        let worker_terminal = terminal_sent.clone();
        let worker_requested = preparation_requested.clone();
        let worker_capture = capture.as_ref().map(|(buffer, _)| buffer.clone());
        let next_sample = Arc::new(AtomicUsize::new(0));
        let worker_next = next_sample.clone();
        // Pin a warm engine before capture starts. A download can commit while
        // we wait for the first window or even before the worker gets scheduled.
        let (pinned, session_id) = jvm
            .attach_current_thread()
            .ok()
            .map(|mut env| {
                let pinned = engine::pin_current_engine(&mut env, target.as_obj()).ok();
                let session_id = match env.call_method(target.as_obj(), "getTroubleshootingSessionId", "()J", &[]) {
                    Ok(value) => value.j().ok(),
                    Err(_) => {
                        let _ = env.exception_clear();
                        None
                    }
                };
                (pinned, session_id.unwrap_or(0))
            })
            .unwrap_or_default();
        let engine = Arc::new(OnceLock::new());
        if let Some(eng) = &pinned {
            let _ = engine.set(Arc::downgrade(eng));
        }
        let worker_engine = engine.clone();
        std::thread::spawn(move || {
            worker_loop(
                command_rx,
                completion_tx,
                worker_cancelled,
                jvm,
                target,
                worker_capture,
                worker_terminal,
                worker_requested,
                worker_next,
                session_id,
                request,
                pinned,
                worker_engine,
            )
        });
        Self {
            commands: command_tx,
            completion: completion_rx,
            cancelled,
            terminal_sent,
            preparation_requested,
            capture,
            engine,
            window_limit: Mutex::new(None),
            next_sample,
        }
    }

    /// The existing capture monitor nudges us; no extra timer/wake lock and no
    /// audio work in the real-time callback. Coalesce to one queued nudge.
    pub(crate) fn request_preparation(&self) {
        let Some((capture, policy)) = &self.capture else {
            return;
        };
        let Ok(mut cached) = self.window_limit.try_lock() else {
            return;
        };
        if cached.is_none() {
            let Some(eng) = self.engine.get().and_then(Weak::upgrade) else {
                return;
            };
            let Ok(guard) = eng.try_lock() else {
                return;
            };
            *cached = Some(match policy {
                CapturePreparation::BoundedModels => guard.background_window_limit(),
                CapturePreparation::TinyAsr => guard.tiny_asr_background_window_limit(),
            });
        }
        let Some(limit) = cached.flatten() else {
            return;
        };
        let Ok(buffer) = capture.try_lock() else {
            return;
        };
        if buffer.total_samples()
            <= self
                .next_sample
                .load(Ordering::SeqCst)
                .saturating_add(limit) as u64
        {
            return;
        }
        drop(buffer);
        drop(cached);
        if !self.terminal_sent.load(Ordering::SeqCst)
            && !self.preparation_requested.swap(true, Ordering::SeqCst)
        {
            let _ = self.commands.send(Command::Prepare);
        }
    }

    pub(crate) fn finish(
        &self,
        tail: Vec<f32>,
        total_samples: u64,
    ) -> Option<Receiver<Completion>> {
        if self
            .terminal_sent
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return None;
        }
        if let Err(error) = self
            .commands
            .send(Command::Finish(tail, total_samples, Instant::now()))
        {
            log::error!(
                "background transcription worker ended before finish: {}",
                error
            );
        }
        Some(self.completion.clone())
    }

    pub(crate) fn cancel(&self) -> Option<Receiver<Completion>> {
        if self
            .terminal_sent
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return None;
        }
        // Preserve the established Stop-then-discard contract: after Finish,
        // Java consumes the final callback solely to clear its discarded UI.
        // Before Finish this fences preparation, including an in-flight run.
        self.cancelled.store(true, Ordering::SeqCst);
        let _ = self.commands.send(Command::Cancel);
        Some(self.completion.clone())
    }
}

fn worker_loop(
    commands: Receiver<Command>,
    completion: Sender<Completion>,
    cancelled: Arc<AtomicBool>,
    jvm: Arc<jni::JavaVM>,
    target: GlobalRef,
    capture: Option<Arc<Mutex<CaptureBuffer>>>,
    terminal: Arc<AtomicBool>,
    requested: Arc<AtomicBool>,
    prepared_through: Arc<AtomicUsize>,
    session_id: i64,
    request: engine::RecognitionRequest,
    pinned: Option<CaptureEngine>,
    capture_engine: Arc<OnceLock<Weak<Mutex<engine::Engine>>>>,
) {
    let pinned = pinned.or_else(|| {
        if cancelled.load(Ordering::SeqCst) {
            return None;
        }
        let eng = engine::load_current_engine_silently_from_thread(&jvm, &target).ok()?;
        let _ = capture_engine.set(Arc::downgrade(&eng));
        Some(eng)
    });
    if cancelled.load(Ordering::SeqCst) {
        let _ = completion.send(Completion::Cancelled);
        return;
    }
    let admission = match &pinned {
        Some(eng) if request.language.is_some() || request.model_identity.is_some() => eng.lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .validate_recognition_request(&request),
        _ => Ok(()),
    };
    let mut state = WorkerState {
        request,
        prepared: None,
        next_sample: 0,
        compute_ms: 0,
        preparation_failed: false,
        pipeline: PipelineMetrics {
            session_id,
            ..PipelineMetrics::default()
        },
    };
    loop {
        let command = match commands.recv() {
            Err(_) => break,
            Ok(Command::Prepare) => {
                requested.store(false, Ordering::SeqCst);
                if cancelled.load(Ordering::SeqCst) {
                    break;
                }
                if terminal.load(Ordering::SeqCst) || state.preparation_failed || admission.is_err() {
                    continue;
                }
                let (Some(capture), Some(eng)) = (&capture, &pinned) else {
                    continue;
                };
                if state
                    .prepare_next_window(eng, capture, &cancelled, &prepared_through)
                    .is_break()
                {
                    break;
                }
                continue;
            }
            Ok(command) => command,
        };
        if cancelled.load(Ordering::SeqCst) || matches!(command, Command::Cancel) {
            let _ = completion.send(Completion::Cancelled);
            return;
        }

        let (audio, total_samples, stop_started) = match command {
            Command::Finish(audio, total_samples, started) => (audio, total_samples, started),
            Command::Cancel => unreachable!(),
            Command::Prepare => unreachable!(),
        };
        let WorkerState {
            prepared,
            mut compute_ms,
            mut pipeline,
            request,
            ..
        } = state;

        if audio.is_empty() {
            let _ = completion.send(Completion::Finished {
                text: Err("no audio was captured".to_string()),
                audio_ms: 0,
                compute_ms: 0,
                pipeline,
            });
            return;
        }

        let created_during_capture = prepared.is_some();
        let result = admission.and_then(|()| match prepared {
            Some(job) => Ok(job),
            None => {
                let started = Instant::now();
                pipeline.model_warm = i32::from(pinned.is_some());
                let result = prepare_job(pinned.as_ref(), &jvm, &target, &request);
                pipeline.prepare_ms += started.elapsed().as_millis() as u64;
                result
            }
        })
            .and_then(|(eng, mut job)| {
                let started = Instant::now();
                let setup = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    let guard = eng.lock().unwrap_or_else(|p| p.into_inner());
                    pipeline.model_family = guard.diagnostic_family();
                    if created_during_capture {
                        guard.refresh_final_terms(&mut job);
                    }
                    if pipeline.session_id != 0 {
                        if let Some(limit) = guard.background_window_limit() {
                            pipeline.raw_window_limit_ms = limit as u64 * 1000 / SAMPLE_RATE;
                            pipeline.planned_windows = crate::long_audio::windows(&audio, limit).len();
                        } else {
                            // App-level plan only: Whisper may window internally.
                            pipeline.planned_windows = usize::from(!audio.is_empty());
                        }
                    }
                }))
                .map_err(|_| "transcription setup failed unexpectedly".to_string());
                pipeline.prepare_ms += started.elapsed().as_millis() as u64;
                setup?;
                pipeline.prepared_windows = engine::Engine::prepared_window_count(&job);
                let started = Instant::now();
                let result = transcribe_complete(&eng, &mut job, &audio);
                compute_ms = compute_ms.saturating_add(started.elapsed().as_millis() as u64);
                pipeline.decode_ms = compute_ms;
                result.map(|()| {
                    let started = Instant::now();
                    let text = job.finish();
                    pipeline.postprocess_ms = started.elapsed().as_millis() as u64;
                    text
                })
            });

        if cancelled.load(Ordering::SeqCst) {
            let _ = completion.send(Completion::Cancelled);
            return;
        }

        let _ = completion.send(Completion::Finished {
            text: result,
            audio_ms: total_samples.saturating_mul(1000) / SAMPLE_RATE,
            compute_ms: compute_ms.saturating_add(pipeline.postprocess_ms),
            pipeline: {
                pipeline.stop_wait_ms = stop_started.elapsed().as_millis() as u64;
                pipeline
            },
        });
        return;
    }

    let _ = completion.send(Completion::Cancelled);
}

pub(crate) type CaptureEngine = Arc<Mutex<engine::Engine>>;
type PreparedJob = (CaptureEngine, engine::TranscriptionJob);

/// Capture-time preparation state, owned by the single worker thread.
struct WorkerState {
    request: engine::RecognitionRequest,
    prepared: Option<PreparedJob>,
    next_sample: usize,
    compute_ms: u64,
    preparation_failed: bool,
    pipeline: PipelineMetrics,
}

impl WorkerState {
    /// Decodes the next complete long window while recording continues.
    /// Any miss (busy lock, short buffer, no limit) simply waits for the next
    /// nudge; Break means the recording was cancelled.
    fn prepare_next_window(
        &mut self,
        eng: &CaptureEngine,
        capture: &Mutex<CaptureBuffer>,
        cancelled: &AtomicBool,
        prepared_through: &AtomicUsize,
    ) -> ControlFlow<()> {
        let Some(limit) = eng
            .try_lock()
            .ok()
            .and_then(|guard| guard.background_window_limit())
        else {
            return ControlFlow::Continue(());
        };
        let next_sample = self.next_sample;
        let window = capture
            .try_lock()
            .ok()
            .and_then(|buffer| buffer.window_snapshot(next_sample, limit))
            .and_then(|mut audio| {
                let window = crate::long_audio::complete_window(&audio, 0, limit)?;
                let next = next_sample
                    + window
                        .end
                        .saturating_sub(crate::long_audio::overlap_samples(limit));
                audio.truncate(window.end);
                Some((audio, next))
            });
        let Some((audio, next)) = window else {
            return ControlFlow::Continue(());
        };
        if cancelled.load(Ordering::SeqCst) {
            return ControlFlow::Break(());
        }
        let Some(_permit) = engine::INFERENCE_GATE.try_background() else {
            return ControlFlow::Continue(());
        };
        if self.prepared.is_none() {
            let started = Instant::now();
            // Bind limit, settings and decoder to this exact engine.
            let pipeline = &mut self.pipeline;
            let request = &self.request;
            let job = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                let guard = eng.lock().unwrap_or_else(|p| p.into_inner());
                pipeline.model_family = guard.diagnostic_family();
                pipeline.model_warm = 1;
                guard.begin_request_transcription(request)
            }));
            self.pipeline.prepare_ms += started.elapsed().as_millis() as u64;
            match job {
                Ok(Ok(job)) => self.prepared = Some((eng.clone(), job)),
                Ok(Err(_)) | Err(_) => {
                    self.fail_preparation(prepared_through);
                    return ControlFlow::Continue(());
                }
            }
        }
        let (eng, job) = self.prepared.as_mut().expect("prepared above");
        let started = Instant::now();
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            eng.lock()
                .unwrap_or_else(|p| p.into_inner())
                .prepare_complete_window(job, audio)
        }));
        self.compute_ms = self
            .compute_ms
            .saturating_add(started.elapsed().as_millis() as u64);
        match result {
            Ok(Ok(())) => {
                self.next_sample = next;
                prepared_through.store(next, Ordering::SeqCst);
            }
            Ok(Err(_)) => self.fail_preparation(prepared_through),
            Err(_) => {
                self.fail_preparation(prepared_through);
                // A native panic may have mutated any part of the job. Discard
                // the entire cache; retained audio is decoded from scratch at
                // Stop, including every earlier word.
                self.prepared = None;
            }
        }
        ControlFlow::Continue(())
    }

    /// Stops further capture-time work; Stop decodes whatever is retained.
    fn fail_preparation(&mut self, prepared_through: &AtomicUsize) {
        self.preparation_failed = true;
        prepared_through.store(usize::MAX, Ordering::SeqCst);
    }
}

fn prepare_job(
    pinned: Option<&CaptureEngine>,
    jvm: &Arc<jni::JavaVM>,
    target: &GlobalRef,
    request: &engine::RecognitionRequest,
) -> Result<PreparedJob, String> {
    let eng = match pinned {
        Some(eng) => eng.clone(),
        None => engine::load_current_engine_silently_from_thread(jvm, target)?,
    };
    let job = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        eng.lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .begin_request_transcription(request)
    }))
    .map_err(|_| "transcription setup failed unexpectedly".to_string())??;
    Ok((eng, job))
}

fn transcribe_complete(
    engine: &Mutex<engine::Engine>,
    job: &mut engine::TranscriptionJob,
    audio: &[f32],
) -> Result<(), String> {
    let _permit = engine::INFERENCE_GATE.acquire(true);
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        engine
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .transcribe_into(job, audio, true)
    }))
    .unwrap_or_else(|_| Err("transcription failed unexpectedly, please try again".to_string()))
}
