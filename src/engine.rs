//! Loads and serves the speech-to-text engine: transcribe.cpp for GGUF models,
//! TinyASR for its language packs.
//!
//! The engine is a process-wide singleton behind `Arc<Mutex<..>>`: a
//! transcribe.cpp session may only be used by one thread at a time, which the
//! mutex guarantees. Model selection is read from marker files in filesDir
//! (written by `ModelsActivity`): an imported GGUF if one is selected, the
//! bundled model otherwise — with the bundled model as fallback if the
//! imported one fails to load.

use once_cell::sync::Lazy;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};

use jni::objects::{GlobalRef, JObject};
use jni::JNIEnv;

use crate::assets;

const GRANITE_FAMILY: i32 = 6;
const TINYASR_FAMILY: i32 = 8;

/// File in filesDir naming the imported GGUF (a file under `models/`) to use
/// instead of the bundled model. Absent or empty = bundled model.
const ACTIVE_MODEL_FILE: &str = "active_model";
/// File in filesDir with an optional language hint — a locale like `en-US`
/// or `auto`. Absent or empty = let the model autodetect.
const MODEL_LANGUAGE_FILE: &str = "model_language";
/// File in filesDir listing the languages the user speaks (`en,de`). With two or more and the
/// language-ID model installed, each recognition run detects among exactly those languages and
/// uses the winner as its hint. Otherwise only `model_language` applies.
const MODEL_LANGUAGES_FILE: &str = "model_languages";
/// Where the downloaded language-ID model lives, relative to filesDir. Kept out of `models/`
/// so it can never be selected as the speech model.
pub(crate) const LANGUAGE_ID_MODEL_PATH: &str = "aux-models/lang-id-voxlingua107-ecapa-Q8_0.gguf";
/// TinyASR's compact language-ID model (`tinylid.bin.gz`), stored alongside the GGUF detector.
pub(crate) const TINY_LID_MODEL_PATH: &str = "aux-models/tinylid.bin.gz";
/// Marker file in filesDir: when present, models that support translation
/// (e.g. Whisper) translate speech to English instead of transcribing it.
/// Ignored by models without translation support.
const MODEL_TRANSLATE_FILE: &str = "model_translate";
/// Optional file in filesDir with the CPU thread count for inference.
/// Absent/invalid/0 = default (all cores).
const MODEL_THREADS_FILE: &str = "model_threads";
/// Written by Settings while "Keep filler words" is on. Read for each transcription.
const EXACT_WORDS_FILE: &str = "exact_words";
pub(crate) static INFERENCE_GATE: Lazy<crate::inference_gate::Gate> =
    Lazy::new(crate::inference_gate::Gate::default);
static NEXT_ENGINE_GENERATION: AtomicU64 = AtomicU64::new(1);
static ACTIVE_THREADS: AtomicI32 = AtomicI32::new(0);

/// Settings captured once for a complete user transcription.
#[derive(Clone)]
pub(crate) struct TranscriptionJob {
    requested_language: Option<String>,
    format: crate::transcript_cleanup::Format,
    style: transcribe_cpp::TranscriptStyle,
    run_ext: Option<transcribe_cpp::RunExtension>,
    /// Phrase-boosting terms for models with the runtime's vocabulary feature
    /// (Parakeet); empty otherwise, which keeps decoding unchanged.
    vocabulary: Vec<String>,
    preferred_terms: Option<Vec<String>>,
    /// Words the caller of this one request sent (`EXTRA_BIASING_STRINGS`), already
    /// bounded. They live and die with the job: never stored, logged or returned.
    request_terms: Vec<String>,
    corrections: Option<Vec<crate::personal_corrections::Rule>>,
    text: String,
    output_language: crate::transcript_cleanup::OutputLanguage,
    /// Language continuity belongs to this TinyASR request and its ordered windows.
    tiny_asr_language: TinyAsrLanguageHistory,
    /// Private hypotheses for immutable existing long-input windows. Never
    /// delivered piecemeal or joined at a silence-only boundary.
    prepared_windows: usize,
    prepared_text: String,
    /// Byte offsets in the text assembled by `decode_window` where two
    /// windows were concatenated without an overlap alignment.
    window_joins: Vec<usize>,
    /// The same offsets in `text`.
    joins: Vec<usize>,
    /// Proposed Preferred words replacements in the corresponding raw text.
    window_edits: Vec<crate::granite_acoustic::Edit>,
    acoustic_edits: Vec<crate::granite_acoustic::Edit>,
}

/// Options admitted by the Android recognition service for a single request.
#[derive(Default)]
pub(crate) struct RecognitionRequest {
    pub(crate) terms: Vec<String>,
    pub(crate) language: Option<String>,
    pub(crate) model_identity: Option<String>,
}

impl TranscriptionJob {
    pub(crate) fn finish(self) -> String {
        crate::transcript_cleanup::finish_job(
            self.format,
            self.text,
            self.output_language,
            self.preferred_terms.as_deref(),
            self.corrections.as_deref(),
            &self.joins,
            &self.request_terms,
            &self.acoustic_edits,
        )
    }

    /// As `finish`, also capturing an opt-in bounded diagnostic trace for a
    /// caller-audio request. Output text is unchanged.
    pub(crate) fn finish_with_trace(self, model: String) -> (String, TranscriptDiagnosticTrace) {
        let output_language = self.output_language;
        let corrections = self.corrections.as_ref().map_or(0, Vec::len);
        let preferred = self.preferred_terms.as_ref().map_or(0, Vec::len);
        let request_terms = self.request_terms.len();
        let vocabulary = self.vocabulary.len();
        let (text, stages) = crate::transcript_cleanup::trace_request(
            self.format,
            self.text,
            output_language,
            self.preferred_terms.as_deref(),
            self.corrections.as_deref(),
            &self.joins,
            &self.request_terms,
            &self.acoustic_edits,
        );
        let trace = TranscriptDiagnosticTrace {
            model,
            output_language,
            corrections,
            preferred,
            request_terms,
            vocabulary,
            stages,
        };
        (text, trace)
    }
}

/// Opt-in diagnostic trace of one caller-audio transcription's cleanup pass.
/// Holds only the loaded model filename basename, output language, term counts,
/// and bounded stage text — never file paths, dictionary contents, prompts, or audio.
#[derive(Clone, PartialEq, Eq)]
pub(crate) struct TranscriptDiagnosticTrace {
    pub(crate) model: String,
    pub(crate) output_language: crate::transcript_cleanup::OutputLanguage,
    pub(crate) corrections: usize,
    pub(crate) preferred: usize,
    pub(crate) request_terms: usize,
    pub(crate) vocabulary: usize,
    pub(crate) stages: crate::transcript_cleanup::CleanupTrace,
}

fn model_filename_basename(path: &Path) -> String {
    path.file_name()
        .map(|name| name.to_string_lossy().into_owned())
        .filter(|name| !name.is_empty())
        .unwrap_or_else(|| "unknown".to_string())
}

#[cfg(test)]
mod transcript_diagnostic_tests {
    use super::*;

    #[test]
    fn model_filename_basename_strips_directory_path() {
        assert_eq!(
            model_filename_basename(Path::new(
                "/data/user/0/dev.notune.transcribe/files/models/ggml-small.en-q5_1.gguf"
            )),
            "ggml-small.en-q5_1.gguf"
        );
        assert_eq!(model_filename_basename(Path::new("bundled.gguf")), "bundled.gguf");
        assert_eq!(model_filename_basename(Path::new("")), "unknown");
        assert_eq!(model_filename_basename(Path::new("/")), "unknown");
        assert_eq!(model_filename_basename(Path::new("/files/models/..")), "unknown");
    }

    #[test]
    fn finish_file_job_with_trace_matches_untraced_and_records_counts() {
        let job = TranscriptionJob {
            format: Default::default(),
            style: Default::default(),
            run_ext: None,
            vocabulary: vec!["boosted".to_string()],
            preferred_terms: Some(vec!["OpenAI".to_string(), "GitHub".to_string()]),
            request_terms: vec![
                "Alpha".to_string(),
                "Beta".to_string(),
                "Gamma".to_string(),
            ],
            corrections: None,
            text: String::new(),
            requested_language: None,
            output_language: crate::transcript_cleanup::OutputLanguage::Other,
            tiny_asr_language: TinyAsrLanguageHistory::default(),
            prepared_windows: 0,
            prepared_text: String::new(),
            window_joins: Vec::new(),
            joins: Vec::new(),
            window_edits: Vec::new(),
            acoustic_edits: Vec::new(),
        };

        let initials = "m.d.k. p.r. v.p. n.";
        assert_eq!(Engine::finish_file_job(job.clone(), initials.into()), initials);
        let mut granite = job.clone();
        granite.format.granite = true;
        assert_eq!(Engine::finish_file_job(granite.clone(), initials.into()), "MDK PR VPN");
        let (formatted, diagnostic) = Engine::finish_file_job_with_trace(
            granite, initials.into(), "granite.gguf".into(),
        );
        assert_eq!(formatted, "MDK PR VPN");
        assert_eq!(diagnostic.stages.raw_before_cleanup, initials);
        assert_eq!(diagnostic.stages.result, formatted);

        let raw = "hello openai alpha".to_string();
        let untraced = Engine::finish_file_job(job.clone(), raw.clone());
        let (traced, trace) =
            Engine::finish_file_job_with_trace(job, raw.clone(), "ggml-base.gguf".to_string());

        assert_eq!(traced, untraced);
        assert_eq!(trace.model, "ggml-base.gguf");
        assert_eq!(trace.output_language, crate::transcript_cleanup::OutputLanguage::Other);
        assert_eq!(trace.corrections, 0);
        assert_eq!(trace.preferred, 2);
        assert_eq!(trace.request_terms, 3);
        assert_eq!(trace.vocabulary, 1);
        assert_eq!(trace.stages.raw_before_cleanup, raw);
        assert_eq!(trace.stages.result, traced);
    }
}

/// TinyLID does not score a piece with fewer than half a second of samples.
const TINY_LID_MIN_SAMPLES: usize = 8_000;
const TINY_ASR_SUSTAINED_PIECE_SAMPLES: usize = 4 * crate::long_audio::SAMPLE_RATE;
/// Two low scores can have a large ratio even when neither identifies speech.
const TINY_ASR_LANGUAGE_CONFIDENCE: f32 = 0.45;
/// How many times as likely another language must be than the previous one before it replaces it. On short
/// clips a detector often errs by a small margin, and most people keep speaking the same language. ECAPA
/// overstates its certainty, so it needs the wider margin.
const TINY_LID_SWITCH_RATIO: f32 = 5.0;
const ECAPA_SWITCH_RATIO: f32 = 15.0;

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum TinyAsrLanguageEvidence {
    #[default]
    Guess,
    Brief,
    Sustained,
}

#[derive(Clone, Default)]
struct TinyAsrLanguageHistory {
    label: Option<String>,
    evidence: TinyAsrLanguageEvidence,
}

impl TinyAsrLanguageHistory {
    fn observe(&mut self, allowed: &[String], likely: &[(String, f32)], ratio: f32, samples: usize) {
        use TinyAsrLanguageEvidence::{Brief, Guess, Sustained};
        let sustained = samples >= TINY_ASR_SUSTAINED_PIECE_SAMPLES;
        // A brief opening may identify the language of a short tail. A later
        // sustained piece still gets to correct that opening independently.
        let prior = match self.evidence {
            Sustained => self.label.as_deref(),
            Brief if !sustained => self.label.as_deref(),
            _ => None,
        };
        let Some(label) = spoken_label(allowed, prior, likely, ratio) else { return; };
        if likely.iter().any(|(code, probability)| code == label && *probability >= TINY_ASR_LANGUAGE_CONFIDENCE) {
            let keeps_sustained = self.evidence == Sustained && self.label.as_deref() == Some(label);
            self.label = Some(label.to_owned());
            self.evidence = if sustained || keeps_sustained { Sustained } else { Brief };
        } else if self.label.is_none() {
            self.label = Some(label.to_owned());
            self.evidence = Guess;
        }
    }
}

struct TinyAsrTranscript {
    text: String,
    output_language: crate::transcript_cleanup::OutputLanguage,
    history: TinyAsrLanguageHistory,
}

enum DetectorBackend {
    TranscribeCpp {
        session: transcribe_cpp::LangIdSession,
        min_samples: usize,
    },
    TinyLid(crate::tiny_asr::LidModel),
}

/// Picks the spoken language among the user's own languages, which plain automatic detection
/// cannot be told (closely related languages are easily mistaken for each other).
struct LanguageDetector {
    backend: DetectorBackend,
    /// Labels the active detector uses for the user's languages.
    allowed: Vec<String>,
    /// The language of the last clip long enough to tell; before that, the first selected one is used.
    previous: Option<String>,
}

impl LanguageDetector {
    fn open_transcribe_cpp(
        path: &Path, languages: &[String], threads: i32, exact: bool,
    ) -> Result<LanguageDetector, String> {
        let model = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            transcribe_cpp::Model::load_with(path, &model_load_options())
        }))
        .map_err(|_| "language model loader rejected this file".to_string())?
        .map_err(|e| e.to_string())?;
        let info = model.langid_info().map_err(|e| e.to_string())?;
        let allowed: Vec<String> = languages.iter()
            .map(|code| crate::language_selection::detector_label(code).to_string())
            .collect();
        if exact && !allowed.iter().all(|code| model.langid_label_index(code).is_some()) {
            return Err("The selected detector does not cover every chosen language".to_string());
        }
        let session = model
            .langid_session_with(&transcribe_cpp::LangIdSessionOptions { n_threads: threads })
            .map_err(|e| e.to_string())?;
        Ok(LanguageDetector {
            backend: DetectorBackend::TranscribeCpp {
                session,
                min_samples: (info.min_audio_ms.max(0) as usize).saturating_mul(16),
            },
            allowed,
            previous: None,
        })
    }

    fn open_tiny_lid(path: &Path, languages: &[String], threads: i32) -> Result<LanguageDetector, String> {
        let model = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            crate::tiny_asr::LidModel::open(path, threads)
        }))
        .map_err(|_| "language model loader rejected this file".to_string())??;
        let allowed: Vec<String> = languages
            .iter()
            .map(|code| crate::language_selection::recognition_code(code).to_string())
            .collect();
        if !model.supports_all(&allowed) {
            return Err("tinylid does not cover all chosen languages".to_string());
        }
        Ok(LanguageDetector { backend: DetectorBackend::TinyLid(model), allowed, previous: None })
    }

    /// The language of this clip among the user's own, as a recognition hint.
    fn detect(&mut self, samples: &[f32]) -> String {
        let likely = self.probabilities(without_added_silence(samples));
        if let Some(label) = spoken_label(&self.allowed, self.previous.as_deref(), &likely, self.switch_ratio()) {
            self.previous = Some(label.to_owned());
        }
        crate::language_selection::recognition_code(self.previous.as_deref().unwrap_or(&self.allowed[0])).to_owned()
    }

    fn switch_ratio(&self) -> f32 {
        match &self.backend {
            DetectorBackend::TranscribeCpp { .. } => ECAPA_SWITCH_RATIO,
            DetectorBackend::TinyLid(_) => TINY_LID_SWITCH_RATIO,
        }
    }

    fn probabilities(&mut self, samples: &[f32]) -> Vec<(String, f32)> {
        match &mut self.backend {
            DetectorBackend::TranscribeCpp { session, min_samples } if samples.len() >= *min_samples => {
                let options = transcribe_cpp::LangIdOptions { allowed: Some(self.allowed.clone()) };
                match session.run(samples, &options) {
                    Ok(result) => result.candidates.into_iter().map(|c| (c.code, c.p)).collect(),
                    Err(e) => {
                        log::warn!("language detection failed ({e}); keeping the previous language");
                        Vec::new()
                    }
                }
            }
            DetectorBackend::TinyLid(model) if samples.len() >= TINY_LID_MIN_SAMPLES => {
                model.probabilities(samples, &self.allowed)
            }
            _ => Vec::new(),
        }
    }

    fn routing_languages(&mut self, pieces: &[&[f32]], history: &mut TinyAsrLanguageHistory) -> Vec<String> {
        use crate::language_selection::recognition_code;
        let mut languages = Vec::with_capacity(pieces.len());
        for (index, piece) in pieces.iter().enumerate() {
            let samples = without_added_silence(piece);
            let likely = self.probabilities(samples);
            history.observe(&self.allowed, &likely, self.switch_ratio(), samples.len());
            if let Some(label) = history.label.as_deref() {
                let language = recognition_code(label);
                // Include any leading pieces too brief to identify on their own.
                languages.resize(index + 1, language.to_owned());
            }
        }
        languages.resize(pieces.len(), recognition_code(&self.allowed[0]).to_owned());
        languages
    }
}

/// Silence added for the recognizer would make a clip look long enough to tell its language.
fn without_added_silence(samples: &[f32]) -> &[f32] {
    &samples[..samples.iter().rposition(|&x| x != 0.0).map_or(0, |last| last + 1)]
}

