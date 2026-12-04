//! Sentence punctuation at the edges of a caller request that is one part of a longer
//! recording.
//!
//! A caller that splits one continuous recording into several requests can supply a
//! little audio from either neighbour, declared as context only. Its words are never
//! transcribed into this request's result. Instead, a short probe decoded across each
//! cut shows how the speech continues:
//!
//! - Trailing edge: a full stop the model wrote only because this request's audio
//!   ended is removed when the probe continues the same words without one.
//! - Leading edge: a capital the model wrote only because this request's audio began
//!   is lowered when the probe has the same word in lowercase, mid-sentence.
//!
//! Only punctuation and the case of the edge word change. Words are never added,
//! removed or replaced. When the probe cannot be matched to the request's own edge
//! words exactly once, the request text is left as it is.

use std::collections::VecDeque;

/// Request words matched against the probe at each edge.
const EDGE_WORDS: usize = 2;

const SAMPLES_PER_MS: usize = 16;
/// The longest context accepted on either side; longer declarations are clamped.
pub(crate) const MAX_LEADING_CONTEXT_MS: usize = 5_000;
pub(crate) const MAX_TRAILING_CONTEXT_MS: usize = 8_000;
/// The request's own audio a probe repeats next to the trailing context.
const TRAILING_PROBE_OWN_SAMPLES: usize = 3 * 16_000;
/// The request's own audio a leading probe may include: up to this much speech.
const LEADING_PROBE_SPEECH_SAMPLES: usize = 2 * 16_000;
const HEAD_SAMPLES: usize = 8 * 16_000;

/// Splits a caller's stream into leading context, the request's own audio and
/// trailing context, and keeps what the probes need.
///
/// The trailing context is only known once the caller closes its input, so the last
/// `trailing` samples are held back from the request until more audio arrives.
#[derive(Default)]
pub(crate) struct EdgeAudio {
    leading_wanted: usize,
    trailing_wanted: usize,
    leading: Vec<f32>,
    /// The start of the request's own audio.
    head: Vec<f32>,
    held: VecDeque<f32>,
    /// Set when the caller closed its input: the held samples were its trailing context.
    trailing: Vec<f32>,
}

impl EdgeAudio {
    pub(crate) fn new(leading_ms: usize, trailing_ms: usize) -> Self {
        Self {
            leading_wanted: leading_ms.min(MAX_LEADING_CONTEXT_MS) * SAMPLES_PER_MS,
            trailing_wanted: trailing_ms.min(MAX_TRAILING_CONTEXT_MS) * SAMPLES_PER_MS,
            ..Self::default()
        }
    }

    pub(crate) fn is_active(&self) -> bool {
        self.leading_wanted > 0 || self.trailing_wanted > 0
    }

    /// Appends the request's own samples among `samples` to `own`, in order.
    pub(crate) fn admit(&mut self, mut samples: &[f32], own: &mut Vec<f32>) {
        let lead = (self.leading_wanted - self.leading.len()).min(samples.len());
        self.leading.extend_from_slice(&samples[..lead]);
        samples = &samples[lead..];
        let first_own = own.len();
        if self.trailing_wanted == 0 {
            own.extend_from_slice(samples);
        } else {
            self.held.extend(samples);
            let ready = self.held.len().saturating_sub(self.trailing_wanted);
            own.extend(self.held.drain(..ready));
        }
        let room = HEAD_SAMPLES - self.head.len();
        let added = &own[first_own..];
        self.head.extend_from_slice(&added[..room.min(added.len())]);
    }

    /// The caller closed its input: what is held back is exactly its trailing context.
    pub(crate) fn close(&mut self) {
        self.trailing = self.held.drain(..).collect();
    }

    /// The input ended without the caller closing it (Stop, no data, safety limit).
    /// The held samples may be speech the caller meant to be transcribed; they are
    /// returned to the request and no trailing edge is settled.
    pub(crate) fn release_held(&mut self) -> Vec<f32> {
        let held: Vec<f32> = self.held.drain(..).collect();
        self.head.extend_from_slice(&held[..(HEAD_SAMPLES - self.head.len()).min(held.len())]);
        held
    }

    /// The complete leading context and the request's first words, if declared.
    pub(crate) fn leading_probe(&self) -> Option<Vec<f32>> {
        if self.leading_wanted == 0
            || self.leading.len() < self.leading_wanted
            || self.head.is_empty()
            || is_digital_silence(&self.leading)
        {
            return None;
        }
        let speech = crate::endpoint::speech_range(&self.head);
        if speech.is_empty() {
            return None;
        }
        let end = (speech.start + LEADING_PROBE_SPEECH_SAMPLES).min(self.head.len());
        let mut probe = self.leading.clone();
        probe.extend_from_slice(&self.head[..end]);
        Some(probe)
    }

