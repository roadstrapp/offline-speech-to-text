//! TinyASR language packs: small recognizers that each know a few related languages.
//!
//! A pack stays gzipped on disk, exactly as published, so its catalogue hash still matches. Its weights are copied
//! out while loading; nothing keeps the unpacked file.

use std::io::Read;
use std::ops::Range;
use std::path::Path;

const PACK_SUFFIX: &str = ".tzf.gz";
/// Published packs unpack to 37-43 MB. A larger file is not one of them.
const MAX_UNPACKED_BYTES: u64 = 128 * 1024 * 1024;
/// Published tinylid.bin unpacks to ~4.4 MB.
const MAX_LID_UNPACKED_BYTES: u64 = 16 * 1024 * 1024;
/// The encoder attends over a whole piece and was published for sentences of up to 20 seconds.
const MAX_PIECE_SAMPLES: usize = 20 * crate::long_audio::SAMPLE_RATE;
/// Silence before the first word, without which it can be lost.
const LEAD_SAMPLES: usize = crate::long_audio::SAMPLE_RATE / 2;
const TAIL_SAMPLES: usize = crate::audio_finalization::final_decode_silence_samples();
/// Longest speech in one piece, and the shortest that a cut may leave.
const MAX_SPEECH_SAMPLES: usize = MAX_PIECE_SAMPLES - LEAD_SAMPLES - TAIL_SAMPLES;
const MIN_CUT_SAMPLES: usize = 3 * crate::long_audio::SAMPLE_RATE;
/// The engine's usual recording window. It is cut into pieces here, at pauses the engine's own cuts would miss.
pub(crate) const WINDOW_SAMPLES: usize = crate::long_audio::DEFAULT_MAX_WINDOW_SAMPLES - TAIL_SAMPLES;
/// Some packs skip words when one piece holds several sentences, so a longer piece is cut at its pauses.
const JOINED_SAMPLES: usize = 10 * crate::long_audio::SAMPLE_RATE;
/// A pause between short sentences can also be a language switch.
const ROUTING_JOINED_SAMPLES: usize = 2 * crate::long_audio::SAMPLE_RATE;
const PAUSE_FRAME: usize = crate::long_audio::SAMPLE_RATE / 50;
/// Half a second, less one frame that it may straddle and one that smoothing the level takes from each end.
const PAUSE_FRAMES: usize = 22;
/// A clear pause of about a third of a second can separate languages without a full stop.
const ROUTING_PAUSE_FRAMES: usize = 14;
/// The publisher's setting for finished recordings.
const BEAM: usize = 4;

#[derive(Clone, Copy)]
enum PausePolicy { FixedLanguage, DetectLanguage }

pub(crate) struct Model {
    recognizer: tinyasr::Recognizer,
    languages: Vec<String>,
}

pub(crate) fn is_pack(path: &Path) -> bool {
    path.file_name()
        .and_then(|name| name.to_str())
        .is_some_and(|name| name.to_ascii_lowercase().ends_with(PACK_SUFFIX))
}

impl Model {
    pub(crate) fn open(path: &Path) -> Result<Model, String> {
        let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
        let bytes = unpack(file, MAX_UNPACKED_BYTES)?;
        let recognizer = tinyasr::Recognizer::load(&bytes).map_err(str::to_owned)?;
        let mut languages: Vec<String> = Vec::new();
        for code in recognizer.langs().into_iter().flat_map(crate::language_selection::parse_allowed) {
            if !languages.contains(&code) {
                languages.push(code);
            }
        }
        if languages.is_empty() {
            return Err("this language pack names no language".to_string());
        }
        Ok(Model { recognizer, languages })
    }

    pub(crate) fn set_threads(&mut self, threads: i32) {
        self.recognizer.set_threads(threads.max(1) as usize);
    }

    /// Primary language codes, in the pack's order.
    pub(crate) fn languages(&self) -> &[String] {
        &self.languages
    }