/// The likeliest of `allowed`, or `previous` unless another is `ratio` times as likely.
/// `None` when `likely` names none of them.
fn spoken_label<'a>(
    allowed: &'a [String],
    previous: Option<&str>,
    likely: &[(String, f32)],
    ratio: f32,
) -> Option<&'a str> {
    let p = |label: &str| likely.iter().filter(|(l, _)| l == label).map(|&(_, p)| p).fold(0.0, f32::max);
    let best = allowed.iter().filter(|l| p(l) > 0.0).max_by(|a, b| p(a).total_cmp(&p(b)))?;
    let kept = allowed.iter().find(|l| Some(l.as_str()) == previous);
    Some(match kept {
        Some(kept) if p(best) <= ratio * p(kept) => kept,
        _ => best,
    })
}

const CANARY_FLASH_LANGUAGE_REQUIRED: &str = "Choose a supported language for Canary 180M Flash in Speech models.";

/// A download or import can replace a GGUF under the same name. Require a
/// stable file identity across the original load and the new open.
struct ModelSource {
    path: PathBuf,
    identity: Option<crate::granite_acoustic::Identity>,
}

impl ModelSource {
    fn after_load(path: &Path, file: Option<&crate::granite_acoustic::ModelFile>) -> Self {
        Self {
            path: path.to_path_buf(),
            identity: file.filter(|f| f.identity.matches(path)).map(|f| f.identity.clone()),
        }
    }

    fn accepts_identity(&self, expected: Option<&str>) -> bool {
        self.identity.as_ref().is_some_and(|identity| Some(identity.request_key().as_str()) == expected)
    }

    fn matches(&self, path: &Path, file: Option<&crate::granite_acoustic::ModelFile>) -> bool {
        file.is_some_and(|file| self.matches_identity(path, &file.identity))
    }

    fn matches_identity(&self, path: &Path, identity: &crate::granite_acoustic::Identity) -> bool {
        self.path == path && self.identity.as_ref() == Some(identity) && identity.matches(path)
    }
}

/// Only immutable weights can survive a settings change. A new session, language
/// detector, decoder settings and acoustic spotter are built on every reload.
struct SpeechModel {
    source: ModelSource,
    weights: Weights,
}

enum Weights {
    TranscribeCpp(transcribe_cpp::Model),
    TinyAsr(crate::tiny_asr::Model),
}

fn reuse_or_load<T, E>(
    previous: Option<T>,
    compatible: impl FnOnce(&T) -> bool,
    load: impl FnOnce() -> Result<T, E>,
) -> Result<T, E> {
    // Filtering consumes mismatched weights before the new loader runs.
    match previous.filter(compatible) {
        Some(weights) => Ok(weights),
        None => load(),
    }
}

impl SpeechModel {
    fn open(
        path: &Path,
        file: Option<&crate::granite_acoustic::ModelFile>,
        previous: Option<Self>,
    ) -> Result<Self, String> {
        reuse_or_load(previous, |old| old.source.matches(path, file), || {
            let weights = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                if crate::tiny_asr::is_pack(path) {
                    crate::tiny_asr::Model::open(path).map(Weights::TinyAsr)
                } else {
                    transcribe_cpp::Model::load_with(path, &model_load_options())
                        .map(Weights::TranscribeCpp)
                        .map_err(|e| e.to_string())
                }
            }))
            .map_err(|_| "model loader rejected this file".to_string())??;
            Ok(Self { source: ModelSource::after_load(path, file), weights })
        })
    }
}

/// A loaded speech model plus the options applied to every run.
pub struct Engine {
    speech_model: SpeechModel,
    generation: u64,
    selection_revision: u64,
    threads: i32,
    diagnostic_family: i32,
    /// `None` for TinyASR, which runs straight from its weights.
    session: Option<transcribe_cpp::Session>,
    /// Companion TinyASR packs loaded alongside the active pack for multi-language lists.
    pack_companions: Vec<crate::tiny_asr::Model>,
    /// Maps each routed recognition language code -> pack index (`0` = active, `1..` = companion).
    pack_routes: Vec<(String, usize)>,
    language: Option<String>,
    requires_language: bool,
    /// Present when the user speaks several languages and the language-ID model is installed.
    detector: Option<LanguageDetector>,
    task: transcribe_cpp::Task,
    target_language: Option<String>,
    english_only_model: bool,
    translates_to_english: bool,
    /// Family-specific decode options attached to every run; `None` for
    /// models that don't take the whisper run extension.
    run_ext: Option<transcribe_cpp::RunExtension>,
    supports_initial_prompt: bool,
    /// Whether the model can leave out fillers, repeats and false starts itself.
    supports_transcript_style: bool,
    /// Word times cost Cohere 2 two extra output heads and an alignment; no feature uses them.
    timestamps: transcribe_cpp::TimestampKind,
    /// Whether runs take preferred words as phrase-boosting terms.
    supports_vocabulary: bool,
    /// Granite speech-LLM family (`granite_speech`) puts keywords in its LLM prompt.
    is_granite_llm: bool,
    /// Granite Speech 5 writes `<|nospeech|>` into its text for silence.
    writes_control_markers: bool,
    /// Cohere Transcribe 2.0 Nano: listed terms are checked by its own decoder.
    checks_terms_in_decoder: bool,
    acoustic: crate::granite_acoustic::Spotter,
    /// The keyword-biased decode of this model drops sentence punctuation, so it is paired
    /// with a plain decode that supplies it.
    punctuates_keyword_runs_separately: bool,
    custom_terms_path: PathBuf,
    files_dir: PathBuf,
    /// `None` means the runtime preserves long-input context itself (Whisper).
    /// Other offline families use overlapping bounded windows so attention
    /// memory cannot grow with an arbitrarily long recording.
    bounded_window_samples: Option<usize>,
    /// Status reported once loading succeeded; carries a warning when the
    /// translate setting can't do what the user expects with this model.
    ready_status: &'static str,
}

impl Engine {
    fn load(
        model_path: &Path,
        language: Option<String>,
        allowed_languages: &[String],
        translate: bool,
        configured_threads: Option<i32>,
        files_dir: PathBuf,
        previous: Option<SpeechModel>,
    ) -> Result<Engine, String> {
        if !model_path.is_file() {
            return Err(format!("model file not found: {}", model_path.display()));
        }
        let acoustic_model = crate::granite_acoustic::ModelFile::snapshot(model_path);
        let speech_model = SpeechModel::open(model_path, acoustic_model.as_ref(), previous)?;
        let arch = match &speech_model.weights {
            Weights::TranscribeCpp(model) => model.arch(),
            Weights::TinyAsr(_) => String::new(),
        };
        let bytes = std::fs::metadata(model_path).map_or(0, |file| file.len());
        let threads = configured_threads.unwrap_or_else(|| automatic_threads(automatic_thread_limit(&arch, bytes)));
        let model = match &speech_model.weights {
            Weights::TranscribeCpp(model) => model,
            Weights::TinyAsr(_) => {
                let inventory = PackInventory::discover(&files_dir, model_path, allowed_languages);
                return Self::load_pack(
                    speech_model, language, allowed_languages, translate, threads, files_dir,
                    inventory,
                );
            }
        };
        // Translation is gated on the model's capabilities: models without it
        // (e.g. Parakeet) silently keep transcribing, so the setting can stay
        // on while switching models.
        let capabilities = model.capabilities().ok();
        let is_granite_llm = model.arch() == "granite_speech";
        let (task, target_language) = resolve_translation(
            is_granite_llm,
            translate,
            capabilities.as_ref().is_some_and(|c| c.supports_translate),
            capabilities
                .as_ref()
                .map(|c| c.translate_target_languages.as_slice())
                .unwrap_or(&[]),
        );
        if translate && task != transcribe_cpp::Task::Translate {
            log::info!("translate requested but unsupported by this model; transcribing");
        }
        // Silently doing something other than what the translate switch says
        // looks like a bug (still-untranslated subtitles), so say it in the
        // status. Whisper Turbo is special-cased: it advertises translation
        // but was distilled without translation data — verified on-device to
        // keep transcribing German as German with task=Translate.
        let english_only_model = capabilities.as_ref()
            .is_some_and(|c| crate::language_selection::english_only(&c.languages));
        use crate::language_selection::ModelLanguagePolicy;
        let language_policy = crate::language_selection::model_policy(
            &model.arch(), capabilities.as_ref().map(|c| c.languages.as_slice()), allowed_languages
        )?;
        let language = match language_policy {
            ModelLanguagePolicy::EnglishOnly => Some("en".to_string()),
            // The model picks among its languages itself; a fixed hint would only
            // mislabel the output language for cleanup.
            ModelLanguagePolicy::Automatic => None,
            _ => language,
        };
        // Canary Flash defaults to English, which can translate German
        // speech even when the requested task is transcription.
        let requires_language = model.variant() == "canary-180m-flash";
        if requires_language && language_policy != ModelLanguagePolicy::Detect {
            let chosen = language.as_deref().map(crate::language_selection::parse_allowed)
                .unwrap_or_default();
            if chosen.len() != 1 || !capabilities.as_ref().is_some_and(|caps|
                crate::language_selection::supports_all(&caps.languages, &chosen))
            {
                return Err(CANARY_FLASH_LANGUAGE_REQUIRED.into());
            }
        }
        let ready_status = if language_policy == ModelLanguagePolicy::IgnoresList {
            "Ready (this model ignores Languages I speak)"
        } else if language_policy == ModelLanguagePolicy::EnglishOnly {
            "Ready (this model supports English only)"
        } else if translate && task == transcribe_cpp::Task::Transcribe {
            "Ready (this model can't translate)"
        } else if translate && model.variant().contains("turbo") {
            "Ready (note: Whisper Turbo translates poorly; use another Whisper)"
        } else { "Ready" };
        // Whisper's stock recipe re-decodes a chunk at up to five higher
        // temperatures when its quality gates fail, so one noisy chunk can
        // cost several full decodes. For an interactive app a single greedy
        // pass is the better trade: worst case is a worse line of text, not
        // a multiplied wait. temperature_inc = 0 turns the retry ladder off;
        // models that don't take the whisper run extension are unaffected.
        let is_whisper = model.accepts_ext(
            transcribe_cpp::ExtSlot::Run,
            transcribe_cpp::sys::TRANSCRIBE_EXT_KIND_WHISPER_RUN,
        );
        let supports_initial_prompt =
            is_whisper && model.supports(transcribe_cpp::Feature::InitialPrompt);
        // Phrase boosting is limited to Parakeet and the Granite speech-LLM models, whose
        // keyword prompt was measured on a Pixel: other families that accept terms put them
        // into a decoder prompt this app has not measured.
        let supports_vocabulary = (model.arch() == "parakeet" || is_granite_llm)
            && model.supports(transcribe_cpp::Feature::Vocabulary);
        let supports_transcript_style = model.supports(transcribe_cpp::Feature::TranscriptStyle);
        // Whisper picks its decoding rules from this option, so other families keep theirs.
        let timestamps = if model.arch() == "cohere_v2" {
            transcribe_cpp::TimestampKind::None
        } else {
            transcribe_cpp::TimestampKind::Auto
        };
        let writes_control_markers = model.arch() == "granite_speech5_ctc";
        let checks_terms_in_decoder = model.arch() == "cohere_v2";
        let acoustic = if writes_control_markers {
            crate::granite_acoustic::Spotter::bound_to_model(acoustic_model, model_path)
        } else {
            Default::default()
        };
        let punctuates_keyword_runs_separately = is_granite_llm;
        // Whisper Turbo advertises translation despite being unreliable at
        // producing English output; don't apply English-only cleanup there.
        let translates_to_english =
            task == transcribe_cpp::Task::Translate && !model.variant().contains("turbo");
        let run_ext = if is_whisper {
            Some(transcribe_cpp::RunExtension::Whisper(
                transcribe_cpp::WhisperRunOptions {
                    temperature_inc: Some(0.0),
                    ..Default::default()
                },
            ))
        } else {
            None
        };

        log::info!(
            "engine: {} threads, task {:?}, whisper run extension: {}, vocabulary: {}",
            threads,
            task,
            run_ext.is_some(),
            supports_vocabulary
        );
        let options = transcribe_cpp::SessionOptions {
            n_threads: threads,
            ..Default::default()
        };
        let session = model.session_with(&options).map_err(|e| e.to_string())?;
        let bounded_window_samples = if is_whisper {
            None
        } else {
            let native_limit = session
                .limits()
                .ok()
                .map(|limits| limits.effective_max_audio_ms)
                .filter(|limit| *limit > 0)
                .map(|limit| {
                    (limit as usize).saturating_mul(crate::long_audio::SAMPLE_RATE) / 1000
                });
            let safe_limit = native_limit
                .unwrap_or(crate::long_audio::DEFAULT_MAX_WINDOW_SAMPLES)
                .min(crate::long_audio::DEFAULT_MAX_WINDOW_SAMPLES);
            let final_silence = crate::audio_finalization::final_decode_silence_samples();
            if safe_limit < final_silence.saturating_add(crate::long_audio::MIN_WINDOW_SAMPLES) {
                return Err("model reports an unusably short audio limit".to_string());
            }
            Some(safe_limit - final_silence)
        };
        let detector = if language_policy == ModelLanguagePolicy::Detect {
            open_detector(detector_candidates(&files_dir, false), allowed_languages, threads, false)?
        } else { None };
        Ok(Engine {
            generation: 0,
            selection_revision: 0,
            threads,
            diagnostic_family: match model.arch().as_str() {
                "whisper" => 1,
                "parakeet" => 2,
                "moonshine" => 3,
                "gigaam" => 4,
                "medasr" => 5,
                "cohere_asr" | "cohere_v2" => 7,
                "granite_speech5_ctc" | "granite_speech" | "granite_speech_nar" => GRANITE_FAMILY,
                _ => 0,
            },
            session: Some(session),
            pack_companions: Vec::new(),
            pack_routes: Vec::new(),
            speech_model,
            language,
            requires_language,
            detector,
            task,
            target_language,
            english_only_model,
            translates_to_english,
            run_ext,
            supports_initial_prompt,
            supports_transcript_style,
            timestamps,
            supports_vocabulary,
            is_granite_llm,
            writes_control_markers,
            checks_terms_in_decoder,
            acoustic,
            punctuates_keyword_runs_separately,
            custom_terms_path: files_dir.join(crate::custom_terms::FILE_NAME),
            files_dir,
            bounded_window_samples,
            ready_status,
        })
    }

