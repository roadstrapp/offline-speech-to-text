//! A keyboard preview consumes a bounded early prefix of incremental microphone
//! PCM, then releases its native session so final transcription is never delayed.
//! The capture buffer and final transcription pipeline keep ownership of all audio.
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use jni::objects::{GlobalRef, JValue};
use transcribe_cpp::{CancelToken, Model, RunOptions, SessionOptions, StreamOptions};

use crate::background_chunking::CaptureBuffer;
use crate::engine::INFERENCE_GATE;

const SAMPLE_RATE: usize = 16_000;
const FEED_SAMPLES: usize = SAMPLE_RATE / 5;
const LEAD_IN_SAMPLES: usize = SAMPLE_RATE / 4;
const MAX_LAG_SAMPLES: usize = 2 * SAMPLE_RATE;
/// Measured Pixel 6a prefix budget (3.12 s after speech onset): emits one
/// early preview when at least three words are ready, then drops the native
/// session and lease immediately before Stop.
const MAX_PREVIEW_SAMPLES: usize = 49_920;
const MIN_PREVIEW_WORDS: usize = 3;
const POLL_INTERVAL: Duration = Duration::from_millis(40);
const MAX_DURATION: Duration = Duration::from_secs(30);

pub(crate) struct ModelConfig {
    pub(crate) model: Model,
    pub(crate) threads: i32,
    pub(crate) options: RunOptions,
}

#[derive(Default)]
pub(crate) struct Preview {
    pub(crate) cancel: CancelToken,
    first_speech_end: AtomicUsize,
}

fn normalized_preview(raw: &str) -> Option<String> {
    let words: Vec<&str> = raw.split_whitespace().collect();
    if words.len() < MIN_PREVIEW_WORDS {
        None
    } else {
        Some(words.join(" "))
    }
}

impl Preview {
    pub(crate) fn note_speech(&self, sample_end: u64) {
        if self.first_speech_end.load(Ordering::Relaxed) == 0 {
            self.first_speech_end
                .store(sample_end as usize, Ordering::Relaxed);
        }
    }

    pub(crate) fn launch(
        self: Arc<Self>,
        id: i64,
        capture: Arc<Mutex<CaptureBuffer>>,
        jvm: Arc<jni::JavaVM>,
        target: GlobalRef,
        model: ModelConfig,
    ) {
        // A preview is optional even if the device cannot start another worker.
        let _ = thread::Builder::new()
            .name("ime-preview".into())
            .spawn(move || {
                let Ok(mut env) = jvm.attach_current_thread() else {
                    return;
                };
                let mut jni_failed = false;
                let mut publish = |revision: i32, text: &str| {
                    if jni_failed {
                        return;
                    }
                    let result = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
                        let text = env.new_string(text)?;
                        env.call_method(
                            target.as_obj(),
                            "onPreviewText",
                            "(JILjava/lang/String;)V",
                            &[JValue::Long(id), JValue::Int(revision), (&text).into()],
                        )?;
                        Ok(())
                    });
                    if result.is_err() || env.exception_check().unwrap_or(true) {
                        let _ = env.exception_clear();
                        jni_failed = true;
                        self.cancel.cancel();
                    }
                };
                let published = self.run(&capture, model, &mut publish);
                // Keep a completed bounded preview visible until the user stops,
                // cancels, pauses, or leaves the field; clear only on cancellation
                // or when no preview was emitted, and never re-enter JNI after a failure.
                if !published || self.cancel.is_cancelled() {
                    publish(i32::MAX, "");
                }
            });
    }

    /// Streams at most `MAX_PREVIEW_SAMPLES` from speech onset and publishes one
    /// readable preview (`>= MIN_PREVIEW_WORDS`). Returns `true` if a preview
    /// was published before cancellation.
    pub(super) fn run(
        &self,
        capture: &Mutex<CaptureBuffer>,
        ModelConfig {
            model,
            threads,
            options,
        }: ModelConfig,
        mut publish: impl FnMut(i32, &str),
    ) -> bool {
        let deadline = Instant::now() + MAX_DURATION;
        let speech_start = loop {
            if self.cancel.is_cancelled() || Instant::now() >= deadline {
                return false;
            }
            let speech_end = self.first_speech_end.load(Ordering::Relaxed);
            if speech_end != 0 {
                break speech_end.saturating_sub(LEAD_IN_SAMPLES);
            }
            thread::sleep(POLL_INTERVAL);
        };
        let preview_limit = speech_start.saturating_add(MAX_PREVIEW_SAMPLES);
        let cancel = self.cancel.clone();
        let Some(_permit) = INFERENCE_GATE.try_preview(move || cancel.cancel()) else {
            return false;
        };
        if self.cancel.is_cancelled() {
            return false;
        }
        // Only a session is additional. The model weights are shared with the
        // final engine. Drop this stream and its native lease before the gate.
        let Ok(mut session) = model.session_with(&SessionOptions {
            n_threads: threads,
            ..Default::default()
        }) else {
            return false;
        };
        session.set_cancel_token(&self.cancel);
        let Ok(mut stream) = session.stream(&options, &StreamOptions::default()) else {
            return false;
        };
        let mut next = speech_start;
        let mut chunk = [0.0; FEED_SAMPLES];
        while !self.cancel.is_cancelled()
            && Instant::now() < deadline
            && next.saturating_add(chunk.len()) <= preview_limit
        {
            let have_chunk = {
                let capture = capture.lock().unwrap_or_else(|p| p.into_inner());
                if (capture.total_samples() as usize).saturating_sub(next) > MAX_LAG_SAMPLES {
                    return false;
                }
                capture.copy_samples(next, &mut chunk)
            };
            if !have_chunk {
                thread::sleep(POLL_INTERVAL);
                continue;
            }
            if self.cancel.is_cancelled() {
                return false;
            }
            let Ok(update) = stream.feed(&chunk) else {
                return false;
            };
            next += chunk.len();
            if (update.committed_changed || update.tentative_changed) && !self.cancel.is_cancelled()
            {
                if let Some(display) = normalized_preview(&stream.text().display()) {
                    publish(update.revision, &display);
                    return true;
                }
            }
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::{normalized_preview, MAX_PREVIEW_SAMPLES, MIN_PREVIEW_WORDS};

    #[test]
    fn bounded_preview_requires_three_words_and_collapses_whitespace() {
        assert_eq!(MIN_PREVIEW_WORDS, 3);
        assert_eq!(MAX_PREVIEW_SAMPLES, 49_920);
        assert_eq!(normalized_preview(""), None);
        assert_eq!(normalized_preview("   "), None);
        assert_eq!(normalized_preview("We found"), None);
        assert_eq!(
            normalized_preview("  We   found\tit "),
            Some("We found it".to_string())
        );
    }
}