    /// The text of one recording window. `language` is one of [`Self::languages`].
    pub(crate) fn transcribe(&self, speech: &[f32], language: &str, vocabulary: &[String]) -> Result<String, String> {
        let phrases: Vec<&str> = vocabulary.iter().map(String::as_str).collect();
        let mut text = String::new();
        let mut audio = Vec::new();
        for piece in speech_pieces(speech, PausePolicy::FixedLanguage) {
            let words = self.transcribe_piece(piece, language, &phrases, &mut audio)?;
            if !text.is_empty() && !words.is_empty() {
                text.push(' ');
            }
            text.push_str(&words);
        }
        Ok(text)
    }

    pub(crate) fn transcribe_piece(&self, piece: &[f32], language: &str, phrases: &[&str],
                                   audio: &mut Vec<f32>) -> Result<String, String> {
        pad_piece(piece, audio);
        self.recognizer.transcribe(audio, language, BEAM, phrases)
    }
}

/// TinyASR's built-in spoken language identifier (`tinylid.bin.gz`).
/// Restricts predictions to the caller's candidate languages and folds sister-language
/// probability mass onto the closest allowed candidate.
pub(crate) struct LidModel {
    model: tinyasr::lid::Model,
}

impl LidModel {
    pub(crate) fn open(path: &Path, threads: i32) -> Result<LidModel, String> {
        let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
        let bytes = unpack(file, MAX_LID_UNPACKED_BYTES)?;
        let mut model = tinyasr::lid::Model::from_bytes(&bytes).map_err(str::to_owned)?;
        model.set_threads(threads.max(1) as usize);
        Ok(LidModel { model })
    }

    /// True if this detector knows every candidate language in `languages`.
    pub(crate) fn supports_all(&self, languages: &[String]) -> bool {
        crate::language_selection::supports_all(self.model.languages(), languages)
    }

    /// How likely each of the detector's languages is, if one of `candidates` is spoken in this mono 16 kHz audio.
    /// The likelihood of a language outside them counts for a closely related candidate.
    pub(crate) fn probabilities(&self, samples: &[f32], candidates: &[String]) -> Vec<(String, f32)> {
        let candidates: Vec<&str> = candidates.iter().map(String::as_str).collect();
        let all = self.model.predict_parallel(samples, tinyasr::lid::Mode::Fast);
        self.model.languages().iter()
            .map(|code| crate::language_selection::recognition_code(code).to_owned())
            .zip(self.model.restrict(&all, &candidates))
            .collect()
    }
}

/// Usually all of `part`. Speech without a long pause is cut where it is quietest. The pieces do not overlap: joining
/// overlapping text can drop a passage that repeats a phrase.
fn pieces(part: &[f32]) -> Vec<Range<usize>> {
    let mut pieces = Vec::new();
    let mut start = 0;
    while part.len() - start > MAX_SPEECH_SAMPLES {
        let rest = part.len() - start;
        let from = (rest - MAX_SPEECH_SAMPLES).clamp(MIN_CUT_SAMPLES, MAX_SPEECH_SAMPLES - 2 * MIN_CUT_SAMPLES);
        let to = MAX_SPEECH_SAMPLES.min(rest - MIN_CUT_SAMPLES);
        let cut = crate::audio::find_quietest_split(part, start + from, start + to);
        pieces.push(start..cut);
        start = cut;
    }
    if start < part.len() {
        pieces.push(start..part.len());
    }
    pieces
}

fn pad_piece(speech: &[f32], audio: &mut Vec<f32>) {
    audio.clear();
    audio.resize(LEAD_SAMPLES, 0.0);
    audio.extend_from_slice(speech);
    audio.resize(audio.len() + TAIL_SAMPLES, 0.0);
}

pub(crate) fn routing_pieces(speech: &[f32]) -> Vec<&[f32]> {
    speech_pieces(speech, PausePolicy::DetectLanguage)
}