    /// One or more TinyASR language packs. Each pack writes in the exact language it is told;
    /// when the user speaks languages spanning multiple installed packs, companion packs are
    /// loaded alongside the active pack and routed by the language detector.
    fn load_pack(
        mut speech_model: SpeechModel,
        language: Option<String>,
        allowed_languages: &[String],
        translate: bool,
        threads: i32,
        files_dir: PathBuf,
        inventory: PackInventory,
    ) -> Result<Engine, String> {
        let active_langs = {
            let Weights::TinyAsr(pack) = &mut speech_model.weights else {
                return Err("not a language pack".to_string());
            };
            pack.set_threads(threads);
            pack.languages().to_vec()
        };

        let PackInventory { companions, detectors, exact } = inventory;
        let companion_count = companions.len();
        let (pack_companions, pack_routes) = open_companions(
            companions,
            |installed| {
                crate::language_selection::plan_pack_routes(
                    &active_langs,
                    installed,
                    allowed_languages,
                    language.as_deref(),
                    crate::language_selection::MAX_LOADED_PACKS,
                )
            },
            |path, expected| {
                let mut companion = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    crate::tiny_asr::Model::open(path)
                }))
                .map_err(|_| "rejected by loader".to_string())??;
                if !crate::language_selection::supports_all(companion.languages(), expected) {
                    return Err("does not have the languages in its name".to_string());
                }
                companion.set_threads(threads);
                Ok(companion)
            },
        )?;
        let chosen: Vec<String> = pack_routes.iter().map(|(lang, _)| lang.clone()).collect();
        if exact && (pack_companions.len() != companion_count
            || !same_language_order(&chosen, allowed_languages))
        {
            return Err("The selected TinyASR packs could not load every chosen language".to_string());
        }
        let detector = open_detector(detectors, &chosen, threads, exact)?;
        let ready_status = if chosen.len() < allowed_languages.len() {
            "Ready (this model covers only some of the languages in your list)"
        } else if translate {
            "Ready (this model can't translate)"
        } else { "Ready" };
        Ok(Engine {
            generation: 0,
            selection_revision: 0,
            threads,
            diagnostic_family: TINYASR_FAMILY,
            session: None,
            pack_companions,
            pack_routes,
            speech_model,
            language: chosen.into_iter().next(),
            requires_language: true,
            detector,
            task: transcribe_cpp::Task::Transcribe,
            target_language: None,
            english_only_model: false,
            translates_to_english: false,
            run_ext: None,
            supports_initial_prompt: false,
            supports_transcript_style: false,
            timestamps: transcribe_cpp::TimestampKind::None,
            supports_vocabulary: true,
            is_granite_llm: false,
            writes_control_markers: false,
            checks_terms_in_decoder: false,
            acoustic: Default::default(),
            punctuates_keyword_runs_separately: false,
            custom_terms_path: files_dir.join(crate::custom_terms::FILE_NAME),
            files_dir,
            bounded_window_samples: Some(crate::tiny_asr::WINDOW_SAMPLES),
            ready_status,
        })
    }

    /// Transcribes one complete 16 kHz mono utterance. Whisper owns its native
    /// long-input context. Other offline families stay single-pass for normal
    /// dictation and use overlapping, context-reconciled windows only beyond
    /// their safe compute bound.
    pub fn transcribe(&mut self, samples: Vec<f32>) -> Result<String, String> {
        let mut job = self.begin_transcription();
        self.transcribe_into(&mut job, &samples, false)?;
        Ok(job.finish())
    }

    pub(crate) fn begin_transcription(&self) -> TranscriptionJob {
        self.begin_job(&[], None)
    }

    /// Validate the model picked at admission against the loaded engine. A transfer,
    /// settings change or fallback between admission and decoding must not silently
    /// use a different model for this request.
    pub(crate) fn begin_request_transcription(
        &self,
        request: &RecognitionRequest,
    ) -> Result<TranscriptionJob, String> {
        self.validate_recognition_request(request)?;
        Ok(self.begin_job(&request.terms, request.language.as_deref()))
    }

    pub(crate) fn validate_recognition_request(&self, request: &RecognitionRequest) -> Result<(), String> {
        let current_identity = request.model_identity.as_deref()
            .and_then(|pin| pin.split_once('|'))
            .filter(|(revision, _)| revision.parse::<u64>() == Ok(self.selection_revision))
            .map(|(_, identity)| identity);
        let language_is_pinned = request.language.is_some()
            && self.speech_model.source.accepts_identity(current_identity);
        if (request.language.is_some() || request.model_identity.is_some()) && !language_is_pinned {
            return Err("The speech model changed; try again".into());
        }
        Ok(())
    }

    fn begin_job(&self, request_terms: &[String], language: Option<&str>) -> TranscriptionJob {
        // Snapshot once per complete transcription. Only models with prompt
        // support receive a recognition hint, but every model can restore the
        // spelling of a recognized preferred term after decoding. A prompt is
        // not a guarantee that the decoder will use or retain a term.
        let (preferred_terms, corrections) = self.snapshot_cleanup_terms();
        let prompt = if self.supports_initial_prompt {
            crate::custom_terms::compile_request_prompt(preferred_terms.as_deref(), request_terms)
        } else {
            None
        };
        let vocabulary = self.vocabulary(preferred_terms.as_deref(), request_terms);
        let exact_words = self.files_dir.join(EXACT_WORDS_FILE).is_file();
        // Exact personal corrections are model-independent, including for
        // Parakeet. Snapshot them beside the Whisper prompt.
        TranscriptionJob {
            requested_language: language.map(str::to_owned),
            format: crate::transcript_cleanup::Format {
                granite: self.diagnostic_family == GRANITE_FAMILY,
                exact_words,
            },
            style: transcript_style(self.supports_transcript_style, exact_words),
            vocabulary,
            corrections,
            preferred_terms,
            request_terms: request_terms.to_vec(),
            run_ext: self.run_extension(prompt),
            text: String::new(),
            output_language: crate::transcript_cleanup::OutputLanguage::English,
            tiny_asr_language: TinyAsrLanguageHistory::default(),
            prepared_windows: 0,
            prepared_text: String::new(),
            window_joins: Vec::new(),
            joins: Vec::new(),
            window_edits: Vec::new(),
            acoustic_edits: Vec::new(),
        }
    }

    /// Plans windows over raw audio; final-only silence never creates a boundary.
    /// Partial subtitle decoding passes false to preserve its existing latency contract.
    pub(crate) fn transcribe_into(
        &mut self,
        job: &mut TranscriptionJob,
        samples: &[f32],
        pad_final: bool,
    ) -> Result<(), String> {
        if let Some(max_window_samples) = self.bounded_window_samples {
            let windows = crate::long_audio::windows(samples, max_window_samples);
            if job.prepared_windows >= windows.len() {
                // Original audio is authoritative. An unusable cache must
                // never turn a recoverable recording into an error or loss.
                job.prepared_windows = 0;
                job.prepared_text.clear();
                job.window_joins.clear();
                job.window_edits.clear();
                job.output_language = crate::transcript_cleanup::OutputLanguage::English;
                job.tiny_asr_language = TinyAsrLanguageHistory::default();
            }
            let prepared_windows = std::mem::take(&mut job.prepared_windows);
            let mut assembled = std::mem::take(&mut job.prepared_text);
            for (index, window) in windows.iter().enumerate() {
                if index < prepared_windows {
                    continue;
                }
                self.decode_window(
                    job,
                    &samples[window.clone()],
                    index + 1 < windows.len() || pad_final,
                    &mut assembled,
                )?;
            }
            let window_joins = std::mem::take(&mut job.window_joins);
            let start = append_joined_piece(&mut job.text, &mut job.joins, &assembled, &window_joins);
            let window_edits = std::mem::take(&mut job.window_edits);
            job.acoustic_edits.extend(crate::granite_acoustic::retained_edits(
                &assembled, &job.text[start..], start, window_edits,
            ));
        } else {
            let mut audio;
            let samples = if pad_final {
                audio = samples.to_vec();
                crate::audio_finalization::append_final_decode_silence(&mut audio);
                audio.as_slice()
            } else {
                samples
            };
            let transcript = self.run(samples, &job.run_ext, job.style, &job.vocabulary, job.requested_language.as_deref())?;
            if !transcript.text.trim().is_empty() {
                job.output_language = job.output_language.combine(self.output_language(transcript.language.as_deref(), job.requested_language.as_deref()));
            }
            append_piece(&mut job.text, transcript.text.trim());
        }
        Ok(())
    }

    pub(crate) fn background_window_limit(&self) -> Option<usize> {
        self.bounded_window_samples
    }

    pub(crate) fn file_window_limit(&self) -> usize {
        self.bounded_window_samples
            .unwrap_or(crate::long_audio::DEFAULT_MAX_WINDOW_SAMPLES)
    }

    /// `text` is the string assembled by `decode_window` for this job.
    pub(crate) fn finish_file_job(mut job: TranscriptionJob, text: String) -> String {
        job.joins = std::mem::take(&mut job.window_joins);
        job.joins.retain(|&join| join < text.len());
        job.acoustic_edits = std::mem::take(&mut job.window_edits);
        job.text = text;
        job.finish()
    }

    /// As `finish_file_job`, also capturing an opt-in diagnostic trace for caller-audio requests.
    pub(crate) fn finish_file_job_with_trace(
        mut job: TranscriptionJob,
        text: String,
        model: String,
    ) -> (String, TranscriptDiagnosticTrace) {
        job.joins = std::mem::take(&mut job.window_joins);
        job.joins.retain(|&join| join < text.len());
        job.acoustic_edits = std::mem::take(&mut job.window_edits);
        job.text = text;
        job.finish_with_trace(model)
    }

    /// Filename basename of this engine's actually loaded model, without any directory path.
    pub(crate) fn loaded_model_basename(&self) -> String {
        model_filename_basename(&self.speech_model.source.path)
    }

    fn keyboard_preview_model(&self) -> Option<crate::ime_preview::ModelConfig> {
        let Weights::TranscribeCpp(model) = &self.speech_model.weights else { return None };
        let caps = model.capabilities().ok()?;
        if self.loaded_model_basename() != "nemotron-labs-unified-asr-0.6b-Q4_K_M.gguf"
            || model.variant() != "nemotron-labs-unified-asr-0.6b"
            || !caps.supports_streaming
        {
            return None;
        }
        Some(crate::ime_preview::ModelConfig {
            model: model.clone(),
            threads: self.threads,
            options: transcribe_cpp::RunOptions {
                language: preview_language_hint(self.language.as_deref(), &caps.languages),
                task: self.task,
                target_language: self.target_language.clone(),
                ..Default::default()
            },
        })
    }

    pub(crate) fn diagnostic_family(&self) -> i32 {
        self.diagnostic_family
    }

    pub(crate) fn prepared_window_count(job: &TranscriptionJob) -> usize {
        job.prepared_windows
    }

    pub(crate) fn prepare_complete_window(
        &mut self,
        job: &mut TranscriptionJob,
        mut audio: Vec<f32>,
    ) -> Result<(), String> {
        // Preparation owns this window: pad it in place rather than copying the
        // entire audio buffer again in decode_window. Stop-time borrowed windows
        // still take the ordinary copy-and-pad path.
        crate::audio_finalization::append_final_decode_silence(&mut audio);
        let mut assembled = std::mem::take(&mut job.prepared_text);
        let result = self.decode_window(job, &audio, false, &mut assembled);
        job.prepared_text = assembled;
        result?;
        job.prepared_windows += 1;
        Ok(())
    }

    pub(crate) fn refresh_final_terms(&self, job: &mut TranscriptionJob) {
        // Preparation is non-Whisper only. Windows still to decode take the
        // refreshed boosting terms; prepared ones keep the terms they used.
        (job.preferred_terms, job.corrections) = self.snapshot_cleanup_terms();
        job.vocabulary = self.vocabulary(job.preferred_terms.as_deref(), &job.request_terms);
    }

    fn vocabulary(&self, own: Option<&[String]>, request: &[String]) -> Vec<String> {
        if !self.supports_vocabulary {
            Vec::new()
        } else if self.is_granite_llm {
            crate::custom_terms::compile_granite_vocabulary(own, request)
        } else {
            crate::custom_terms::compile_vocabulary(own, request)
        }
    }

    fn snapshot_cleanup_terms(
        &self,
    ) -> (
        Option<Vec<String>>,
        Option<Vec<crate::personal_corrections::Rule>>,
    ) {
        (
            crate::custom_terms::load_terms(&self.custom_terms_path),
            crate::personal_corrections::load(&self.files_dir),
        )
    }

    /// Decodes audio only to inspect its wording, for example across a caller's cut.
    /// The request's own text, language and join offsets are untouched.
    pub(crate) fn probe(&mut self, job: &TranscriptionJob, audio: &mut Vec<f32>) -> Result<String, String> {
        crate::audio_finalization::append_final_decode_silence(audio);
        // Seam probes inspect sentence punctuation across a cut; on models whose
        // keyword prompt drops punctuation, a single plain decode is both faster and exact.
        let vocab = if self.punctuates_keyword_runs_separately {
            &[][..]
        } else {
            &job.vocabulary
        };
        if let Some(transcript) =
            self.run_tiny_asr(audio, vocab, job.requested_language.as_deref(), &job.tiny_asr_language)?
        {
            return Ok(transcript.text.trim().to_owned());
        }
        let transcript = self.run(audio, &job.run_ext, job.style, vocab, job.requested_language.as_deref())?;
        Ok(transcript.text.trim().to_owned())
    }

    /// Both early preparation and deferred windows use this exact path.
    pub(crate) fn decode_window(
        &mut self,
        job: &mut TranscriptionJob,
        audio: &[f32],
        pad: bool,
        assembled: &mut String,
    ) -> Result<(), String> {
        let mut owned;
        let audio = if pad {
            owned = audio.to_vec();
            crate::audio_finalization::append_final_decode_silence(&mut owned);
            owned.as_slice()
        } else {
            audio
        };
        let terms = job.preferred_terms.as_deref().unwrap_or_default();
        let (text, language, observed) = if let Some(transcript) = self.run_tiny_asr(
            audio, &job.vocabulary, job.requested_language.as_deref(), &job.tiny_asr_language,
        )? {
            job.tiny_asr_language = transcript.history;
            (transcript.text, transcript.output_language, Default::default())
        } else {
            let (transcript, observed) = if (self.writes_control_markers || self.checks_terms_in_decoder) && !terms.is_empty() {
                self.run_once_observed(audio, &job.run_ext, job.style, &job.vocabulary, terms, job.requested_language.as_deref())?
            } else {
                (self.run(audio, &job.run_ext, job.style, &job.vocabulary, job.requested_language.as_deref())?, Default::default())
            };
            let language = self.output_language(transcript.language.as_deref(), job.requested_language.as_deref());
            (transcript.text, language, observed)
        };
        let next = text.trim();
        if !next.is_empty() {
            job.output_language = job.output_language.combine(language);
        }
        let outcome = crate::long_audio::stitch_into(assembled, next);
        let next_start = match outcome {
            crate::long_audio::StitchOutcome::Aligned { truncated_at } => {
                job.window_joins.retain(|&join| join < truncated_at);
                job.window_edits.retain(|edit| edit.span.end <= truncated_at);
                (truncated_at + usize::from(truncated_at > 0 && !next.is_empty())).min(assembled.len())
            }
            crate::long_audio::StitchOutcome::Fallback { join } => {
                job.window_joins.push(join);
                join
            }
        };
        if self.checks_terms_in_decoder || language != crate::transcript_cleanup::OutputLanguage::Other {
            let edits = observed.for_text(next);
            job.window_edits.extend(crate::granite_acoustic::retained_edits(
                next, &assembled[next_start..], next_start, edits,
            ));
        }
        Ok(())
    }
}

/// Appends like `append_piece` and moves the piece's join offsets into `target_joins`.
fn append_joined_piece(target: &mut String, target_joins: &mut Vec<usize>, piece: &str, joins: &[usize]) -> usize {
    let leading = piece.len() - piece.trim_start().len();
    let trimmed = piece.trim();
    append_piece(target, trimmed);
    let start = target.len() - trimmed.len();
    target_joins.extend(
        joins
            .iter()
            .filter(|&&join| join > leading && join < leading + trimmed.len())
            .map(|&join| start + join - leading),
    );
    start
}

fn append_piece(target: &mut String, piece: &str) {
    let piece = piece.trim();
    if !piece.is_empty() {
        if !target.is_empty() {
            target.push(' ');
        }
        target.push_str(piece);
    }
}

impl Engine {
    fn output_language(&self, detected: Option<&str>, requested: Option<&str>)
        -> crate::transcript_cleanup::OutputLanguage
    {
        use crate::transcript_cleanup::OutputLanguage;
        let known_english = crate::english_fillers::known_english_output(
            detected,
            requested.or(self.language.as_deref()),
            self.english_only_model,
            requested.is_none() && self.translates_to_english,
        );
        if known_english { OutputLanguage::English }
        else if detected.is_some() || requested.is_some() || self.language.is_some() {
            OutputLanguage::Other
        } else { OutputLanguage::Unknown }
    }

    /// Plans from the last successful window. Only completed decodes return
    /// updated route history, so a failed prepared window can be retried.
    fn run_tiny_asr(
        &mut self,
        samples: &[f32],
        vocabulary: &[String],
        requested: Option<&str>,
        previous: &TinyAsrLanguageHistory,
    ) -> Result<Option<TinyAsrTranscript>, String> {
        use crate::language_selection::{recognition_code, PACK_LANGUAGE_REQUIRED};
        use crate::transcript_cleanup::OutputLanguage;
        let Weights::TinyAsr(primary) = &self.speech_model.weights else { return Ok(None); };
        let samples = &samples[crate::endpoint::speech_range(samples)];
        let mut transcript = TinyAsrTranscript {
            text: String::new(),
            output_language: OutputLanguage::English,
            history: previous.clone(),
        };
        if samples.is_empty() {
            return Ok(Some(transcript));
        }
        let model_for = |language: &str| {
            let supports = |model: &crate::tiny_asr::Model| {
                model.languages().iter().any(|code| recognition_code(code) == language)
            };
            match self.pack_routes.iter().find(|(code, _)| recognition_code(code) == language) {
                Some(&(_, index)) if index > 0 => &self.pack_companions[index - 1],
                None if !supports(primary) => self.pack_companions.iter().find(|model| supports(model)).unwrap_or(primary),
                _ => primary,
            }
        };

        if let Some(detector) = self.detector.as_mut().filter(|_| requested.is_none()) {
            let phrases: Vec<&str> = vocabulary.iter().map(String::as_str).collect();
            let mut audio = Vec::new();
            let pieces = crate::tiny_asr::routing_pieces(samples);
            let languages = detector.routing_languages(&pieces, &mut transcript.history);
            for (piece, language) in pieces.into_iter().zip(languages) {
                let words = model_for(&language).transcribe_piece(piece, &language, &phrases, &mut audio)?;
                if language != "en" && !words.trim().is_empty() {
                    transcript.output_language = OutputLanguage::Other;
                }
                append_piece(&mut transcript.text, &words);
            }
        } else {
            let language = recognition_code(requested.or(self.language.as_deref()).ok_or(PACK_LANGUAGE_REQUIRED)?);
            let samples = crate::model_output::padded_for_run(samples);
            transcript.text = model_for(language).transcribe(&samples, language, vocabulary)?;
            if language != "en" {
                transcript.output_language = OutputLanguage::Other;
            }
        }
        Ok(Some(transcript))
    }

    fn run_extension(&self, prompt: Option<String>) -> Option<transcribe_cpp::RunExtension> {
        self.run_ext.clone().map(|extension| match extension {
            transcribe_cpp::RunExtension::Whisper(mut options) => {
                if self.supports_initial_prompt {
                    options.initial_prompt = prompt;
                }
                transcribe_cpp::RunExtension::Whisper(options)
            }
            other => other,
        })
    }

