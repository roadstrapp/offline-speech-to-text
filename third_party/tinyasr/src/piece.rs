//! OSTT addition: one bounded piece of audio, decoded with full context and without a voice activity detector.
//!
//! [`crate::Transcription`] finds its own sentence boundaries with Silero VAD, which is a second model file and drops
//! text around some pauses. OSTT already trims silence and cuts long recordings at quiet points with an overlap, so
//! it only needs the recognizer itself.

use alloc::string::String;
use alloc::sync::Arc;
use alloc::vec::Vec;

use crate::model::Model;
use crate::par;
use crate::text::{balance_quotes, show_quotes, units, words};

/// A recognizer without a voice activity detector. Read-only apart from its thread count.
pub struct Recognizer {
    asr: Model,
    exec: Option<Arc<par::Exec>>,
}

impl Recognizer {
    /// `asr`: an uncompressed `.tzf` file. Its weights are copied, so the bytes can be dropped afterwards.
    pub fn load(asr: &[u8]) -> Result<Recognizer, &'static str> {
        Ok(Recognizer { asr: Model::from_bytes(asr)?, exec: None })
    }

    /// As [`crate::Models::set_threads`].
    pub fn set_threads(&mut self, threads: usize) {
        self.exec = (threads > 1).then(|| Arc::new(par::Exec::Pool(par::Pool::new(threads))));
    }

    /// The language codes named by the model file, in its order.
    pub fn langs(&self) -> Vec<&str> {
        self.asr.langs.iter().map(|l| l.code.as_str()).collect()
    }

    /// The text of `audio` (16 kHz mono) in one of [`Self::langs`]. `phrases` bias the search toward custom words.
    /// The encoder attends over the whole piece, so the caller bounds its length.
    pub fn transcribe(&self, audio: &[f32], lang: &str, beam: usize, phrases: &[&str]) -> Result<String, String> {
        let k = crate::one_lang(&self.langs(), lang)?;
        let info = &self.asr.langs[k];
        let context = if phrases.is_empty() { None } else { self.asr.build_context_phrases(k, phrases, 0.0) };
        let tokens = par::enter(self.exec.as_ref(), || self.asr.full(audio, k, beam.max(1), false, context.as_ref()));
        crate::pool::clear();
        let mut text = String::new();
        for w in units(balance_quotes(words(&self.asr.pieces, &tokens, 0.0)), info.units) {
            if !text.is_empty() && !w.join {
                text.push(' ');
            }
            text.push_str(&show_quotes(w.w, info));
        }
        Ok(text)
    }
}