fn speech_pieces(speech: &[f32], policy: PausePolicy) -> Vec<&[f32]> {
    split_at_pauses(speech, policy).into_iter().flat_map(|range| {
        let part = &speech[range];
        let part = &part[crate::endpoint::speech_range(part)];
        pieces(part).into_iter().map(|piece| &part[piece])
    }).collect()
}

/// Cut inside quiet pauses while keeping short neighbours together.
/// The returned parts cover every sample before endpoint trimming.
fn split_at_pauses(speech: &[f32], policy: PausePolicy) -> Vec<Range<usize>> {
    let (joined_samples, pause_frames) = match policy {
        PausePolicy::FixedLanguage => (JOINED_SAMPLES, PAUSE_FRAMES),
        PausePolicy::DetectLanguage => (ROUTING_JOINED_SAMPLES, ROUTING_PAUSE_FRAMES),
    };
    if speech.len() <= joined_samples {
        return vec![0..speech.len()];
    }
    let power: Vec<f32> = speech.chunks(PAUSE_FRAME)
        .map(|frame| frame.iter().map(|x| x * x).sum::<f32>() / frame.len() as f32)
        .collect();
    let level: Vec<f32> = (0..power.len())
        .map(|i| {
            let near = &power[i.saturating_sub(1)..(i + 2).min(power.len())];
            (near.iter().sum::<f32>() / near.len() as f32).sqrt()
        })
        .collect();
    let mut sorted = level.clone();
    sorted.sort_unstable_by(f32::total_cmp);
    let (floor, loud) = (sorted[sorted.len() / 10], sorted[sorted.len() * 19 / 20]);
    // Near the recording's own noise floor, or 40 dB under its speech when that floor is digital silence.
    // When steady speech fills nine tenths of the recording, even the tenth
    // percentile can be speech. The ceiling leaves room to identify a real pause.
    let quiet = (floor * 3.0).min(floor + (loud - floor) * 0.1).max(loud * 0.01);
    let quiet = match policy {
        PausePolicy::DetectLanguage => quiet.min(loud * 0.9),
        PausePolicy::FixedLanguage => quiet,
    };

    let mut cuts = Vec::new();
    let mut first = 0;
    for frame in 0..=level.len() {
        if level.get(frame).is_some_and(|&level| level <= quiet) {
            continue;
        }
        if first > 0 && frame < level.len() && frame - first >= pause_frames {
            cuts.push((first + frame) / 2 * PAUSE_FRAME);
        }
        first = frame + 1;
    }
    cuts.push(speech.len());

    let mut parts = Vec::new();
    let mut start = 0;
    for (index, &cut) in cuts.iter().enumerate() {
        if cuts.get(index + 1).is_none_or(|next| next - start > joined_samples) {
            parts.push(start..cut);
            start = cut;
        }
    }
    parts
}