    /// One model run. A rejected language hint is degraded instead of
    /// failing the transcription: `de-DE` retries as `de`, then as no hint
    /// (each model knows a different set of tags — e.g. Parakeet v3 takes
    /// locales/short codes, English-only models take none). The degraded
    /// value is kept so later runs skip the rejected attempts.
    fn run(
        &mut self,
        samples: &[f32],
        run_ext: &Option<transcribe_cpp::RunExtension>,
        style: transcribe_cpp::TranscriptStyle,
        vocabulary: &[String],
        requested: Option<&str>,
    ) -> Result<transcribe_cpp::Transcript, String> {
        let mut transcript = self.run_once(samples, run_ext, style, vocabulary, requested)?;
        if self.punctuates_keyword_runs_separately
            && !vocabulary.is_empty()
            && !crate::punctuation_transfer::has_sentence_punctuation(&transcript.text)
            && transcript.text.split_whitespace().count() >= 3
        {
            // The keyword prompt gives the listed names but no sentence punctuation. A plain
            // decode of the same audio supplies the punctuation; if it fails the keyword
            // text stands as it is.
            match self.run_once(samples, run_ext, style, &[], requested) {
                Ok(plain) => {
                    transcript.text = crate::punctuation_transfer::transfer(&transcript.text, &plain.text);
                }
                Err(error) => log::warn!("punctuation pass failed: {error}"),
            }
        }
        Ok(transcript)
    }

    fn run_once(
        &mut self,
        samples: &[f32],
        run_ext: &Option<transcribe_cpp::RunExtension>,
        style: transcribe_cpp::TranscriptStyle,
        vocabulary: &[String],
        requested: Option<&str>,
    ) -> Result<transcribe_cpp::Transcript, String> {
        self.run_once_observed(samples, run_ext, style, vocabulary, &[], requested)
            .map(|(transcript, _)| transcript)
    }

    fn run_once_observed(
        &mut self,
        samples: &[f32],
        run_ext: &Option<transcribe_cpp::RunExtension>,
        style: transcribe_cpp::TranscriptStyle,
        vocabulary: &[String],
        terms: &[String],
        requested: Option<&str>,
    ) -> Result<(transcribe_cpp::Transcript, crate::granite_acoustic::Observed), String> {
        let range = crate::endpoint::speech_range(samples);
        let samples = &samples[range];
        if samples.is_empty() {
            return Ok((transcribe_cpp::Transcript::default(), Default::default()));
        }
        let samples = &*crate::model_output::padded_for_run(samples);
        // An explicit request bypasses the configured detector. Neither this language nor
        // a detected language may degrade the user's fixed hint on rejection.
        let mut detected = requested.map(str::to_owned)
            .or_else(|| self.detector.as_mut().map(|detector| detector.detect(samples)));
        let (task, target_language) = if requested.is_some() {
            // The Android language request is for transcription in that language.
            (transcribe_cpp::Task::Transcribe, None)
        } else {
            (self.task, self.target_language.clone())
        };
        loop {
            let run_language = effective_run_language(
                self.is_granite_llm,
                task,
                detected.as_deref(),
                self.language.as_deref(),
            );
            let acoustic_terms = if run_language.as_deref().is_none_or(crate::english_fillers::is_english_tag) {
                terms
            } else {
                &[]
            };
            let opts = transcribe_cpp::RunOptions {
                language: run_language,
                target_language: target_language.clone(),
                task,
                family: run_ext.clone(),
                vocabulary: vocabulary.to_vec(),
                timestamps: self.timestamps,
                transcript_style: style,
                ..Default::default()
            };
            let markers = self.writes_control_markers;
            let session = self.session.as_mut().ok_or("speech model not loaded")?;
            let (decoded, observed) = if self.checks_terms_in_decoder {
                crate::nano_terms::run(terms, || session.run(samples, &opts))
            } else {
                self.acoustic.run(acoustic_terms, || session.run(samples, &opts))
            };
            match decoded.map(|t| without_control_markers(t, markers)) {
                Ok(mut transcript) => {
                    // Most models do not report a language when given one; the cleanup stage
                    // needs to know which language this was.
                    if requested.is_some() || transcript.language.is_none() {
                        transcript.language = detected.take();
                    }
                    return Ok((transcript, observed));
                }
                Err(transcribe_cpp::Error::OutputTruncated {
                    partial: Some(transcript),
                    ..
                })
                | Err(transcribe_cpp::Error::OutputRepetition {
                    partial: Some(transcript),
                    ..
                }) => {
                    let mut transcript = without_control_markers(*transcript, markers);
                    if requested.is_some() || transcript.language.is_none() {
                        transcript.language = detected.take();
                    }
                    return Ok((transcript, Default::default()));
                }
                Err(transcribe_cpp::Error::Unsupported(msg)) if detected.is_some() => {
                    return Err(format!("The speech model rejected the chosen language: {msg}"));
                }
                Err(transcribe_cpp::Error::Unsupported(msg))
                    if self.requires_language && self.language.as_deref().is_some_and(|tag| !tag.contains('-')) =>
                {
                    return Err(format!("The speech model rejected the chosen language: {msg}"));
                }
                Err(transcribe_cpp::Error::Unsupported(msg)) if self.language.is_some() => {
                    let lang = self.language.take().unwrap();
                    self.language = lang.split_once('-').map(|(primary, _)| primary.to_string());
                    log::warn!(
                        "language hint '{}' rejected ({}); retrying with {:?}",
                        lang,
                        msg,
                        self.language
                    );
                }
                Err(e) => return Err(e.to_string()),
            }
        }
    }
}

/// Models that can write a cleaned transcript do, unless the user wants the exact words.
fn transcript_style(supported: bool, exact_words: bool) -> transcribe_cpp::TranscriptStyle {
    match (supported, exact_words) {
        (false, _) => transcribe_cpp::TranscriptStyle::Default,
        (true, false) => transcribe_cpp::TranscriptStyle::Clean,
        (true, true) => transcribe_cpp::TranscriptStyle::Verbatim,
    }
}

fn without_control_markers(mut transcript: transcribe_cpp::Transcript, markers: bool) -> transcribe_cpp::Transcript {
    if !markers {
        return transcript;
    }
    if let std::borrow::Cow::Owned(text) = crate::model_output::strip_control_markers(&transcript.text) {
        transcript.text = text;
    }
    transcript
}

struct LoadedEngine {
    revision: u64,
    status: &'static str,
    engine: Arc<Mutex<Engine>>,
}

impl LoadedEngine {
    fn into_reusable_model(self) -> Option<SpeechModel> {
        // A pinned request owns the whole engine until it finishes.
        Arc::try_unwrap(self.engine).ok()?.into_inner().ok().map(|engine| engine.speech_model)
    }
}

/// Keep admission metadata outside the engine's inference lock.
static GLOBAL_ENGINE: Lazy<Mutex<Option<LoadedEngine>>> = Lazy::new(|| Mutex::new(None));

/// Loading coordination state + condvar for waiters.
static LOAD_STATE: Lazy<(Mutex<LoadState>, Condvar)> =
    Lazy::new(|| (Mutex::new(LoadState::Idle(None)), Condvar::new()));

enum LoadState {
    /// A manual reset hands off at most one model to the next load.
    Idle(Option<SpeechModel>),
    /// A thread is currently loading the model
    Loading,
}

pub fn get_engine() -> Option<Arc<Mutex<Engine>>> {
    GLOBAL_ENGINE.lock().unwrap().as_ref().map(|loaded| loaded.engine.clone())
}

pub(crate) fn keyboard_preview_model(
    env: &mut JNIEnv, target: &JObject,
) -> Option<crate::ime_preview::ModelConfig> {
    let engine = pin_current_engine(env, target).ok()?;
    let engine = engine.try_lock().ok()?;
    engine.keyboard_preview_model()
}

fn install_engine(mut engine: Engine, revision: u64) -> Option<LoadedEngine> {
    let mut active = GLOBAL_ENGINE.lock().unwrap();
    let threads = engine.threads;
    engine.generation = NEXT_ENGINE_GENERATION.fetch_add(1, Ordering::Relaxed);
    engine.selection_revision = revision;
    let old = active.replace(LoadedEngine {
        revision,
        status: engine.ready_status,
        engine: Arc::new(Mutex::new(engine)),
    });
    ACTIVE_THREADS.store(threads, Ordering::Relaxed);
    old
}

/// Runs a transcription on the shared engine. Two layers of hardening keep a
/// single bad run from freezing every later one (the symptom would be an IME
/// stuck at "Processing" until its process dies, since notify callbacks stop
/// coming): a panic anywhere in the engine stack is caught and surfaced as a
/// normal error, and a lock poisoned by an earlier panic is recovered instead
/// of propagating the poison forever.
pub fn transcribe_shared(engine: &Arc<Mutex<Engine>>, samples: Vec<f32>) -> Result<String, String> {
    with_shared_transcription(engine, samples.len(), |engine| engine.transcribe(samples))
}

/// Each live caption worker starts with its own TinyASR language history. A
/// partial uses the last final segment's history without committing changes.
pub(crate) fn subtitle_transcriber() -> impl FnMut(&Arc<Mutex<Engine>>, Vec<f32>, bool) -> Result<String, String> {
    let mut previous = None;
    move |engine, samples, is_final| {
        with_shared_transcription(engine, samples.len(), |engine| {
            let mut job = engine.begin_transcription();
            if let Some((generation, history)) = &previous {
                if *generation == engine.generation {
                    job.tiny_asr_language.clone_from(history);
                } else {
                    // A replaced engine may have a different language selection.
                    previous = None;
                }
            }
            engine.transcribe_into(&mut job, &samples, false)?;
            let history = std::mem::take(&mut job.tiny_asr_language);
            let text = job.finish();
            if is_final && !text.trim().is_empty() {
                previous = Some((engine.generation, history));
            }
            Ok(text)
        })
    }
}

fn with_shared_transcription(
    engine: &Arc<Mutex<Engine>>,
    samples: usize,
    transcribe: impl FnOnce(&mut Engine) -> Result<String, String>,
) -> Result<String, String> {
    let _permit = INFERENCE_GATE.acquire(false);
    let audio_secs = samples as f64 / 16_000.0;
    let started = std::time::Instant::now();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mut guard = engine
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        transcribe(&mut guard)
    }))
    .unwrap_or_else(|_| {
        log::error!("transcription panicked; reporting as error");
        Err("transcription failed unexpectedly, please try again".to_string())
    });
    log::info!(
        "transcribed {:.1}s audio in {:.2}s",
        audio_secs,
        started.elapsed().as_secs_f64()
    );
    result
}

/// Exact source of the loaded engine, for bounded local qualification.
/// Never waits behind inference and is never included in public diagnostics.
pub fn loaded_model_path() -> Option<PathBuf> {
    let engine = get_engine()?;
    let guard = engine.try_lock().ok()?;
    Some(guard.speech_model.source.path.clone())
}

/// Content-free, read-only qualification identity; never blocks inference or logs settings.
pub fn loaded_model_configuration() -> Option<String> {
    let engine = get_engine()?;
    let guard = engine.try_lock().ok()?;
    let languages = guard.detector.as_ref().map(|detector| detector.allowed.iter()
        .map(|code| crate::language_selection::recognition_code(code)).collect::<Vec<_>>().join(","))
        .unwrap_or_default();
    let task = match guard.task {
        transcribe_cpp::Task::Translate => "translate",
        _ => "transcribe",
    };
    let target = guard.target_language.as_deref().unwrap_or("");
    Some(format!(
        "generation={};threads={};task={};target={};detector={}",
        guard.generation, guard.threads, task, target, languages
    ))
}

pub fn is_engine_loaded() -> bool {
    GLOBAL_ENGINE.lock().unwrap().is_some()
}

fn take_global_engine_for_reload() -> Option<LoadedEngine> {
    let mut active = GLOBAL_ENGINE.lock().unwrap();
    ACTIVE_THREADS.store(0, Ordering::Relaxed);
    active.take()
}

/// A pending load has the only right to replace the stale global engine.
/// Leave it reachable while playback subtitles may still look it up.
fn take_stale_model() -> Option<SpeechModel> {
    let mut old = None;
    crate::subtitle::with_inactive_subtitles(|| {
        old = take_global_engine_for_reload();
        true
    });
    old.and_then(LoadedEngine::into_reusable_model)
}

/// Drops the loaded engine and clears the load state so the next
/// `ensure_loaded*` call reloads with the current model selection. Waits for
/// an in-flight load to finish first, so a reload can't race a load of the
/// previous selection. Call from a background thread.
pub fn reset() {
    let (lock, cvar) = &*LOAD_STATE;
    let mut state = lock.lock().unwrap();
    while matches!(*state, LoadState::Loading) {
        state = cvar.wait(state).unwrap();
    }
    let previous = take_global_engine_for_reload().and_then(LoadedEngine::into_reusable_model);
    *state = LoadState::Idle(previous);
}

/// Non-blocking invalidation for background model installation. The caller
/// holds the capture-idle reservation; don't hold it while a native load finishes.
pub(crate) fn try_reset() -> bool {
    let Ok(mut state) = LOAD_STATE.0.try_lock() else { return false };
    if matches!(*state, LoadState::Loading) {
        return false;
    }
    let Ok(mut engine) = GLOBAL_ENGINE.try_lock() else { return false };
    *engine = None;
    ACTIVE_THREADS.store(0, Ordering::Relaxed);
    *state = LoadState::Idle(None);
    true
}

/// Thread count used by the loaded session. Exposed only for content-free,
/// opt-in performance diagnostics.
pub fn active_thread_count() -> i32 {
    ACTIVE_THREADS.load(Ordering::Relaxed)
}

fn notify_status(env: &mut JNIEnv, obj: &JObject, msg: &str) {
    if let Ok(jmsg) = env.new_string(msg) {
        let _ = env.call_method(
            obj,
            "onStatusUpdate",
            "(Ljava/lang/String;)V",
            &[(&jmsg).into()],
        );
    }
}

const SELECTION_BRIDGE: &str = "dev.notune.transcribe.NativeSelectionBridge";

struct HeldSelection<'borrow, 'local> {
    env: &'borrow mut JNIEnv<'local>,
    guard: JObject<'local>,
}

impl HeldSelection<'_, '_> {
    fn verify_carried_selection(&mut self, pack_names: &[&str], detector: &str) -> Result<bool, String> {
        let state = (|| -> jni::errors::Result<i32> {
            let packs = self.env.new_string(pack_names.join(","))?;
            let detector = self.env.new_string(detector)?;
            self.env.call_method(
                &self.guard, "carriedReceiptState", "(Ljava/lang/String;Ljava/lang/String;)I",
                &[(&packs).into(), (&detector).into()],
            )?.i()
        })().map_err(|error| format!("Cannot verify carried TinyASR selection: {error}"))?;
        match state {
            0 => Ok(true),
            1 => Ok(false),
            _ => Err("A selected TinyASR pack or detector needs to be downloaded again".into()),
        }
    }
}

impl Drop for HeldSelection<'_, '_> {
    fn drop(&mut self) {
        // A failed field lookup must still release the Java gate.
        if self.env.exception_check().unwrap_or(false) {
            let _ = self.env.exception_clear();
        }
        let _ = self.env.call_method(&self.guard, "close", "()V", &[]);
    }
}

fn with_selection_gate<T>(
    env: &mut JNIEnv,
    target: &JObject,
    files_dir: &Path,
    apply: impl FnOnce(u64, &mut HeldSelection<'_, '_>) -> Result<T, String>,
) -> Result<T, String> {
    let result: jni::errors::Result<Result<T, String>> = env.with_local_frame(8, |env| {
        let loader = env.call_method(target, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?.l()?;
        let name = env.new_string(SELECTION_BRIDGE)?;
        let bridge = env.call_method(loader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;",
            &[(&name).into()])?.l()?;
        let directory = env.new_string(files_dir.to_string_lossy())?;
        let guard = env.call_static_method(
            jni::objects::JClass::from(bridge),
            "enter",
            "(Ljava/lang/String;)Ldev/notune/transcribe/NativeSelectionBridge$Guard;",
            &[(&directory).into()],
        )?.l()?;
        let mut held = HeldSelection { env, guard };
        let revision = held.env.get_field(&held.guard, "revision", "J")?.j()?;
        let revision = u64::try_from(revision).map_err(|_| "Invalid model selection revision".to_string());
        Ok(revision.and_then(|revision| apply(revision, &mut held)))
    });
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
        return Err("Model selection unavailable".to_string());
    }
    result.map_err(|error| format!("Model selection unavailable: {error}"))?
}

struct AndroidSelectionGate<'borrow, 'local, 'target> {
    env: &'borrow mut JNIEnv<'local>,
    target: &'borrow JObject<'target>,
    files_dir: &'borrow Path,
}

impl SelectionRevisionGate for AndroidSelectionGate<'_, '_, '_> {
    fn with_current<T>(&mut self, expected: u64, apply: impl FnOnce() -> T) -> Result<Option<T>, String> {
        with_selection_gate(self.env, self.target, self.files_dir, |revision, _| {
            Ok((revision == expected).then(apply))
        })
    }
}

fn current_engine(revision: u64) -> Option<(Arc<Mutex<Engine>>, &'static str)> {
    let loaded = GLOBAL_ENGINE.lock().unwrap();
    let loaded = loaded.as_ref().filter(|loaded| loaded.revision == revision)?;
    Some((loaded.engine.clone(), loaded.status))
}

