//! Hex cleanup kernel, restricted to schema 3.
mod atoms;
mod bpe;
mod clock;
mod crf;
mod decode;
mod itn;
mod onnx {
    pub(super) mod model;
}
mod safety;
mod v3;

use crate::guard::ProtectedTerms;
use std::{path::Path, time::Instant};

pub use v3::config::Asr;

/// Caller-verified schema-3 bundle; no download or disk writes.
pub struct Tagger(v3::runtime::Runtime);

#[derive(Debug, serde::Serialize)]
pub struct CleanupResult {
    pub text: String,
    /// Post-safety structural state IDs per non-blank input line.
    pub actions: Vec<Vec<usize>>,
    pub restored: usize,
}

impl Tagger {
    pub fn load(folder: &Path) -> Result<Self, String> {
        Ok(Self(v3::runtime::Runtime::load(folder)?))
    }

    /// A failed line or expired deadline discards the entire candidate.
    /// Caller keeps the original transcript on error.
    pub fn cleanup(
        &self,
        text: &str,
        asr: Asr,
        casual: bool,
        protected_terms: &[String],
        deadline: Option<Instant>,
    ) -> Result<CleanupResult, String> {
        let protected = ProtectedTerms::new(protected_terms.iter().map(String::as_str));
        let mut lines = Vec::new();
        let mut actions = Vec::new();
        let mut restored = 0;
        for line in text.split('\n') {
            if deadline.is_some_and(|deadline| Instant::now() >= deadline) {
                return Err("cleanup deadline expired".into());
            }
            let atoms = atoms::Atoms::new(line);
            if atoms.items.is_empty() {
                lines.push(line.to_owned());
                continue;
            }
            let logits = self.0.score(&atoms.model_words(), asr, casual, deadline)?;
            let (rendered, states, vetoed) =
                v3::decode(&atoms, &logits, &self.0.config, asr, &protected)?;
            lines.push(rendered);
            actions.push(states);
            restored += vetoed;
        }
        if deadline.is_some_and(|deadline| Instant::now() >= deadline) {
            return Err("cleanup deadline expired".into());
        }
        Ok(CleanupResult {
            text: lines.join("\n"),
            actions,
            restored,
        })
    }
}