    /// The end of the request's own audio and the trailing context, if the caller
    /// closed its input after supplying some.
    pub(crate) fn trailing_probe(&self, own_end: &[f32]) -> Option<Vec<f32>> {
        if self.trailing.is_empty() || own_end.is_empty() || is_digital_silence(&self.trailing) {
            return None;
        }
        let own = &own_end[own_end.len().saturating_sub(TRAILING_PROBE_OWN_SAMPLES)..];
        let mut probe = own.to_vec();
        probe.extend_from_slice(&self.trailing);
        Some(probe)
    }
}

/// Context a caller filled with zeros because no neighbouring audio exists (the
/// first request, or the last one after Stop). Decoding it could only cost time.
fn is_digital_silence(samples: &[f32]) -> bool {
    samples.iter().all(|sample| sample.abs() < 2.0 / 32_768.0)
}

/// Marks that end a sentence. A probe with one of these after the edge word confirms
/// a real boundary.
fn is_sentence_mark(character: char) -> bool {
    matches!(
        character,
        '.' | '!' | '?' | '…' | '。' | '！' | '？' | '؟' | '।' | ':' | ';'
    )
}

#[derive(Debug)]
struct Word<'a> {
    raw: &'a str,
    normalized: String,
}

fn words(text: &str) -> Vec<Word<'_>> {
    text.split_whitespace()
        .filter_map(|raw| {
            let normalized: String = raw
                .chars()
                .filter(|character| character.is_alphanumeric())
                .flat_map(char::to_lowercase)
                .collect();
            (!normalized.is_empty()).then_some(Word { raw, normalized })
        })
        .collect()
}

/// Punctuation after the last alphanumeric character of a token.
fn trailing_marks(raw: &str) -> &str {
    let end = raw
        .char_indices()
        .rev()
        .find(|(_, character)| character.is_alphanumeric())
        .map_or(0, |(index, character)| index + character.len_utf8());
    &raw[end..]
}