/// Java holds the selection gate and has already checked the committed revision.
#[no_mangle]
pub extern "system" fn Java_dev_notune_transcribe_NativeSelectionBridge_isLoadedAtRevision(
    _env: JNIEnv, _class: jni::objects::JClass, revision: jni::sys::jlong,
) -> jni::sys::jboolean {
    u8::from(u64::try_from(revision).is_ok_and(|revision| current_engine(revision).is_some()))
}

fn admitted_engine(
    env: &mut JNIEnv, target: &JObject, files_dir: &Path,
) -> Result<Option<(Arc<Mutex<Engine>>, &'static str)>, String> {
    with_selection_gate(env, target, files_dir, |revision, _| Ok(current_engine(revision)))
}

/// Pin the currently committed engine to a new request without loading or sending status.
pub(crate) fn pin_current_engine(
    env: &mut JNIEnv, target: &JObject,
) -> Result<Arc<Mutex<Engine>>, String> {
    let files_dir = assets::files_dir(env, target).map_err(|err| err.to_string())?;
    admitted_engine(env, target, &files_dir)?
        .map(|(engine, _)| engine)
        .ok_or_else(|| "Model selection changed before transcription started".into())
}

/// Load or reuse the committed engine and report status to the attached caller.
pub fn ensure_loaded(env: &mut JNIEnv, target: &JObject) -> Result<(), String> {
    load_current_engine(env, target).map(|_| ())
}

pub fn ensure_loaded_from_thread(
    jvm: &Arc<jni::JavaVM>, target: &GlobalRef,
) -> Result<(), String> {
    load_current_engine_from_thread(jvm, target).map(|_| ())
}

/// Atomically pin the current engine for the caller. Already-running requests
/// retain their own Arc when a later selection replaces the global engine.
pub(crate) fn load_current_engine_from_thread(
    jvm: &Arc<jni::JavaVM>, target: &GlobalRef,
) -> Result<Arc<Mutex<Engine>>, String> {
    let mut env = jvm.attach_current_thread().map_err(|err| err.to_string())?;
    load_current_engine(&mut env, target.as_obj())
}

/// Capture owns its status and result callbacks. Model loading may overlap a
/// live microphone session or finish after cancellation.
pub(crate) fn load_current_engine_silently_from_thread(
    jvm: &Arc<jni::JavaVM>, target: &GlobalRef,
) -> Result<Arc<Mutex<Engine>>, String> {
    let mut env = jvm.attach_current_thread().map_err(|err| err.to_string())?;
    select_engine(&mut env, target.as_obj(), |_, _, _| {}).map(|(engine, _)| engine)
}

pub(crate) fn load_current_engine(
    env: &mut JNIEnv, target: &JObject,
) -> Result<Arc<Mutex<Engine>>, String> {
    let result = select_engine(env, target, notify_status);
    match &result {
        Ok((_, status)) => notify_status(env, target, status),
        Err(error) => notify_status(env, target, &format!("Error: {error}")),
    }
    result.map(|(engine, _)| engine)
}

type LoadStatus = fn(&mut JNIEnv, &JObject, &str);

fn select_engine(
    env: &mut JNIEnv, target: &JObject, report_status: LoadStatus,
) -> Result<(Arc<Mutex<Engine>>, &'static str), String> {
    let files_dir = assets::files_dir(env, target).map_err(|err| err.to_string())?;
    if let Some(engine) = admitted_engine(env, target, &files_dir)? {
        return Ok(engine);
    }

    let (lock, cvar) = &*LOAD_STATE;
    let mut state = lock.lock().unwrap();
    if matches!(*state, LoadState::Loading) {
        drop(state);
        report_status(env, target, "Waiting for model...");
        state = lock.lock().unwrap();
        while matches!(*state, LoadState::Loading) {
            state = cvar.wait(state).unwrap();
        }
    }
    if let Some(engine) = admitted_engine(env, target, &files_dir)? {
        return Ok(engine);
    }
    let previous = match &mut *state {
        LoadState::Idle(previous) => previous.take(),
        LoadState::Loading => unreachable!("waited for the current model load"),
    };
    *state = LoadState::Loading;
    drop(state);

    let result = do_load(env, target, &files_dir, previous, report_status);

    let mut state = lock.lock().unwrap();
    *state = LoadState::Idle(None);
    cvar.notify_all();
    drop(state);
    result?;
    admitted_engine(env, target, &files_dir)?
        .ok_or_else(|| "Model selection changed before transcription started".into())
}

/// Weights are copied into memory, as before transcribe-cpp 0.4.1 made
/// memory mapping the default. A mapped file must never be rewritten in
/// place (SIGBUS), and reclaimed pages would turn the first dictation after
/// memory pressure into a disk read. Keep the measured behavior until mapping
/// has its own device qualification.
fn model_load_options() -> transcribe_cpp::ModelOptions {
    transcribe_cpp::ModelOptions { no_mmap: true, ..Default::default() }
}

/// Whisper Medium, Large and Turbo files are at least this large; Whisper Small is far smaller.
const LARGE_WHISPER_BYTES: u64 = 400_000_000;

/// Most threads used unless the user chooses a number, measured on a Pixel 6a. For most models four threads
/// saved about 0.1 seconds on an 11-second utterance and cost 41% more CPU time than two. Large Whisper models
/// always encode 30 seconds: for Turbo, four threads cut 37 seconds to 29 for 53% more CPU time.
fn automatic_thread_limit(arch: &str, bytes: u64) -> usize {
    if arch == "whisper" && bytes >= LARGE_WHISPER_BYTES { 4 } else { 2 }
}

/// Inference thread count: performance cores, up to `limit`.
///
/// Phone SoCs are heterogeneous: fast cores paired with slow efficiency
/// cores. ggml synchronizes all threads after each operation, so a thread
/// on a slow core stalls the whole pool, and using every core is slower
/// than using only the fast ones. Cores are classified by their maximum
/// frequency from sysfs: within 70% of the fastest core counts as fast.
/// If sysfs is unreadable, at most 2 are used.
fn automatic_threads(limit: usize) -> i32 {
    let mut freqs: Vec<u64> = Vec::new();
    for i in 0..64 {
        let path = format!("/sys/devices/system/cpu/cpu{i}/cpufreq/cpuinfo_max_freq");
        match std::fs::read_to_string(&path) {
            Ok(s) => match s.trim().parse::<u64>() {
                Ok(f) => freqs.push(f),
                Err(_) => break,
            },
            Err(_) => break,
        }
    }
    match freqs.iter().max() {
        Some(&max) if max > 0 => {
            let fast = freqs.iter().filter(|&&f| f * 10 >= max * 7).count();
            let threads = balanced_thread_count(fast, limit);
            log::info!(
                "cpu clusters {:?} kHz -> {} performance cores -> {} threads",
                freqs,
                fast,
                threads
            );
            threads as i32
        }
        _ => std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(2)
            .min(2) as i32,
    }
}

fn balanced_thread_count(performance_cores: usize, limit: usize) -> i32 {
    performance_cores.clamp(1, limit) as i32
}

/// Reads a single-value config file (trimmed); `None` if absent or empty.
fn read_config(path: &Path) -> Option<String> {
    let s = std::fs::read_to_string(path).ok()?;
    let s = s.trim();
    if s.is_empty() {
        None
    } else {
        Some(s.to_string())
    }
}

/// Finds other installed `.tzf.gz` language packs in `models/`, sorted deterministically by name.
fn discover_companion_packs(files_dir: &Path, active_path: &Path) -> Vec<(PathBuf, Vec<String>)> {
    let Ok(entries) = std::fs::read_dir(files_dir.join("models")) else {
        return Vec::new();
    };
    let mut found: Vec<(String, PathBuf, Vec<String>)> = entries
        .filter_map(|entry| entry.ok())
        .filter_map(|entry| {
            let path = entry.path();
            if path == active_path || !path.is_file() || !crate::tiny_asr::is_pack(&path) {
                return None;
            }
            let name = path.file_name()?.to_str()?.to_string();
            let langs = crate::language_selection::pack_filename_languages(&name);
            if langs.is_empty() {
                return None;
            }
            Some((name, path, langs))
        })
        .collect();
    found.sort_by(|a, b| a.0.cmp(&b.0));
    found.into_iter().map(|(_, path, langs)| (path, langs)).collect()
}

struct PackInventory {
    companions: Vec<(PathBuf, Vec<String>)>,
    detectors: Vec<(DetectorKind, PathBuf)>,
    exact: bool,
}

impl PackInventory {
    fn discover(files_dir: &Path, active: &Path, languages: &[String]) -> Self {
        Self {
            companions: if languages.len() >= 2 {
                discover_companion_packs(files_dir, active)
            } else {
                Vec::new()
            },
            detectors: detector_candidates(files_dir, true),
            exact: false,
        }
    }
}

fn same_language_order(actual: &[String], expected: &[String]) -> bool {
    use crate::language_selection::recognition_code;
    actual.len() == expected.len() && actual.iter().zip(expected).all(|(got, wanted)| {
        recognition_code(got) == recognition_code(wanted)
    })
}

/// The Android adapter must use the same short lock that writers use, in both
/// the capture and publish phases. It calls `apply` only with the current
/// revision equal to `expected`, and returns after releasing the lock.
pub(crate) trait SelectionRevisionGate {
    fn with_current<T>(
        &mut self,
        expected: u64,
        apply: impl FnOnce() -> T,
    ) -> Result<Option<T>, String>;
}

/// A prepared selection is authoritative only for its committed revision.
/// Capture under the Java selection lock. Read weights outside it.
pub(crate) struct TinyAsrLoadSnapshot {
    revision: u64,
    files_dir: PathBuf,
    languages: Vec<String>,
    inventory: PackInventory,
    inputs: Vec<PinnedPackInput>,
}

struct PinnedPackInput {
    path: PathBuf,
    file: std::fs::File,
    identity: crate::granite_acoustic::Identity,
}

impl PinnedPackInput {
    fn open(path: PathBuf) -> Option<Self> {
        let file = std::fs::File::open(&path).ok()?;
        let metadata = file.metadata().ok()?;
        if !metadata.is_file() {
            return None;
        }
        let identity = crate::granite_acoustic::Identity::new(metadata);
        Some(Self { path, file, identity })
    }

    // Both native loaders accept paths. This path remains bound to the file
    // opened under the gate, including while a writer renames the installed path.
    fn load_path(&self) -> PathBuf {
        use std::os::fd::AsRawFd;
        PathBuf::from(format!("/proc/self/fd/{}", self.file.as_raw_fd()))
    }
}

impl TinyAsrLoadSnapshot {
    /// Capture the journaled strict selection against the markers and revision
    /// already read under the gate. The format is the publisher's five-line
    /// `tinyasr_active_selection` record. Carry it across unrelated revisions
    /// only when the markers still agree and every named file has its receipt.
    pub(crate) fn capture(
        record: &str,
        committed_revision: u64,
        active: &str,
        allowed: &[String],
        files_dir: &Path,
        verify_carried: impl FnOnce(&[&str], &str) -> Result<bool, String>,
    ) -> Result<Option<Self>, String> {
        use crate::language_selection::{pack_filename_languages, parse_allowed, MAX_LOADED_PACKS};

        let invalid = || "Invalid TinyASR selection".to_string();
        if record.len() as u64 > MAX_SELECTION_RECORD_BYTES {
            return Err(invalid());
        }
        let body = record.strip_suffix('\n').ok_or_else(invalid)?;
        let mut lines = body.split('\n');
        let (Some("1"), Some(revision), Some(language_list), Some(packs), Some(detector), None) =
            (lines.next(), lines.next(), lines.next(), lines.next(), lines.next(), lines.next())
        else {
            return Err(invalid());
        };
        let parsed_revision = revision.parse::<u64>().map_err(|_| invalid())?;
        if parsed_revision == 0 || parsed_revision > committed_revision
            || parsed_revision.to_string() != revision
        {
            return Err(invalid());
        }
        let languages = parse_allowed(language_list);
        if languages.is_empty() || languages.join(",") != language_list {
            return Err(invalid());
        }
        let pack_names: Vec<_> = packs.split(',').collect();
        if pack_names.len() > MAX_LOADED_PACKS
            || pack_names.iter().enumerate().any(|(i, name)| pack_names[..i].contains(name))
        {
            return Err(invalid());
        }
        let mut packs = Vec::new();
        for name in &pack_names {
            let codes = pack_filename_languages(name);
            if codes.is_empty() {
                return Err(invalid());
            }
            packs.push((files_dir.join("models").join(name), codes));
        }
        let detectors = match (detector, languages.len()) {
            ("", 1) => Vec::new(),
            ("tinylid.bin.gz", n) if n >= 2 => {
                vec![(DetectorKind::TinyLid, files_dir.join(TINY_LID_MODEL_PATH))]
            }
            ("lang-id-voxlingua107-ecapa-Q8_0.gguf", n) if n >= 2 => {
                vec![(DetectorKind::Gguf, files_dir.join(LANGUAGE_ID_MODEL_PATH))]
            }
            _ => return Err(invalid()),
        };
        if pack_names[0] != active || languages != allowed {
            if parsed_revision < committed_revision {
                return Ok(None);
            }
            return Err(invalid());
        }
        // Only a later revision can represent an intentional deletion.
        if parsed_revision < committed_revision && !verify_carried(&pack_names, detector)? {
            return Ok(None);
        }
        let mut inputs = Vec::with_capacity(packs.len() + detectors.len());
        let mut bind = |path| -> Result<PathBuf, String> {
            let input = PinnedPackInput::open(path)
                .ok_or_else(|| "A selected TinyASR file is unavailable".to_string())?;
            let load_path = input.load_path();
            inputs.push(input);
            Ok(load_path)
        };
        let mut packs = packs.into_iter();
        let (primary, _) = packs.next().ok_or_else(invalid)?;
        bind(primary)?;
        let mut companions = Vec::new();
        for (path, codes) in packs {
            companions.push((bind(path)?, codes));
        }
        let mut detector_inputs = Vec::new();
        for (kind, path) in detectors {
            detector_inputs.push((kind, bind(path)?));
        }
        Ok(Some(Self {
            revision: committed_revision,
            files_dir: files_dir.to_path_buf(),
            languages,
            inventory: PackInventory { companions, detectors: detector_inputs, exact: true },
            inputs,
        }))
    }

    /// Returns the Ready status only after installation under the shared gate.
    /// A discarded success or error yields `None` and leaves the current engine
    /// intact. The caller can recapture when the app is ready to try again.
    fn load_and_publish(
        self,
        translate: bool,
        threads: Option<i32>,
        previous: Option<SpeechModel>,
        gate: &mut impl SelectionRevisionGate,
    ) -> Result<Option<&'static str>, String> {
        let Self { revision, files_dir, languages, inventory, inputs } = self;
        let primary = &inputs[0];
        let speech_model = reuse_or_load(
            previous,
            |model| model.source.matches_identity(&primary.path, &primary.identity),
            || {
                let weights = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    crate::tiny_asr::Model::open(&primary.load_path())
                })).map_err(|_| "model loader rejected this file".to_string())??;
                Ok::<_, String>(SpeechModel {
                    source: ModelSource { path: primary.path.clone(), identity: Some(primary.identity.clone()) },
                    weights: Weights::TinyAsr(weights),
                })
            },
        );
        let candidate = speech_model.and_then(|model| Engine::load_pack(
            model, None, &languages, translate, threads.unwrap_or_else(|| automatic_threads(2)), files_dir,
            inventory,
        ));
        let installed = publish_current_pack(revision, &inputs, candidate, gate, |engine| {
            (engine.ready_status, install_engine(engine, revision))
        })?;
        // Dropping the previous engine may free large weights. Do it after the gate is released.
        Ok(installed.map(|(status, _previous)| status))
    }
}

/// The uninstalled candidate stays outside the lock if the revision or any
/// captured file identity changed, including a companion under the same name.
fn publish_current_pack<T, U>(
    revision: u64,
    inputs: &[PinnedPackInput],
    candidate: Result<T, String>,
    gate: &mut impl SelectionRevisionGate,
    install: impl FnOnce(T) -> U,
) -> Result<Option<U>, String> {
    let mut candidate = Some(candidate);
    let outcome = gate.with_current(revision, || {
        if !inputs.iter().all(|input| input.identity.matches(&input.path)) {
            return Ok(None);
        }
        candidate.take().expect("one publication attempt").map(|model| Some(install(model)))
    })?;
    Ok(outcome.transpose()?.flatten())
}

/// Opens the companions that `plan` routes languages to, as `(language, 0 = active pack, else 1 + companion)`.
/// A companion that fails to open is left out and the plan is made again: another pack may have its languages.
fn open_companions<M>(
    mut installed: Vec<(PathBuf, Vec<String>)>,
    plan: impl Fn(&[(PathBuf, Vec<String>)]) -> Result<Vec<(String, Option<PathBuf>)>, &'static str>,
    open: impl Fn(&Path, &[String]) -> Result<M, String>,
) -> Result<(Vec<M>, Vec<(String, usize)>), String> {
    let mut opened: Vec<(PathBuf, M)> = Vec::new();
    loop {
        let planned = plan(&installed)?;
        let wanted = |path: &Path| planned.iter().any(|(_, owner)| owner.as_deref() == Some(path));
        opened.retain(|(path, _)| wanted(path));
        let next = installed.iter().position(|(path, _)| wanted(path) && !opened.iter().any(|(p, _)| p == path));
        let Some(next) = next else {
            let routes = planned.iter().map(|(language, owner)| {
                let companion = owner.as_ref().and_then(|path| opened.iter().position(|(p, _)| p == path));
                (language.clone(), companion.map_or(0, |index| index + 1))
            }).collect();
            return Ok((opened.into_iter().map(|(_, model)| model).collect(), routes));
        };
        let (path, languages) = &installed[next];
        match open(path, languages) {
            Ok(model) => opened.push((path.clone(), model)),
            Err(e) => {
                log::warn!("skipping companion pack {}: {}", path.display(), e);
                installed.remove(next);
            }
        }
    }
}

