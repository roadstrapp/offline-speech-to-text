//! TinyASR language packs: small recognizers that each know a few related languages.
//!
//! A pack stays gzipped on disk, exactly as published, so its catalogue hash still matches. Its weights are copied
//! out while loading; nothing keeps the unpacked file.

use std::io::Read;
use std::path::Path;

const PACK_SUFFIX: &str = ".tzf.gz";
/// Published packs unpack to 37-43 MB. A larger file is not one of them.
const MAX_UNPACKED_BYTES: u64 = 128 * 1024 * 1024;
/// The encoder attends over a whole piece and was published for sentences of up to 20 seconds.
pub(crate) const MAX_PIECE_SAMPLES: usize = 20 * crate::long_audio::SAMPLE_RATE;
/// Silence before the first word, without which it can be lost.
const LEAD_SAMPLES: usize = crate::long_audio::SAMPLE_RATE / 2;
/// The publisher's setting for finished recordings.
const BEAM: usize = 4;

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

    /// The text of one bounded piece of speech. `language` is one of [`Self::languages`].
    pub(crate) fn transcribe(&self, speech: &[f32], language: &str, vocabulary: &[String]) -> Result<String, String> {
        let tail = crate::audio_finalization::final_decode_silence_samples();
        let mut audio = Vec::with_capacity(LEAD_SAMPLES + speech.len() + tail);
        audio.resize(LEAD_SAMPLES, 0.0);
        audio.extend_from_slice(speech);
        audio.resize(audio.len() + tail, 0.0);
        let phrases: Vec<&str> = vocabulary.iter().map(String::as_str).collect();
        self.recognizer.transcribe(&audio, language, BEAM, &phrases)
    }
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

    /// Needs a downloaded pack and 16 kHz mono f32 speech: `TINYASR_PACK`, `TINYASR_PCM`, `TINYASR_LANG`.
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
        assert_eq!(model.transcribe(&vec![0.0; 16_000], &language, &[]).unwrap(), "");
    }
}