/// The only start index where `needle` occurs in `haystack`, if exactly one.
/// `last_may_be_prefix` lets the final needle word be cut short, as a word split by
/// the caller's audio boundary can be; `first_may_be_suffix` is the leading-edge twin.
fn unique_match(
    haystack: &[Word<'_>],
    needle: &[Word<'_>],
    first_may_be_suffix: bool,
    last_may_be_prefix: bool,
) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    let last = needle.len() - 1;
    let mut found = None;
    for start in 0..=haystack.len() - needle.len() {
        let matched = needle.iter().enumerate().all(|(offset, word)| {
            let candidate = &haystack[start + offset].normalized;
            candidate == &word.normalized
                || (offset == last
                    && last_may_be_prefix
                    && word.normalized.chars().count() >= 2
                    && candidate.starts_with(word.normalized.as_str()))
                || (offset == 0
                    && first_may_be_suffix
                    && word.normalized.chars().count() >= 2
                    && candidate.ends_with(word.normalized.as_str()))
        });
        if matched {
            if found.is_some() {
                return None;
            }
            found = Some(start);
        }
    }
    found
}

/// Removes a full stop that ends `text` only because the request's audio ended there.
/// `probe` was decoded from the end of the request's own audio plus the caller's
/// trailing context.
pub(crate) fn settle_trailing_edge(text: &str, probe: &str) -> Option<String> {
    let text = text.trim_end();
    let own = words(text);
    if own.len() < EDGE_WORDS {
        return None;
    }
    let last = own.last()?;
    // Exactly one full stop: not an ellipsis, and not a dotted abbreviation or
    // identifier such as `U.S.` or `example.com.`.
    if trailing_marks(last.raw) != "." || last.raw[..last.raw.len() - 1].contains('.') {
        return None;
    }
    let probe_words = words(probe);
    let edge = &own[own.len() - EDGE_WORDS..];
    let start = unique_match(&probe_words, edge, false, true)?;
    let probe_last = &probe_words[start + EDGE_WORDS - 1];
    // Nothing follows in the probe: it cannot show the sentence continuing.
    probe_words.get(start + EDGE_WORDS)?;
    let probe_marks = trailing_marks(probe_last.raw);
    if probe_marks.chars().any(is_sentence_mark) {
        return None;
    }
    let mut settled = text[..text.len() - 1].to_owned();
    // A comma the model placed with the following words in view is kept.
    if probe_marks == "," && last.normalized == probe_last.normalized {
        settled.push(',');
    }
    Some(settled)
}

/// Lowers a capital that starts `text` only because the request's audio began there.
/// `probe` was decoded from the caller's leading context plus the start of the
/// request's own audio.
pub(crate) fn settle_leading_edge(text: &str, probe: &str) -> Option<String> {
    let text = text.trim_start();
    let own = words(text);
    if own.len() < EDGE_WORDS {
        return None;
    }
    let first = &own[0];
    // Only a word that is plainly a capitalized ordinary word: `Final`, not `APK`,
    // not a quoted or bracketed opening.
    let mut letters = first.raw.chars();
    let initial = letters.next()?;
    if !initial.is_uppercase() || first.raw.chars().filter(|c| c.is_uppercase()).count() != 1 {
        return None;
    }
    let probe_words = words(probe);
    let start = unique_match(&probe_words, &own[..EDGE_WORDS], true, false)?;
    if start == 0 {
        return None;
    }
    if trailing_marks(probe_words[start - 1].raw)
        .chars()
        .any(is_sentence_mark)
    {
        return None;
    }
    let probe_first = &probe_words[start];
    // The probe must show this very word in lowercase. A proper noun stays capitalized
    // there too, and a split word gives no evidence about its own case.
    if probe_first.normalized != first.normalized
        || !probe_first
            .raw
            .chars()
            .find(|c| c.is_alphabetic())
            .is_some_and(char::is_lowercase)
    {
        return None;
    }
    let mut lower = initial.to_lowercase();
    let lowered = lower.next()?;
    if lower.next().is_some() || lowered.len_utf8() != initial.len_utf8() {
        // Keep byte offsets of the assembled text unchanged.
        return None;
    }
    let mut settled = String::with_capacity(text.len());
    settled.push(lowered);
    settled.push_str(&text[initial.len_utf8()..]);
    Some(settled)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_stop_written_only_because_audio_ended_is_removed() {
        assert_eq!(
            settle_trailing_edge("We decided to take the.", "decided to take the final checklist"),
            Some("We decided to take the".to_owned())
        );
    }

    #[test]
    fn a_real_sentence_end_is_kept() {
        assert_eq!(
            settle_trailing_edge("We went to the front desk.", "to the front desk. Everyone went back"),
            None
        );
        assert_eq!(
            settle_trailing_edge("Did we take it?", "we take it? Then we left"),
            None
        );
    }

    #[test]
    fn a_comma_seen_with_the_following_words_replaces_the_stop() {
        assert_eq!(
            settle_trailing_edge("It needs a clearer.", "needs a clearer, more accurate sentence"),
            Some("It needs a clearer,".to_owned())
        );
    }

    #[test]
    fn a_word_cut_by_the_boundary_still_matches_its_continuation() {
        assert_eq!(
            settle_trailing_edge("We walked to the fro.", "walked to the front desk before lunch"),
            Some("We walked to the fro".to_owned())
        );
    }

    #[test]
    fn nothing_after_the_edge_in_the_probe_changes_nothing() {
        assert_eq!(settle_trailing_edge("Take the.", "to take the."), None);
        assert_eq!(settle_trailing_edge("Take the.", "to take the"), None);
    }

    #[test]
    fn an_ambiguous_or_missing_match_changes_nothing() {
        assert_eq!(
            settle_trailing_edge("I said the end.", "the end the end goes on"),
            None
        );
        assert_eq!(settle_trailing_edge("Take the.", "something else entirely"), None);
        assert_eq!(settle_trailing_edge("Stop.", "stop and go"), None);
    }

    #[test]
    fn ellipses_abbreviations_and_other_marks_are_left_alone() {
        assert_eq!(settle_trailing_edge("Then we waited...", "then we waited for him"), None);
        assert_eq!(settle_trailing_edge("They moved to the U.S.", "to the U.S. last year"), None);
        assert_eq!(settle_trailing_edge("Visit example.com.", "visit example.com today"), None);
        assert_eq!(settle_trailing_edge("Is it done?", "it done anyway"), None);
    }

    #[test]
    fn a_capital_written_only_because_audio_began_is_lowered() {
        assert_eq!(
            settle_leading_edge("Final checklist to the desk.", "to take the final checklist"),
            Some("final checklist to the desk.".to_owned())
        );
    }

    #[test]
    fn a_real_sentence_start_and_proper_nouns_keep_their_capitals() {
        assert_eq!(
            settle_leading_edge("Everyone went back.", "front desk. everyone went back"),
            None
        );
        assert_eq!(
            settle_leading_edge("Alice joined later.", "met with Alice joined later"),
            None
        );
        assert_eq!(settle_leading_edge("APK builds are ready.", "the APK builds are"), None);
        assert_eq!(settle_leading_edge("I think so.", "and I think so"), None);
    }

    #[test]
    fn the_leading_edge_needs_a_preceding_word_and_a_unique_match() {
        assert_eq!(settle_leading_edge("Final checklist.", "final checklist"), None);
        assert_eq!(
            settle_leading_edge("Go on now.", "go on and go on"),
            None
        );
    }

    #[test]
    fn a_split_first_word_matches_but_gives_no_case_evidence() {
        assert_eq!(
            settle_leading_edge("Ont desk before lunch.", "to the front desk before"),
            None
        );
    }

    #[test]
    fn both_edges_of_one_cut_agree_on_the_same_probe() {
        let probe = "we decided to take the final checklist to";
        let left = settle_trailing_edge("We decided to take the.", probe).unwrap();
        let right = settle_leading_edge("Final checklist to the desk.", probe).unwrap();
        assert_eq!(format!("{left} {right}"), "We decided to take the final checklist to the desk.");
    }

    fn ramp(from: usize, to: usize) -> Vec<f32> {
        (from..to).map(|i| i as f32).collect()
    }

    #[test]
    fn context_samples_never_reach_the_request_in_any_read_pattern() {
        let lead = 1_000 * SAMPLES_PER_MS;
        let trail = 2_000 * SAMPLES_PER_MS;
        let total = lead + 10 * 16_000 + trail;
        let stream = ramp(0, total);
        for read in [1, 160, 1_600, 7_777, 16_000, total] {
            let mut edges = EdgeAudio::new(1_000, 2_000);
            let mut own = Vec::new();
            for piece in stream.chunks(read) {
                edges.admit(piece, &mut own);
            }
            edges.close();
            assert_eq!(own, stream[lead..total - trail], "read size {read}");
            assert_eq!(edges.leading, stream[..lead]);
            assert_eq!(edges.trailing, stream[total - trail..]);
            assert_eq!(edges.head, stream[lead..lead + HEAD_SAMPLES]);
        }
    }

    #[test]
    fn an_input_not_closed_by_the_caller_keeps_every_held_sample() {
        let stream = ramp(0, 5 * 16_000);
        let mut edges = EdgeAudio::new(0, 2_000);
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        own.extend(edges.release_held());
        assert_eq!(own, stream);
        assert!(edges.trailing_probe(&own).is_none());
    }

    #[test]
    fn declarations_are_clamped_and_absent_context_changes_nothing() {
        let stream = ramp(0, 16_000);
        let mut edges = EdgeAudio::new(0, 0);
        assert!(!edges.is_active());
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        edges.close();
        assert_eq!(own, stream);
        assert!(edges.leading_probe().is_none());
        assert!(edges.trailing_probe(&own).is_none());
        let clamped = EdgeAudio::new(60_000, 60_000);
        assert_eq!(clamped.leading_wanted, MAX_LEADING_CONTEXT_MS * SAMPLES_PER_MS);
        assert_eq!(clamped.trailing_wanted, MAX_TRAILING_CONTEXT_MS * SAMPLES_PER_MS);
    }

    #[test]
    fn zero_filled_context_is_not_probed() {
        let lead = 3_000 * SAMPLES_PER_MS;
        let trail = 2_000 * SAMPLES_PER_MS;
        let speech: Vec<f32> = (0..12 * 16_000).map(|i| if (i / 160) % 2 == 0 { 0.3 } else { -0.3 }).collect();
        let mut stream = vec![0.0; lead];
        stream.extend_from_slice(&speech);
        stream.extend(std::iter::repeat_n(0.0, trail));
        let mut edges = EdgeAudio::new(3_000, 2_000);
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        edges.close();
        assert_eq!(own, speech);
        assert!(edges.leading_probe().is_none());
        assert!(edges.trailing_probe(&own).is_none());
    }

    #[test]
    fn probes_span_each_cut() {
        let lead = 3_000 * SAMPLES_PER_MS;
        let trail = 2_000 * SAMPLES_PER_MS;
        let mut stream = vec![0.0; lead + 12 * 16_000 + trail];
        for (i, sample) in stream.iter_mut().enumerate() {
            *sample = if (i / 160) % 2 == 0 { 0.3 } else { -0.3 };
        }
        let mut edges = EdgeAudio::new(3_000, 2_000);
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        edges.close();
        let leading = edges.leading_probe().unwrap();
        assert_eq!(leading[..lead], stream[..lead]);
        assert_eq!(leading.len(), lead + LEADING_PROBE_SPEECH_SAMPLES);
        let trailing = edges.trailing_probe(&own).unwrap();
        assert_eq!(trailing.len(), TRAILING_PROBE_OWN_SAMPLES + trail);
        assert_eq!(trailing[..], stream[stream.len() - TRAILING_PROBE_OWN_SAMPLES - trail..]);
    }

    #[test]
    fn no_space_scripts_are_left_alone() {
        assert_eq!(settle_trailing_edge("我们决定。", "我们决定带上清单"), None);
    }
}