/// A multi-language choice requires a usable detector; failure must not silently enable
/// unrestricted recognition. TinyASR packs prefer the compact `tinylid.bin.gz` detector and
/// fall back to the GGUF detector when already installed. Other models use only the GGUF one,
/// as `SpokenLanguages.detectorInstalled` tells the user.
#[derive(Clone, Copy)]
enum DetectorKind { TinyLid, Gguf }

fn detector_candidates(files_dir: &Path, language_pack: bool) -> Vec<(DetectorKind, PathBuf)> {
    let mut candidates = Vec::new();
    if language_pack {
        candidates.push((DetectorKind::TinyLid, files_dir.join(TINY_LID_MODEL_PATH)));
    }
    candidates.push((DetectorKind::Gguf, files_dir.join(LANGUAGE_ID_MODEL_PATH)));
    candidates
}

fn open_detector(
    candidates: Vec<(DetectorKind, PathBuf)>,
    languages: &[String],
    threads: i32,
    exact: bool,
) -> Result<Option<LanguageDetector>, String> {
    if languages.len() < 2 {
        return Ok(None);
    }
    let mut any_present = false;
    for (kind, path) in candidates {
        if !path.is_file() {
            continue;
        }
        any_present = true;
        let opened = match kind {
            DetectorKind::TinyLid => LanguageDetector::open_tiny_lid(&path, languages, threads),
            DetectorKind::Gguf => LanguageDetector::open_transcribe_cpp(&path, languages, threads, exact),
        };
        match opened {
            Ok(detector) => return Ok(Some(detector)),
            Err(e) => log::warn!("language detector {} unavailable: {}", path.display(), e),
        }
    }
    if !any_present {
        return Err("Download the language detector or choose a single language".to_string());
    }
    Err("Language detector unavailable; download it again or choose one language".to_string())
}

const ACTIVE_TINY_ASR_SELECTION: &str = "tinyasr_active_selection";
const MAX_SELECTION_RECORD_BYTES: u64 = 1024;

struct LoadConfiguration {
    active: Option<String>,
    hint: Option<String>,
    languages: Vec<String>,
    translate: bool,
    threads: Option<i32>,
    exact: Option<TinyAsrLoadSnapshot>,
}

impl LoadConfiguration {
    fn capture(
        files_dir: &Path, revision: u64,
        verify_carried: impl FnOnce(&[&str], &str) -> Result<bool, String>,
    ) -> Result<Self, String> {
        use std::io::Read;
        let active = read_config(&files_dir.join(ACTIVE_MODEL_FILE));
        let hint = read_config(&files_dir.join(MODEL_LANGUAGE_FILE))
            .filter(|hint| !hint.eq_ignore_ascii_case("auto"));
        let language_list = read_config(&files_dir.join(MODEL_LANGUAGES_FILE));
        let languages = language_list.as_deref()
            .map(crate::language_selection::parse_allowed)
            .unwrap_or_default();
        let exact = match std::fs::File::open(files_dir.join(ACTIVE_TINY_ASR_SELECTION)) {
            Ok(file) => {
                let mut record = String::new();
                file.take(MAX_SELECTION_RECORD_BYTES + 1).read_to_string(&mut record)
                    .map_err(|_| "Cannot read TinyASR selection".to_string())?;
                let strict_languages = match (language_list.as_ref(), hint.as_ref()) {
                    (None, Some(fixed)) => std::slice::from_ref(fixed),
                    _ => &languages,
                };
                TinyAsrLoadSnapshot::capture(
                    &record, revision, active.as_deref().unwrap_or(""), strict_languages, files_dir,
                    verify_carried,
                )?
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(_) => return Err("Cannot read TinyASR selection".to_string()),
        };

        Ok(Self {
            active,
            hint,
            languages,
            translate: files_dir.join(MODEL_TRANSLATE_FILE).exists(),
            threads: read_config(&files_dir.join(MODEL_THREADS_FILE))
                .and_then(|value| value.parse::<i32>().ok())
                .filter(|&threads| threads > 0),
            exact,
        })
    }

    fn load_legacy(
        &self, env: &mut JNIEnv, target: &JObject, files_dir: &Path,
        mut previous: Option<SpeechModel>, report_status: LoadStatus,
    ) -> Result<Engine, String> {
        if let Some(name) = &self.active {
            let path = files_dir.join("models").join(name);
            report_status(env, target, &format!("Loading model {name}..."));
            match Engine::load(
                &path, self.hint.clone(), &self.languages, self.translate, self.threads,
                files_dir.to_path_buf(), previous.take(),
            ) {
                Ok(engine) => return Ok(engine),
                Err(error) => {
                    log::error!("Imported model {} failed to load: {}", path.display(), error);
                    if self.languages.len() >= 2 || error == CANARY_FLASH_LANGUAGE_REQUIRED
                        || crate::tiny_asr::is_pack(&path)
                    {
                        return Err(error);
                    }
                    report_status(env, target, &format!(
                        "Error loading {name}: {error} — using built-in model"
                    ));
                }
            }
        }

        report_status(env, target, "Checking assets...");
        let path = assets::extract_builtin_model(env, target).map_err(|error| {
            if error.to_string() == assets::MISSING_BUNDLED_MODEL_ERROR {
                "No speech model installed. Open the app to download one.".to_string()
            } else {
                format!("Asset error: {error}")
            }
        })?;
        report_status(env, target, "Loading model...");
        match Engine::load(
            &path, self.hint.clone(), &self.languages, self.translate, self.threads,
            files_dir.to_path_buf(), previous,
        ) {
            Ok(engine) => Ok(engine),
            Err(error) => {
                assets::invalidate_builtin_model(&path);
                Err(format!("Model error: {error}"))
            }
        }
    }
}

fn do_load(
    env: &mut JNIEnv, target: &JObject, files_dir: &Path, mut previous: Option<SpeechModel>,
    report_status: LoadStatus,
) -> Result<(), String> {
    for _ in 0..3 {
        let (revision, mut configuration) = with_selection_gate(
            env, target, files_dir, |revision, held| {
                let configuration = LoadConfiguration::capture(files_dir, revision, |packs, detector| {
                    held.verify_carried_selection(packs, detector)
                })?;
                Ok((revision, configuration))
            },
        )?;
        // The configuration is valid and the load reservation is held. Do
        // not release a usable engine if the selection itself cannot be read.
        let previous = previous.take().or_else(take_stale_model);
        let accepted = if let Some(snapshot) = configuration.exact.take() {
            report_status(env, target, "Loading TinyASR packs...");
            let mut gate = AndroidSelectionGate { env, target, files_dir };
            snapshot.load_and_publish(configuration.translate, configuration.threads, previous, &mut gate)?.is_some()
        } else {
            let candidate = configuration.load_legacy(env, target, files_dir, previous, report_status);
            let mut gate = AndroidSelectionGate { env, target, files_dir };
            publish_current_pack(revision, &[], candidate, &mut gate, |engine| {
                install_engine(engine, revision)
            })?.is_some()
        };
        if accepted {
            return Ok(());
        }
    }
    Err("Model selection changed during loading; try again".into())
}

fn resolve_translation(
    is_granite_llm: bool,
    translate: bool,
    supports_translate: bool,
    target_languages: &[String],
) -> (transcribe_cpp::Task, Option<String>) {
    let can_translate_to_english = supports_translate
        && (target_languages.is_empty()
            || target_languages
                .iter()
                .any(|l| l.eq_ignore_ascii_case("en")));
    if translate && can_translate_to_english {
        let target = (is_granite_llm || !target_languages.is_empty()).then(|| "en".to_string());
        (transcribe_cpp::Task::Translate, target)
    } else {
        (transcribe_cpp::Task::Transcribe, None)
    }
}

fn effective_run_language(
    is_granite_llm: bool,
    task: transcribe_cpp::Task,
    detected: Option<&str>,
    configured: Option<&str>,
) -> Option<String> {
    if is_granite_llm && task == transcribe_cpp::Task::Translate {
        None
    } else {
        detected.or(configured).map(str::to_owned)
    }
}

fn preview_language_hint(configured: Option<&str>, supported: &[String]) -> Option<String> {
    let raw = configured?.trim();
    if raw.is_empty() {
        return None;
    }
    if supported.is_empty() {
        return Some(raw.to_owned());
    }
    if let Some(exact) = supported.iter().find(|lang| lang.eq_ignore_ascii_case(raw)) {
        return Some(exact.clone());
    }
    let primary = raw.split(['-', '_']).next().unwrap_or("");
    supported
        .iter()
        .find(|lang| lang.eq_ignore_ascii_case(primary))
        .cloned()
}

#[cfg(test)]
mod tests {
    use super::{
        automatic_thread_limit, balanced_thread_count, effective_run_language, open_companions, preview_language_hint,
        resolve_translation, spoken_label, without_added_silence, TinyAsrLanguageHistory, TranscriptionJob,
        TINY_LID_MIN_SAMPLES,
    };
    use transcribe_cpp::Task;
    use std::path::PathBuf;

    #[derive(Clone, Default)]
    struct TestSelectionGate(std::sync::Arc<std::sync::Mutex<u64>>);

    impl super::SelectionRevisionGate for TestSelectionGate {
        fn with_current<T>(
            &mut self,
            expected: u64,
            apply: impl FnOnce() -> T,
        ) -> Result<Option<T>, String> {
            let held = self.0.lock().unwrap();
            Ok((*held == expected).then(apply))
        }
    }

    struct SelectionFiles(PathBuf);

    impl SelectionFiles {
        fn new() -> Self {
            use std::{fs, time::SystemTime};
            let dir = std::env::temp_dir().join(format!(
                "speech-pack-selection-{}-{}",
                std::process::id(),
                SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
            ));
            fs::create_dir(&dir).unwrap();
            fs::create_dir(dir.join("models")).unwrap();
            fs::create_dir(dir.join("aux-models")).unwrap();
            Self(dir)
        }

        fn put(&self, name: &str, data: &[u8]) -> PathBuf {
            let path = self.0.join(name);
            std::fs::write(&path, data).unwrap();
            path
        }
    }

    impl Drop for SelectionFiles {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn unexpected_receipt_check(_: &[&str], _: &str) -> Result<bool, String> {
        panic!("receipt check outside a carried TinyASR selection");
    }

    #[test]
    fn reload_keeps_compatible_weights_and_drops_changed_weights_before_opening() {
        use super::reuse_or_load;
        use std::sync::Arc;

        let original = Arc::new("original weights");
        let observed = Arc::downgrade(&original);
        let reused = reuse_or_load(Some(original), |_| true, || -> Result<_, ()> {
            panic!("opened weights for an unchanged model");
        }).unwrap();
        assert!(Arc::ptr_eq(&observed.upgrade().unwrap(), &reused));

        let replacement = reuse_or_load(Some(reused), |_| false, || {
            assert!(observed.upgrade().is_none());
            Ok::<_, ()>(Arc::new("replacement weights"))
        }).unwrap();
        assert_eq!(*replacement, "replacement weights");
    }

    #[test]
    #[ignore = "requires a local whisper-base.en GGUF fixture"]
    fn stale_gguf_recovers_idle_weights_and_preserves_a_pinned_request() {
        use super::{current_engine, get_engine, install_engine, take_stale_model, Engine, RecognitionRequest};
        use std::{os::unix::fs::symlink, sync::Arc};

        let files = SelectionFiles::new();
        let path = files.0.join("models/whisper-base.en.gguf");
        symlink(std::env::var_os("OSTT_GGUF_TEST_MODEL").unwrap(), &path).unwrap();
        let load = |previous| Engine::load(&path, None, &[], false, Some(2), files.0.clone(), previous).unwrap();

        assert!(install_engine(load(None), 10).is_none());
        assert!(current_engine(11).is_none());
        let first = Arc::downgrade(&get_engine().unwrap());
        let reusable = take_stale_model().expect("an idle stale engine should hand off its weights");
        assert!(first.upgrade().is_none());
        let identity = reusable.source.identity.as_ref().unwrap().request_key();
        assert!(install_engine(load(Some(reusable)), 11).is_none());

        let (pinned, _) = current_engine(11).unwrap();
        assert!(current_engine(12).is_none());
        assert!(take_stale_model().is_none(), "do not take weights from a request pin");
        assert!(get_engine().is_none());
        let request = RecognitionRequest {
            language: Some("en".into()),
            model_identity: Some(format!("11|{identity}")),
            ..Default::default()
        };
        assert!(pinned.lock().unwrap().begin_request_transcription(&request).is_ok());
    }

    #[test]
    fn unrelated_revision_keeps_only_the_receipted_tiny_asr_routes() {
        use super::{LoadConfiguration, ACTIVE_MODEL_FILE, ACTIVE_TINY_ASR_SELECTION,
            MODEL_LANGUAGES_FILE, TINY_LID_MODEL_PATH};
        let files = SelectionFiles::new();
        let primary = "fr-de.tzf.gz";
        let companion = "en-ru-uk.tzf.gz";
        files.put(ACTIVE_MODEL_FILE, primary.as_bytes());
        files.put(MODEL_LANGUAGES_FILE, b"de,en");
        files.put(ACTIVE_TINY_ASR_SELECTION,
            format!("1\n5\nde,en\n{primary},{companion}\ntinylid.bin.gz\n").as_bytes());
        files.put(&format!("models/{primary}"), b"German");
        let selected = files.put(&format!("models/{companion}"), b"Selected English");
        files.put(TINY_LID_MODEL_PATH, b"Selected detector");
        let alternative = files.put("models/en-es-it-pt.tzf.gz", b"Unreceipted English");
        let verify = |packs: &[&str], detector: &str| {
            assert_eq!(packs, [primary, companion]);
            assert_eq!(detector, "tinylid.bin.gz");
            Ok(true)
        };

        // Legacy discovery would prefer the lexically earlier English pack.
        let legacy = super::discover_companion_packs(&files.0, &files.0.join("models").join(primary));
        assert_eq!(legacy[0].0, alternative);
        let exact = LoadConfiguration::capture(&files.0, 6, verify).unwrap().exact.unwrap();
        assert_eq!(exact.revision, 6);
        assert_eq!(exact.languages, ["de", "en"]);
        assert_eq!(exact.inputs[1].path, selected);
        assert_eq!(exact.inputs[2].path, files.0.join(TINY_LID_MODEL_PATH));

        std::fs::remove_file(&selected).unwrap();
        let removed = LoadConfiguration::capture(&files.0, 7, |packs, detector| {
            verify(packs, detector)?;
            Ok(selected.exists())
        }).unwrap();
        assert!(removed.exact.is_none());
        assert!(LoadConfiguration::capture(&files.0, 5, unexpected_receipt_check).is_err());
        // Receipt acceptance alone still cannot open a missing file.
        assert!(LoadConfiguration::capture(&files.0, 7, verify).is_err());
        files.put(&format!("models/{companion}"), b"Unreceipted replacement");
        let unverified = LoadConfiguration::capture(&files.0, 8, |packs, detector| {
            verify(packs, detector)?;
            Err("Missing companion receipt".into())
        });
        assert!(matches!(unverified, Err(error) if error == "Missing companion receipt"));

        files.put(MODEL_LANGUAGES_FILE, b"en,de");
        let changed = LoadConfiguration::capture(&files.0, 9, unexpected_receipt_check).unwrap();
        assert!(changed.exact.is_none());
    }

    #[test]
    fn a_single_pack_publication_captures_the_fixed_language_without_a_list() {
        use super::{LoadConfiguration, ACTIVE_MODEL_FILE, ACTIVE_TINY_ASR_SELECTION, MODEL_LANGUAGE_FILE};
        let files = SelectionFiles::new();
        let primary = "en-es-it-pt.tzf.gz";
        files.put(ACTIVE_MODEL_FILE, primary.as_bytes());
        files.put(MODEL_LANGUAGE_FILE, b"en");
        files.put(ACTIVE_TINY_ASR_SELECTION, format!("1\n5\nen\n{primary}\n\n").as_bytes());
        files.put(&format!("models/{primary}"), b"primary");

        let configuration = LoadConfiguration::capture(&files.0, 5, unexpected_receipt_check).unwrap();
        assert!(configuration.languages.is_empty());
        assert_eq!(configuration.hint.as_deref(), Some("en"));
        let exact = configuration.exact.unwrap();
        assert_eq!(exact.languages, ["en"]);
        assert!(exact.inventory.detectors.is_empty());
    }