fn unpack(packed: impl Read, limit: u64) -> Result<Vec<u8>, String> {
    let mut bytes = Vec::new();
    flate2::read::GzDecoder::new(packed)
        .take(limit + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "this language pack is damaged; download it again".to_string())?;
    if bytes.len() as u64 > limit {
        return Err("this language pack is too large".to_string());
    }
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use PausePolicy::FixedLanguage;
    use std::io::Write;

    fn packed(bytes: &[u8]) -> Vec<u8> {
        let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
        gz.write_all(bytes).unwrap();
        gz.finish().unwrap()
    }

    #[test]
    fn only_published_pack_names_use_this_engine() {
        assert!(is_pack(Path::new("models/fa.tzf.gz")));
        assert!(!is_pack(Path::new("models/fa.tzf.gz.part")));
        assert!(!is_pack(Path::new("models/ggml-base.gguf")));
    }

    #[test]
    fn unpacking_is_bounded_and_reports_damage() {
        let gz = packed(&[7; 1000]);
        assert_eq!(unpack(gz.as_slice(), 1000).unwrap(), [7; 1000]);
        assert!(unpack(gz.as_slice(), 999).unwrap_err().contains("too large"));
        assert!(unpack(&gz[..gz.len() - 6], 1000).unwrap_err().contains("damaged"));
        assert!(unpack(&b"GGUF"[..], 1000).is_err());
    }

    /// Alternating tone and near-silence, in tenths of a second.
    fn tones(lengths: &[usize], silence: f32) -> Vec<f32> {
        lengths.iter().enumerate().flat_map(|(i, &tenths)| {
            let level = if i % 2 == 0 { 0.1 } else { silence };
            (0..tenths * 1600).map(move |s| if s % 8 < 4 { level } else { -level })
        }).collect()
    }

    #[test]
    fn long_speech_is_cut_only_inside_real_pauses() {
        for silence in [0.0, 0.001] {
            // Pauses of 1.0, 0.3 and 0.6 s; the middle one is too short to cut at.
            let speech = tones(&[60, 10, 40, 3, 30, 6, 40], silence);
            let parts = split_at_pauses(&speech, FixedLanguage);
            assert_eq!(parts.len(), 3, "{parts:?}");
            assert_eq!((parts[0].start, parts[2].end), (0, speech.len()));
            assert!(parts.windows(2).all(|pair| pair[0].end == pair[1].start));
            for (cut, tenths) in [(parts[0].end, 65), (parts[1].end, 146)] {
                assert!(cut.abs_diff(tenths * 1600) <= 2 * PAUSE_FRAME, "{parts:?}");
            }
            // Short neighbours stay together, and so does everything under ten seconds.
            assert_eq!(split_at_pauses(&tones(&[30, 10, 30, 10, 80], silence), FixedLanguage).len(), 2);
            assert_eq!(split_at_pauses(&tones(&[40, 10, 40], silence), FixedLanguage).len(), 1);
        }
    }

    #[test]
    fn a_pause_of_half_a_second_is_long_enough() {
        let speech = tones(&[45, 5, 45, 15], 0.001);
        assert_eq!(split_at_pauses(&speech, FixedLanguage).len(), 2);
        assert_eq!(split_at_pauses(&speech[PAUSE_FRAME / 2..], FixedLanguage).len(), 2, "a pause that starts inside a frame");
        assert_eq!(split_at_pauses(&tones(&[45, 4, 45, 15], 0.001), FixedLanguage).len(), 1);
    }

    #[test]
    fn routing_can_switch_languages_inside_a_short_recording() {
        let mut speech = tones(&[30], 0.0);
        speech.resize(speech.len() + 16_000 * 350 / 1000, 0.0);
        speech.extend(tones(&[40], 0.0));
        assert_eq!(split_at_pauses(&speech, FixedLanguage), [0..speech.len()]);
        let parts = routing_pieces(&speech);
        assert_eq!(parts.len(), 2);
        assert!(parts.iter().all(|part| part.len() >= MIN_CUT_SAMPLES));
        assert!(routing_pieces(&vec![0.0; 320_000]).is_empty());
        assert!(routing_pieces(&tones(&[300], 0.0)).iter().all(|part| part.len() <= MAX_SPEECH_SAMPLES));
    }

    #[test]
    fn no_piece_is_longer_than_the_encoder_allows() {
        let mut audio = Vec::new();
        pad_piece(&vec![0.1; MAX_SPEECH_SAMPLES], &mut audio);
        assert_eq!(audio.len(), MAX_PIECE_SAMPLES);
        assert!(pieces(&[]).is_empty());
        for length in [MAX_SPEECH_SAMPLES, MAX_SPEECH_SAMPLES + 1, 2 * MAX_SPEECH_SAMPLES, WINDOW_SAMPLES + TAIL_SAMPLES] {
            let cut = pieces(&vec![0.1; length]);
            assert_eq!(cut.len() == 1, length == MAX_SPEECH_SAMPLES);
            assert_eq!((cut[0].start, cut[cut.len() - 1].end), (0, length));
            assert!(cut.windows(2).all(|pair| pair[0].end == pair[1].start), "{cut:?}");
            assert!(cut.iter().all(|p| (MIN_CUT_SAMPLES..=MAX_SPEECH_SAMPLES).contains(&p.len())), "{cut:?}");
        }
    }

    #[test]
    fn unbroken_speech_is_cut_at_its_quietest_moment() {
        // A dip of 0.2 s at 12 s is too short to count as a pause.
        let speech = tones(&[120, 2, 130], 0.001);
        assert_eq!(split_at_pauses(&speech, FixedLanguage).len(), 1);
        let cut = pieces(&speech);
        assert_eq!(cut.len(), 2, "{cut:?}");
        assert!((120 * 1600..=122 * 1600).contains(&cut[0].end), "{cut:?}");
    }

    #[test]
    fn steady_sound_and_silence_at_the_ends_are_not_cut() {
        for speech in [tones(&[150], 0.0), vec![0.0; 240_000], tones(&[0, 20, 150, 20], 0.0), Vec::new()] {
            assert_eq!(split_at_pauses(&speech, FixedLanguage), [0..speech.len()]);
        }
    }

    /// Needs a downloaded pack and 16 kHz mono f32 speech: `TINYASR_PACK`, `TINYASR_PCM`, `TINYASR_LANG`.
    /// `TINYASR_TERM` is a preferred word that should replace a wrong one in the plain text.
    #[test]
    #[ignore = "needs a downloaded language pack"]
    fn recognizes_speech_with_a_published_pack() {
        let env = |name| std::env::var(name).unwrap_or_else(|_| panic!("set {name}"));
        let mut model = Model::open(Path::new(&env("TINYASR_PACK"))).unwrap();
        let pcm: Vec<f32> = std::fs::read(env("TINYASR_PCM")).unwrap().chunks_exact(4)
            .map(|c| f32::from_le_bytes(c.try_into().unwrap())).collect();
        let language = env("TINYASR_LANG");
        assert!(model.languages().contains(&language), "{:?}", model.languages());
        let one = model.transcribe(&pcm, &language, &[]).unwrap();
        assert!(one.split_whitespace().count() > 3, "{one}");
        model.set_threads(2);
        assert_eq!(model.transcribe(&pcm, &language, &[]).unwrap(), one);
        assert!(model.transcribe(&pcm, "xx", &[]).is_err());
        if let Ok(term) = std::env::var("TINYASR_TERM") {
            let boosted = model.transcribe(&pcm, &language, &[term.clone()]).unwrap();
            assert!(!one.contains(&term) && boosted.contains(&term), "{one}\n{boosted}");
            // The spelling step that follows cannot make this change on its own.
            assert!(!crate::preferred_terms::apply(&one, &[term.clone()]).contains(&term));
        }
        assert_eq!(model.transcribe(&vec![0.0; 16_000], &language, &[]).unwrap(), "");
    }

    #[test]
    #[ignore = "needs the published English pack and fast-speech PCM"]
    fn fast_speech_keeps_the_final_phrase() {
        let pack = std::env::var_os("TINYASR_PACK").expect("set TINYASR_PACK");
        let audio = std::env::var_os("TINYASR_PCM").expect("set TINYASR_PCM");
        let bytes = std::fs::read(audio).unwrap();
        assert_eq!(bytes.len() % 4, 0, "expected 16 kHz mono f32 samples");
        let mut pcm: Vec<f32> = bytes.chunks_exact(4)
            .map(|sample| f32::from_le_bytes(sample.try_into().unwrap())).collect();
        crate::audio_finalization::append_final_decode_silence(&mut pcm);
        let speech = &pcm[crate::endpoint::speech_range(&pcm)];
        let mut model = Model::open(Path::new(&pack)).unwrap();
        model.set_threads(2);
        let transcript = model.transcribe(speech, "en", &[]).unwrap();
        assert!(transcript.split_whitespace().count() >= 30, "lost a sustained stretch of speech: {transcript}");
        assert!(transcript.to_ascii_lowercase().contains("stable condition"), "lost the final phrase: {transcript}");
    }
}