    #[test]
    fn exact_pack_snapshot_requires_matching_markers_and_pins_only_named_files() {
        use super::{TinyAsrLoadSnapshot, TINY_LID_MODEL_PATH};
        let files = SelectionFiles::new();
        let en = "en-es-it-pt.tzf.gz";
        let fr_de = "fr-de.tzf.gz";
        let languages = ["en", "de"].map(String::from);
        let record = format!("1\n5\nen,de\n{en},{fr_de}\ntinylid.bin.gz\n");
        assert!(TinyAsrLoadSnapshot::capture(&record, 6, fr_de, &languages, &files.0, unexpected_receipt_check).unwrap().is_none());
        assert!(TinyAsrLoadSnapshot::capture(&record, 4, en, &languages, &files.0, unexpected_receipt_check).is_err());
        assert!(TinyAsrLoadSnapshot::capture(&record, 5, en, &languages, &files.0, unexpected_receipt_check).is_err());

        let primary = files.put(&format!("models/{en}"), b"primary");
        let companion = files.put(&format!("models/{fr_de}"), b"companion");
        let detector = files.put(TINY_LID_MODEL_PATH, b"detector");
        files.put("models/de.tzf.gz", b"unrelated pack");
        let snapshot = TinyAsrLoadSnapshot::capture(&record, 5, en, &languages, &files.0, unexpected_receipt_check).unwrap().unwrap();
        assert_eq!(snapshot.languages, languages);
        assert_eq!(snapshot.inventory.companions.len(), 1);
        assert_eq!(snapshot.inputs[0].path, primary);
        assert_eq!(snapshot.inputs[1].path, companion);
        assert_eq!(snapshot.inputs[2].path, detector);
        assert_eq!(snapshot.inventory.companions[0].0, snapshot.inputs[1].load_path());
        assert_eq!(snapshot.inventory.detectors[0].1, snapshot.inputs[2].load_path());
        assert!(snapshot.inventory.exact);
        assert_eq!(snapshot.inputs.len(), 3);

        for malformed in [
            record.trim_end_matches('\n').to_string(),
            record.replace("en,de", "en,de,de"),
            record.replace("en,de", "de,en"),
            record.replace(fr_de, &format!("{en},{fr_de}")),
            record.replace(fr_de, "../outside.tzf.gz"),
            record.replace("tinylid.bin.gz", ""),
            record.replace("tinylid.bin.gz", "other.bin.gz"),
            format!("{record}supplement\n"),
        ] {
            assert!(TinyAsrLoadSnapshot::capture(&malformed, 5, en, &languages, &files.0, unexpected_receipt_check).is_err());
        }
        let one = format!("1\n5\nen\n{en}\n\n");
        assert!(TinyAsrLoadSnapshot::capture(&one, 5, en, &languages[..1], &files.0, unexpected_receipt_check)
            .unwrap().unwrap().inventory.detectors.is_empty());
    }

    #[test]
    fn a_same_primary_pack_change_during_load_cannot_publish() {
        use super::{publish_current_pack, TinyAsrLoadSnapshot, TINY_LID_MODEL_PATH};
        use crate::granite_acoustic::ModelFile;
        use std::{fs, sync::mpsc, thread, time::Duration};

        let files = SelectionFiles::new();
        let en = "en-es-it-pt.tzf.gz";
        let fr_de = "fr-de.tzf.gz";
        let languages = ["en", "de"].map(String::from);
        let record = |revision| format!("1\n{revision}\nen,de\n{en},{fr_de}\ntinylid.bin.gz\n");
        let primary = files.put(&format!("models/{en}"), b"primary");
        let companion = files.put(&format!("models/{fr_de}"), b"old pack");
        files.put(TINY_LID_MODEL_PATH, b"detector");
        let replacement = files.put("replacement", b"new pack");
        let primary_unchanged = ModelFile::snapshot(&primary).unwrap().identity;
        let mut gate = TestSelectionGate::default();
        *gate.0.lock().unwrap() = 5;
        let mut worker_gate = gate.clone();
        let snapshot = {
            let held = gate.0.lock().unwrap();
            TinyAsrLoadSnapshot::capture(&record(*held), *held, en, &languages, &files.0, unexpected_receipt_check)
                .unwrap().unwrap()
        };
        let (loaded, at_pause) = mpsc::sync_channel(0);
        let (resume, after_write) = mpsc::sync_channel(0);
        let worker = thread::spawn(move || {
            // The decoder has read the old companion and is paused before the engine swap.
            let companion = &snapshot.inputs[1];
            let decoded = fs::read(companion.load_path()).unwrap();
            assert_eq!(decoded, b"old pack");
            loaded.send(()).unwrap();
            after_write.recv_timeout(Duration::from_secs(5)).unwrap();
            assert_eq!(fs::read(&companion.path).unwrap(), b"new pack");
            assert_eq!(fs::read(companion.load_path()).unwrap(), b"old pack");
            let discarded = publish_current_pack(
                snapshot.revision, &snapshot.inputs, Ok(decoded), &mut worker_gate,
                |_| panic!("installed an engine for an obsolete companion"),
            ).unwrap();
            assert_eq!(discarded, None::<()>);
            assert_eq!(publish_current_pack(
                snapshot.revision, &snapshot.inputs, Err::<(), _>("obsolete model error".into()),
                &mut worker_gate, |_| panic!("installed an obsolete failure"),
            ).unwrap(), None::<()>);
        });
        at_pause.recv_timeout(Duration::from_secs(5)).unwrap();
        {
            let mut held = gate.0.lock().unwrap();
            fs::rename(replacement, &companion).unwrap();
            *held = 6;
        }
        resume.send(()).unwrap();
        worker.join().unwrap();
        assert!(primary_unchanged.matches(&primary));

        let current = {
            let held = gate.0.lock().unwrap();
            TinyAsrLoadSnapshot::capture(&record(*held), *held, en, &languages, &files.0, unexpected_receipt_check)
                .unwrap().unwrap()
        };
        let fresh = fs::read(&companion).unwrap();
        assert_eq!(publish_current_pack(current.revision, &current.inputs, Ok(fresh), &mut gate,
            |weights| weights).unwrap().unwrap(), b"new pack");

        let replaced_again = files.put("replacement-again", b"bad pack");
        fs::rename(replaced_again, &companion).unwrap();
        assert_eq!(publish_current_pack(
            current.revision, &current.inputs, Ok(()), &mut gate,
            |_| panic!("installed an engine after an uncoordinated file replacement"),
        ).unwrap(), None::<()>);
    }

    #[test]
    #[ignore = "requires pinned en-es-it-pt.tzf.gz, fr-de.tzf.gz and tinylid.bin.gz fixtures"]
    fn exact_pack_load_routes_english_and_german_with_the_pinned_detector() {
        use super::{get_engine, reset, TinyAsrLoadSnapshot, TINY_LID_MODEL_PATH};
        use std::fs;
        let files = SelectionFiles::new();
        let packs_dir = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_PACKS").unwrap());
        for name in ["en-es-it-pt.tzf.gz", "fr-de.tzf.gz"] {
            fs::copy(packs_dir.join(name), files.0.join("models").join(name)).unwrap();
        }
        let tiny_lid = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_TINYLID").unwrap());
        fs::copy(tiny_lid, files.0.join(TINY_LID_MODEL_PATH)).unwrap();

        let mut gate = TestSelectionGate::default();
        *gate.0.lock().unwrap() = 3;
        let languages = ["en", "de"].map(String::from);
        let capture = || TinyAsrLoadSnapshot::capture(
            "1\n3\nen,de\nen-es-it-pt.tzf.gz,fr-de.tzf.gz\ntinylid.bin.gz\n",
            3, "en-es-it-pt.tzf.gz", &languages, &files.0, unexpected_receipt_check,
        ).unwrap().unwrap();
        assert_eq!(capture().load_and_publish(false, Some(2), None, &mut gate).unwrap(), Some("Ready"));
        let installed = get_engine().unwrap();
        {
            let engine = installed.lock().unwrap();
            assert_eq!(engine.pack_routes, [("en".to_string(), 0), ("de".to_string(), 1)]);
            assert_eq!(engine.detector.as_ref().unwrap().allowed, languages);
            assert!(super::current_engine(4).is_none());
            assert!(std::sync::Arc::ptr_eq(&installed, &super::current_engine(3).unwrap().0));
            let identity = engine.speech_model.source.identity.as_ref().unwrap().request_key();
            let mut request = super::RecognitionRequest {
                language: Some("de".into()),
                model_identity: Some(format!("2|{identity}")),
                ..Default::default()
            };
            assert!(engine.begin_request_transcription(&request).is_err());
            request.model_identity = Some(format!("3|{identity}"));
            assert!(engine.begin_request_transcription(&request).is_ok());
        }
        files.put("models/fr-de.tzf.gz", b"damaged");
        assert!(capture().load_and_publish(false, Some(2), None, &mut gate).is_err());
        assert!(std::sync::Arc::ptr_eq(&installed, &get_engine().unwrap()));

        *gate.0.lock().unwrap() = 4;
        files.put(super::ACTIVE_MODEL_FILE, b"en-es-it-pt.tzf.gz");
        files.put(super::MODEL_LANGUAGE_FILE, b"en");
        files.put(super::ACTIVE_TINY_ASR_SELECTION, b"1\n4\nen\nen-es-it-pt.tzf.gz\n\n");
        let selection = super::LoadConfiguration::capture(&files.0, 4, unexpected_receipt_check).unwrap().exact.unwrap();
        drop(installed);
        let reusable = super::take_stale_model().unwrap();
        assert!(selection.inputs[0].identity.matches(&reusable.source.path));
        assert_eq!(selection.load_and_publish(false, Some(2), Some(reusable), &mut gate).unwrap(), Some("Ready"));
        assert!(super::current_engine(3).is_none());
        let now = super::current_engine(4).unwrap().0;
        let engine = now.lock().unwrap();
        assert_eq!(engine.pack_routes, [("en".to_string(), 0)]);
        assert!(engine.detector.is_none());
        reset();
    }

    #[test]
    fn silence_added_for_the_recognizer_is_not_speech_to_detect() {
        let mut clip = vec![0.1f32; 4_800];
        clip[2_000] = 0.0;
        crate::audio_finalization::append_final_decode_silence(&mut clip);
        assert!(clip.len() >= TINY_LID_MIN_SAMPLES);
        assert_eq!(without_added_silence(&clip).len(), 4_800);
        assert!(without_added_silence(&[0.0; 10]).is_empty());
    }

    fn tiny_asr_route_fixture(files: &SelectionFiles, allowed: &[&str]) -> super::Engine {
        use super::{DetectorKind, Engine, PackInventory, SpeechModel};
        let packs = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_PACKS").unwrap());
        let detector = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_TINYLID").unwrap());
        let en = (packs.join("en-es-it-pt.tzf.gz"), ["en", "es", "it", "pt"]);
        let de = (packs.join("fr-de.tzf.gz"), ["fr", "de"]);
        let (primary, companion) = if allowed[0] == "en" {
            (en.0, (de.0, de.1.map(str::to_owned).to_vec()))
        } else {
            (de.0, (en.0, en.1.map(str::to_owned).to_vec()))
        };
        let inventory = PackInventory {
            companions: if allowed.len() > 1 { vec![companion] } else { Vec::new() },
            detectors: vec![(DetectorKind::TinyLid, detector)],
            exact: true,
        };
        let languages = allowed.iter().map(|language| (*language).to_owned()).collect::<Vec<_>>();
        Engine::load_pack(SpeechModel::open(&primary, None, None).unwrap(), None, &languages,
            false, 2, files.0.clone(), inventory).unwrap()
    }

    fn tiny_asr_recording(name: &str) -> Vec<f32> {
        let fixtures = PathBuf::from(std::env::var_os("OSTT_TINY_ASR_TEST_AUDIO").unwrap());
        let wav = std::fs::read(fixtures.join(format!("{name}.wav"))).unwrap();
        assert_eq!(&wav[..4], b"RIFF");
        assert_eq!(&wav[8..16], b"WAVEfmt ");
        assert_eq!(&wav[20..28], &[1, 0, 1, 0, 128, 62, 0, 0]); // 16 kHz, mono, PCM.
        assert_eq!(&wav[34..40], b"\x10\x00data"); // 16-bit samples.
        wav[44..].chunks_exact(2)
            .map(|pair| f32::from(i16::from_le_bytes([pair[0], pair[1]])) / 32_768.0)
            .collect()
    }

    #[test]
    fn tiny_asr_language_history_keeps_brief_speech_and_rejects_weak_switches() {
        let allowed = ["en".to_owned(), "de".to_owned()];
        let mut history = TinyAsrLanguageHistory::default();
        let observe = |history: &mut TinyAsrLanguageHistory, en, de, seconds: usize| {
            history.observe(&allowed, &[("en".into(), en), ("de".into(), de)], 5.0, seconds * 16_000);
        };

        observe(&mut history, 0.02, 0.94, 3);
        history.observe(&allowed, &[], 5.0, 5_000);
        assert_eq!(history.label.as_deref(), Some("de"));
        observe(&mut history, 0.55, 0.14, 2);
        assert_eq!(history.label.as_deref(), Some("de"));

        // Sustained, credible evidence can correct the brief opening even
        // when the new language leads by less than the usual 5x margin.
        observe(&mut history, 0.61, 0.32, 5);
        assert_eq!(history.label.as_deref(), Some("en"));
        observe(&mut history, 0.01, 0.30, 5);
        assert_eq!(history.label.as_deref(), Some("en"));
        observe(&mut history, 0.02, 0.80, 2);
        assert_eq!(history.label.as_deref(), Some("de"));
        observe(&mut history, 0.61, 0.32, 5);
        assert_eq!(history.label.as_deref(), Some("en"));
    }

    #[test]
    #[ignore = "needs real TinyASR packs, TinyLid and mono fixtures via OSTT_TINY_ASR_TEST_* variables"]
    fn tiny_asr_requests_isolate_language_history() {
        use crate::transcript_cleanup::OutputLanguage;
        let files = SelectionFiles::new();
        let en = tiny_asr_recording("english");
        let de = tiny_asr_recording("german");
        let en = &en[..16_000 * 5];
        let de = &de[..16_000 * 5];
        for allowed in [["en", "de"], ["de", "en"]] {
            let mut engine = tiny_asr_route_fixture(&files, &allowed);
            let english = (en, de, "en", OutputLanguage::English);
            let german = (de, en, "de", OutputLanguage::Other);
            let cases = if allowed[0] == "en" { [german, english] } else { [english, german] };
            for (audio, probe, language, output) in cases {
                let mut job = engine.begin_transcription();
                assert!(job.tiny_asr_language.label.is_none());
                engine.probe(&job, &mut probe.to_vec()).unwrap();
                assert!(engine.detector.as_ref().unwrap().previous.is_none());
                engine.transcribe_into(&mut job, audio, true).unwrap();
                assert_eq!(job.tiny_asr_language.label.as_deref(), Some(language));
                assert_eq!(job.output_language, output);
                assert!(job.finish().split_whitespace().count() > 2);
            }
            let (second, language) = if allowed[0] == "en" { (de, "de") } else { (en, "en") };
            let word = &second[12_000..18_000];
            let phrase = &second[..48_000];
            let detector = engine.detector.as_mut().unwrap();
            let mut short_history = TinyAsrLanguageHistory::default();
            let routes = detector.routing_languages(&[word, phrase, word], &mut short_history);
            assert_eq!(routes, [language; 3]);
            if allowed[0] == "de" {
                // An English fragment after a German request can beat the
                // first configured language in its own new request.
                let mut brief = engine.begin_transcription();
                engine.transcribe_into(&mut brief, &en[..16_000 * 3], true).unwrap();
                assert_eq!(brief.output_language, OutputLanguage::English);
                assert_eq!(brief.tiny_asr_language.label.as_deref(), Some("en"));
                assert!(!brief.finish().is_empty());
            }
        }

        let mut both = tiny_asr_route_fixture(&files, &["en", "de"]);
        let detector = both.detector.as_mut().unwrap();
        let mut history = TinyAsrLanguageHistory::default();
        let quiet = vec![0.0; 32_000];
        assert_eq!(detector.routing_languages(&[de, &quiet, &en[9_920..41_920]], &mut history), ["de", "de", "en"]);

        let mut fixed = tiny_asr_route_fixture(&files, &["de"]);
        let mut request = both.begin_job(&[], Some("de"));
        let mut sole = fixed.begin_transcription();
        both.transcribe_into(&mut request, de, true).unwrap();
        fixed.transcribe_into(&mut sole, de, true).unwrap();
        assert!(request.tiny_asr_language.label.is_none());
        assert_eq!(request.finish(), sole.finish());
    }

    #[test]
    #[ignore = "needs real TinyASR packs, TinyLid and mono fixtures via OSTT_TINY_ASR_TEST_* variables"]
    fn tiny_asr_failed_preparation_keeps_the_last_successful_window() {
        let files = SelectionFiles::new();
        let mut engine = tiny_asr_route_fixture(&files, &["en", "de"]);
        let english = tiny_asr_recording("english");
        let german = tiny_asr_recording("german");
        let english = &english[..80_000];
        let german = &german[..80_000];
        let mut job = engine.begin_transcription();
        engine.prepare_complete_window(&mut job, english.to_vec()).unwrap();
        assert_eq!(job.tiny_asr_language.label.as_deref(), Some("en"));
        let prepared = job.prepared_text.clone();
        assert!(prepared.contains("knows for certain"), "{prepared}");

        // Remove the German route after admission. The real decoder reaches
        // the English primary and rejects the detector's German selection.
        let routes = std::mem::take(&mut engine.pack_routes);
        let companions = std::mem::take(&mut engine.pack_companions);
        let error = engine.prepare_complete_window(&mut job, german.to_vec()).unwrap_err();
        assert!(error.contains("de"), "{error}");
        assert_eq!(job.prepared_windows, 1);
        assert_eq!(job.prepared_text, prepared);
        assert_eq!(job.tiny_asr_language.label.as_deref(), Some("en"));

        engine.pack_routes = routes;
        engine.pack_companions = companions;
        engine.prepare_complete_window(&mut job, german.to_vec()).unwrap();
        assert_eq!(job.prepared_windows, 2);
        assert!(job.prepared_text.contains("Legierungen"), "{}", job.prepared_text);
        assert_eq!(job.tiny_asr_language.label.as_deref(), Some("de"));
    }

    #[test]
    #[ignore = "needs real TinyASR packs, TinyLid and mixed fixtures via OSTT_TINY_ASR_TEST_* variables"]
    fn tiny_asr_mixed_routes_match_prepared_and_file_windows() {
        use crate::transcript_cleanup::OutputLanguage;
        let files = SelectionFiles::new();
        let samples = tiny_asr_recording("mixed-en-first");
        let mut engine = tiny_asr_route_fixture(&files, &["en", "de"]);
        let windows = crate::long_audio::windows(&samples, engine.file_window_limit());
        assert!(windows.len() > 1);

        let mut fresh = engine.begin_transcription();
        engine.transcribe_into(&mut fresh, &samples, true).unwrap();
        assert_eq!(fresh.output_language, OutputLanguage::Other);
        let expected = fresh.finish();
        for passage in ["no one knows for certain", "fielen die Alliierten", "dust storms"] {
            assert!(expected.contains(passage), "dropped a passage from the mixed recording: {passage}");
        }

        let mut prepared = engine.begin_transcription();
        let mut file = engine.begin_transcription();
        let mut assembled = String::new();
        for (index, window) in windows.iter().enumerate() {
            let intermediate = index + 1 < windows.len();
            let audio = &samples[window.clone()];
            if intermediate {
                engine.prepare_complete_window(&mut prepared, audio.to_vec()).unwrap();
            }
            engine.decode_window(&mut file, audio, intermediate, &mut assembled).unwrap();
        }
        engine.transcribe_into(&mut prepared, &samples, true).unwrap();
        assert_eq!(prepared.finish(), expected);
        assert_eq!(super::Engine::finish_file_job(file, assembled), expected);
    }

    #[test]
    fn a_damaged_companion_leaves_its_languages_to_another_pack() {
        let list = |codes: &[&str]| codes.iter().map(|c| c.to_string()).collect::<Vec<_>>();
        let installed = vec![
            (PathBuf::from("en-es-it-pt.tzf.gz"), list(&["en", "es", "it", "pt"])),
            (PathBuf::from("en-ru-uk.tzf.gz"), list(&["en", "ru", "uk"])),
        ];
        let route = |broken: &[&str]| {
            open_companions(
                installed.clone(),
                |packs| crate::language_selection::plan_pack_routes(
                    &list(&["pl", "cs", "sk"]), packs, &list(&["sk", "en"]), None, 4),
                |path, _| match path.to_str().unwrap() {
                    name if broken.contains(&name) => Err("damaged".to_string()),
                    name => Ok(name.to_string()),
                },
            ).unwrap()
        };
        let sk_en = |pack| vec![("sk".to_string(), 0), ("en".to_string(), pack)];
        assert_eq!(route(&[]), (list(&["en-es-it-pt.tzf.gz"]), sk_en(1)));
        assert_eq!(route(&["en-es-it-pt.tzf.gz"]), (list(&["en-ru-uk.tzf.gz"]), sk_en(1)));
        assert_eq!(route(&["en-es-it-pt.tzf.gz", "en-ru-uk.tzf.gz"]), (vec![], vec![("sk".to_string(), 0)]));
    }

    #[test]
    fn an_unsure_detector_keeps_the_previous_language() {
        let allowed = ["sk", "en"].map(String::from);
        let heard = |previous, sk, en| spoken_label(&allowed, previous, &[("sk".into(), sk), ("en".into(), en)], 5.0);
        // Nothing heard before: the likeliest, however close.
        assert_eq!(heard(None, 0.49, 0.51), Some("en"));
        // A close call keeps the language, a clear one changes it, in both directions.
        assert_eq!(heard(Some("sk"), 0.2, 0.8), Some("sk"));
        assert_eq!(heard(Some("sk"), 0.1, 0.9), Some("en"));
        assert_eq!(heard(Some("en"), 0.8, 0.2), Some("en"));
        assert_eq!(heard(Some("en"), 0.9, 0.1), Some("sk"));
        // Certainty changes it even when the previous language got no share at all.
        assert_eq!(heard(Some("sk"), 0.0, 1.0), Some("en"));
        // No usable answer, or only about other languages.
        assert_eq!(spoken_label(&allowed, Some("en"), &[], 5.0), None);
        assert_eq!(spoken_label(&allowed, Some("en"), &[("cs".into(), 0.9)], 5.0), None);
        assert_eq!(heard(Some("en"), f32::NAN, f32::NAN), None);
    }

    #[test]
    fn preview_language_hint_normalizes_regional_tags_to_supported_codes() {
        let supported: Vec<String> = ["en", "de", "es", "fr", "pt"].map(String::from).into();
        assert_eq!(preview_language_hint(Some("es-ES"), &supported), Some("es".into()));
        assert_eq!(preview_language_hint(Some("en-GB"), &supported), Some("en".into()));
        assert_eq!(preview_language_hint(Some("pt-BR"), &supported), Some("pt".into()));
        assert_eq!(preview_language_hint(Some("de"), &supported), Some("de".into()));
        assert_eq!(preview_language_hint(Some("ja"), &supported), None);
        assert_eq!(preview_language_hint(None, &supported), None);
    }

    #[test]
    #[ignore = "requires the catalogued Nemotron Unified Q4 model in OSTT_PREVIEW_TEST_MODEL"]
    fn paced_keyboard_preview_yields_to_the_unchanged_final() {
        use super::{Engine, INFERENCE_GATE};
        use crate::background_chunking::CaptureBuffer;
        use crate::ime_preview::Preview;
        use std::path::PathBuf;
        use std::sync::{mpsc, Arc, Mutex};
        use std::thread;
        use std::time::Duration;

        let model = PathBuf::from(std::env::var_os("OSTT_PREVIEW_TEST_MODEL").unwrap());
        let mut engine = Engine::load(
            &model, Some("en".to_owned()), &[], false, Some(4),
            PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures"), None,
        ).unwrap();
        let fixture = include_bytes!("../app/src/main/assets/bench.wav");
        let pcm_start = fixture.windows(4).position(|bytes| bytes == b"data").unwrap() + 8;
        let audio: Vec<_> = fixture[pcm_start..].chunks_exact(2)
            .map(|pair| i16::from_le_bytes([pair[0], pair[1]]) as f32 / 32_768.0)
            .collect();
        let baseline = engine.transcribe(audio.clone()).unwrap();
        assert!(!baseline.is_empty());

        let capture = Arc::new(Mutex::new(CaptureBuffer::default()));
        let preview = Arc::new(Preview::default());
        let config = engine.keyboard_preview_model().unwrap();
        let (updates, received) = mpsc::channel();
        let worker_capture = capture.clone();
        let worker_preview = preview.clone();
        let worker = thread::spawn(move || {
            worker_preview.run(&worker_capture, config, |_, text| {
                if !text.is_empty() {
                    let _ = updates.send(text.to_owned());
                }
            })
        });
        for (index, chunk) in audio[..51_200].chunks(3200).enumerate() {
            let mut capture = capture.lock().unwrap();
            capture.push(chunk);
            if index == 2 {
                preview.note_speech(capture.total_samples());
            }
            drop(capture);
            thread::sleep(Duration::from_millis(200));
        }
        let shown = received.recv_timeout(Duration::from_secs(8)).expect("native preview produced no text");
        assert!(shown.split_whitespace().count() >= 3);

        // Once the bounded preview finishes or is revoked, final transcription
        // acquires admission cleanly and matches the final-only baseline.
        let permit = INFERENCE_GATE.acquire(true);
        capture.lock().unwrap().push(&audio[51_200..]);
        let retained = capture.lock().unwrap().take_tail();
        assert_eq!(retained, audio);
        let final_text = engine.transcribe(retained).unwrap();
        drop(permit);
        assert!(worker.join().unwrap());
        assert!(received.try_recv().is_err(), "bounded preview should emit at most one update");
        assert_eq!(final_text, baseline);
    }

    #[test]
    fn transcripts_are_clean_unless_exact_words_are_wanted() {
        use transcribe_cpp::TranscriptStyle::{Clean, Default, Verbatim};
        assert!(matches!(super::transcript_style(true, false), Clean));
        assert!(matches!(super::transcript_style(true, true), Verbatim));
        assert!(matches!(super::transcript_style(false, false), Default));
        assert!(matches!(super::transcript_style(false, true), Default));
    }

    #[test]
    fn only_a_stable_selected_model_can_reuse_weights() {
        use super::ModelSource;
        use crate::granite_acoustic::ModelFile;
        use std::{fs, time::SystemTime};

        let dir = std::env::temp_dir().join(format!(
            "speech-reload-{}-{}",
            std::process::id(),
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("selected.gguf");
        let alias = dir.join("other.gguf");
        fs::write(&path, b"old").unwrap();
        fs::hard_link(&path, &alias).unwrap();
        let file = ModelFile::snapshot(&path);
        let source = ModelSource::after_load(&path, file.as_ref());
        let admitted = file.as_ref().unwrap().identity.request_key();
        assert!(source.accepts_identity(Some(&admitted)));
        assert!(!source.accepts_identity(None));
        assert!(source.matches(&path, ModelFile::snapshot(&path).as_ref()));
        assert!(!source.matches(&alias, ModelFile::snapshot(&alias).as_ref()));
        assert!(!source.matches(&path, None));
        assert!(!ModelSource::after_load(&path, None).matches(&path, file.as_ref()));

        // Atomic replacement, even with the same length and an open old handle.
        let staged = dir.join("staged.gguf");
        fs::write(&staged, b"new").unwrap();
        fs::rename(staged, &path).unwrap();
        let replaced = ModelFile::snapshot(&path);
        let replacement = ModelSource::after_load(&path, replaced.as_ref());
        assert!(!replacement.accepts_identity(Some(&admitted)));
        assert!(!source.matches(&path, replaced.as_ref()));
        assert!(!source.matches(&path, file.as_ref()));
        let raced = ModelSource::after_load(&path, file.as_ref());
        assert!(!raced.matches(&path, replaced.as_ref()));

        // In-place edits change the metadata even if the inode is unchanged.
        let source = ModelSource::after_load(&path, replaced.as_ref());
        fs::write(&path, b"edit").unwrap();
        assert!(!source.matches(&path, ModelFile::snapshot(&path).as_ref()));
        fs::remove_dir_all(dir).unwrap();
        assert!(!source.matches(&path, replaced.as_ref()));
    }

    #[test]
    fn translation_contract_matches_whisper_canary_parakeet_and_granite() {
        let targets = |list: &[&str]| list.iter().map(|s| (*s).to_string()).collect::<Vec<_>>();
        // Whisper multilingual: implicit English target (empty list) keeps target_language None.
        assert_eq!(resolve_translation(false, true, true, &[]), (Task::Translate, None));
        assert_eq!(effective_run_language(false, Task::Translate, None, Some("de")), Some("de".into()));
        // Parakeet / Whisper .en: unsupported translate falls back to Transcribe with no target.
        assert_eq!(resolve_translation(false, true, false, &[]), (Task::Transcribe, None));
        // Canary v2: explicit target set containing "en" sends target_language = "en" and keeps source hint.
        let canary_targets = targets(&["en", "de", "fr", "es"]);
        assert_eq!(resolve_translation(false, true, true, &canary_targets), (Task::Translate, Some("en".into())));
        assert_eq!(effective_run_language(false, Task::Translate, None, Some("de")), Some("de".into()));
        assert_eq!(effective_run_language(false, Task::Translate, None, Some("en")), Some("en".into()));
        // Granite 4.1 2B: always passes target_language = "en" on Translate and omits source hint.
        assert_eq!(resolve_translation(true, true, true, &[]), (Task::Translate, Some("en".into())));
        assert_eq!(resolve_translation(true, true, true, &canary_targets), (Task::Translate, Some("en".into())));
        assert_eq!(effective_run_language(true, Task::Translate, Some("de"), Some("en")), None);
        assert_eq!(effective_run_language(true, Task::Transcribe, None, Some("de")), Some("de".into()));
        // Any model advertising targets that exclude English falls back safely to Transcribe.
        let non_en = targets(&["de", "fr"]);
        assert_eq!(resolve_translation(true, true, true, &non_en), (Task::Transcribe, None));
        assert_eq!(resolve_translation(false, false, true, &canary_targets), (Task::Transcribe, None));
    }

    #[test]
    #[ignore = "needs real TinyASR packs, TinyLid and mono fixtures via OSTT_TINY_ASR_TEST_* variables"]
    fn tiny_asr_subtitle_history_follows_finals_and_resets_with_the_engine() {
        use std::sync::{Arc, Mutex};

        let files = SelectionFiles::new();
        let engine = Arc::new(Mutex::new(tiny_asr_route_fixture(&files, &["en", "de"])));
        let english = tiny_asr_recording("english");
        let german = tiny_asr_recording("german");
        // This 450 ms FLEURS excerpt is below TinyLID's minimum. Measure the
        // two fallback routes with the same decoder and audio framing.
        let brief = &german[28_000..35_200];
        let fresh = || super::transcribe_shared(&engine, brief.to_vec()).unwrap();
        let initial = fresh();
        let german_route = {
            let german_first = Arc::new(Mutex::new(tiny_asr_route_fixture(&files, &["de", "en"])));
            super::transcribe_shared(&german_first, brief.to_vec()).unwrap()
        };
        assert!(german_route.to_lowercase().contains("grunde"), "{german_route}");
        assert_ne!(initial, german_route);

        let mut captions = super::subtitle_transcriber();
        captions(&engine, german[..16_000 * 5].to_vec(), true).unwrap();
        let partial = captions(&engine, english[..16_000 * 5].to_vec(), false).unwrap();
        assert!(partial.to_lowercase().contains("knows for certain"), "{partial}");
        assert!(captions(&engine, vec![0.0; 8_000], true).unwrap().is_empty());
        let short_final = captions(&engine, brief.to_vec(), true).unwrap();
        assert_eq!(short_final, german_route);

        assert_eq!(super::subtitle_transcriber()(&engine, brief.to_vec(), false).unwrap(), initial);
        assert_eq!(fresh(), initial);

        // Reinstalling the same selection also produces a new engine generation.
        let mut replacement = tiny_asr_route_fixture(&files, &["en", "de"]);
        replacement.generation = 1;
        let replacement = Arc::new(Mutex::new(replacement));
        assert_eq!(captions(&replacement, brief.to_vec(), false).unwrap(), initial);
    }

    #[test]
    fn automatic_inference_balances_latency_and_battery() {
        assert_eq!(balanced_thread_count(0, 2), 1);
        assert_eq!(balanced_thread_count(1, 2), 1);
        assert_eq!(balanced_thread_count(2, 2), 2);
        assert_eq!(balanced_thread_count(4, 2), 2);
        assert_eq!(balanced_thread_count(8, 2), 2);
        assert_eq!(balanced_thread_count(2, 4), 2);
        assert_eq!(balanced_thread_count(8, 4), 4);
        // Whisper Turbo and Medium, then Whisper Small, Cohere 2 Nano and a language pack.
        assert_eq!(automatic_thread_limit("whisper", 536_069_728), 4);
        assert_eq!(automatic_thread_limit("whisper", 504_025_856), 4);
        assert_eq!(automatic_thread_limit("whisper", 171_630_656), 2);
        assert_eq!(automatic_thread_limit("cohere_v2", 527_797_280), 2);
        assert_eq!(automatic_thread_limit("", 31_813_763), 2);
    }

    #[test]
    fn final_text_removes_fillers_only_from_known_english_output() {
        let job = |english_output| TranscriptionJob {
            requested_language: None,
            format: Default::default(),
            style: Default::default(),
            run_ext: None,
            vocabulary: Vec::new(),
            preferred_terms: None,
            request_terms: Vec::new(),
            corrections: None,
            text: "I uh think so".to_string(),
            output_language: if english_output { crate::transcript_cleanup::OutputLanguage::English }
                else { crate::transcript_cleanup::OutputLanguage::Other },
            tiny_asr_language: TinyAsrLanguageHistory::default(),
            prepared_windows: 0,
            prepared_text: String::new(),
            window_joins: Vec::new(),
            joins: Vec::new(),
            window_edits: Vec::new(),
            acoustic_edits: Vec::new(),
        };
        assert_eq!(job(true).finish(), "I think so");
        assert_eq!(job(false).finish(), "I uh think so");
        let mut exact = job(true);
        exact.format.exact_words = true;
        assert_eq!(exact.finish(), "I uh think so");
    }
}
