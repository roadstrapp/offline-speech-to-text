//! Sentence punctuation at the edges of a caller request that is one part of a longer
//! recording.
//!
//! A caller that splits one continuous recording into several requests can supply a
//! little audio from either neighbour, declared as context only. Its words are never
//! transcribed into this request's result. Two short windows across a cut must
//! independently show that the same words continue without punctuation:
//!
//! - Trailing edge: a full stop the model wrote only because this request's audio
//!   ended is removed when the probe continues the same words without one.
//! - Leading edge: a capital the model wrote only because this request's audio began
//!   is lowered when the probe has the same word in lowercase, mid-sentence.
//!
//! Only punctuation and the case of the edge word change. Words are never added,
//! removed or replaced. Each window must match the request's own edge words exactly
//! once. When the windows disagree, keep the request text as it is.

use std::collections::VecDeque;

/// Request words matched against the probe at each edge.
const EDGE_WORDS: usize = 2;

const SAMPLES_PER_MS: usize = 16;
/// The longest context accepted on either side; longer declarations are clamped.
pub(crate) const MAX_LEADING_CONTEXT_MS: usize = 5_000;
pub(crate) const MAX_TRAILING_CONTEXT_MS: usize = 8_000;
/// Audio before a cut that a probe decodes: the request's own end, or the leading context.
const PROBE_BEFORE_CUT: usize = 3 * 16_000;
/// Audio after a cut that a probe decodes: the trailing context, or the request's own start.
/// With a caller that declares 3 s leading and 2 s trailing context, both requests that
/// meet at one cut decode the very same samples, so they cannot disagree about it.
const PROBE_AFTER_CUT: usize = 2 * 16_000;
/// A longer pause provides too little evidence to overwrite the original boundary.
const MAX_PROBE_PAUSE: usize = 650 * SAMPLES_PER_MS;
const CONFIRMATION_AFTER_CUT: usize = 1_500 * SAMPLES_PER_MS;

pub(crate) struct EdgeProbe {
    samples: Vec<f32>,
    confirmation_len: usize,
}

impl EdgeProbe {
    pub(crate) fn settle(
        mut self,
        text: &str,
        propose: fn(&str, &str) -> Option<String>,
        decode: &mut impl FnMut(&mut Vec<f32>) -> Option<String>,
    ) -> Option<String> {
        let proposed = propose(text, &decode(&mut self.samples)?)?;
        self.samples[self.confirmation_len..].fill(0.0);
        self.samples.truncate(self.confirmation_len);
        let confirmed = propose(text, &decode(&mut self.samples)?)?;
        (confirmed == proposed).then_some(proposed)
    }
}

impl Drop for EdgeProbe {
    fn drop(&mut self) {
        self.samples.fill(0.0);
    }
}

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
    /// The end of the request's own audio so far.
    tail: VecDeque<f32>,
    held: VecDeque<f32>,
    /// Set when the caller closed its input: the held samples were its trailing context.
    closed: bool,
}

impl EdgeAudio {
    pub(crate) fn new(leading_ms: usize, trailing_ms: usize) -> Self {
        let leading_wanted = leading_ms.min(MAX_LEADING_CONTEXT_MS) * SAMPLES_PER_MS;
        let trailing_wanted = trailing_ms.min(MAX_TRAILING_CONTEXT_MS) * SAMPLES_PER_MS;
        Self {
            leading_wanted,
            trailing_wanted,
            leading: Vec::with_capacity(leading_wanted),
            head: Vec::with_capacity(if leading_wanted == 0 { 0 } else { PROBE_AFTER_CUT }),
            tail: VecDeque::with_capacity(if trailing_wanted == 0 { 0 } else { PROBE_BEFORE_CUT }),
            held: VecDeque::with_capacity(trailing_wanted),
            closed: false,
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
            let ready = (self.held.len() + samples.len()).saturating_sub(self.trailing_wanted);
            let buffered_ready = ready.min(self.held.len());
            own.reserve(ready);
            for _ in 0..buffered_ready {
                own.push(std::mem::take(self.held.front_mut().unwrap()));
                self.held.pop_front();
            }
            let incoming_ready = ready - buffered_ready;
            own.extend_from_slice(&samples[..incoming_ready]);
            self.held.extend(&samples[incoming_ready..]);
        }
        self.keep_own(&own[first_own..]);
    }

    /// The caller closed its input: what is held back is exactly its trailing context.
    pub(crate) fn close(&mut self) -> bool {
        self.closed = self.leading.len() == self.leading_wanted && self.held.len() == self.trailing_wanted;
        self.closed
    }

    fn keep_own(&mut self, added: &[f32]) {
        if self.leading_wanted > 0 {
            let room = PROBE_AFTER_CUT - self.head.len();
            self.head.extend_from_slice(&added[..room.min(added.len())]);
        }
        if self.trailing_wanted > 0 {
            let kept = &added[added.len().saturating_sub(PROBE_BEFORE_CUT)..];
            let excess = (self.tail.len() + kept.len()).saturating_sub(PROBE_BEFORE_CUT);
            for _ in 0..excess {
                *self.tail.front_mut().unwrap() = 0.0;
                self.tail.pop_front();
            }
            self.tail.extend(kept);
        }
    }

    /// The end of the leading context and the start of the request's own audio, if
    /// both hold speech.
    pub(crate) fn leading_probe(&self) -> Option<EdgeProbe> {
        if self.leading_wanted == 0 || self.leading.len() < self.leading_wanted {
            return None;
        }
        let before = &self.leading[self.leading.len().saturating_sub(PROBE_BEFORE_CUT)..];
        probe_across(before, &self.head)
    }

    /// The end of the request's own audio and the start of the trailing context, if
    /// the caller closed its input after supplying some and both hold speech.
    pub(crate) fn trailing_probe(&mut self) -> Option<EdgeProbe> {
        if !self.closed {
            return None;
        }
        let before = self.tail.make_contiguous();
        let after = self.held.make_contiguous();
        probe_across(before, &after[..after.len().min(PROBE_AFTER_CUT)])
    }
}

impl Drop for EdgeAudio {
    fn drop(&mut self) {
        self.leading.fill(0.0);
        self.head.fill(0.0);
        self.tail.iter_mut().for_each(|sample| *sample = 0.0);
        self.held.iter_mut().for_each(|sample| *sample = 0.0);
    }
}

/// A probe across a cut. Without speech on both sides it could only show words that
/// are not the request's own, or cost a decode for nothing.
fn probe_across(before: &[f32], after: &[f32]) -> Option<EdgeProbe> {
    // Both windows must include speech after the cut. Use a distinct, shorter
    // right window to catch punctuation that depends on where a probe ends.
    if after.len() <= CONFIRMATION_AFTER_CUT
        || !can_probe_across(before, &after[..CONFIRMATION_AFTER_CUT])
    {
        return None;
    }
    let mut probe = Vec::with_capacity(
        before.len() + after.len() + crate::audio_finalization::final_decode_silence_samples(),
    );
    probe.extend_from_slice(before);
    probe.extend_from_slice(after);
    Some(EdgeProbe { samples: probe, confirmation_len: before.len() + CONFIRMATION_AFTER_CUT })
}

pub(crate) fn can_probe_across(before: &[f32], after: &[f32]) -> bool {
    if is_digital_silence(before) || is_digital_silence(after) {
        return false;
    }
    let Some(left) = crate::endpoint::voiced_range(before) else {
        return false;
    };
    let Some(right) = crate::endpoint::voiced_range(after) else {
        return false;
    };
    before.len() - left.end + right.start <= MAX_PROBE_PAUSE
}

/// Context a caller filled with zeros because no neighbouring audio exists (the
/// first request, or the last one after Stop). Also true for no samples at all.
fn is_digital_silence(samples: &[f32]) -> bool {
    samples.iter().all(|sample| sample.abs() < 2.0 / 32_768.0)
}

#[derive(Debug)]
struct Word<'a> {
    raw: &'a str,
    normalized: String,
    /// Byte range of `raw` in the text it came from.
    start: usize,
    end: usize,
}

impl Word<'_> {
    /// Where the word's letters end, before any trailing punctuation.
    fn letters_end(&self) -> usize {
        self.end - trailing_marks(self.raw).len()
    }
}

fn words(text: &str) -> Vec<Word<'_>> {
    text.split_whitespace()
        .filter_map(|raw| {
            let normalized: String = raw
                .chars()
                .filter(|character| character.is_alphanumeric())
                .flat_map(char::to_lowercase)
                .collect();
            let start = raw.as_ptr() as usize - text.as_ptr() as usize;
            (!normalized.is_empty()).then_some(Word { raw, normalized, start, end: start + raw.len() })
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

/// Everything between two probe words that is not a letter of either: marks, spaces
/// and tokens with no letters, such as the `!` in `non ! puis`.
fn between<'a>(probe: &'a str, before: &Word<'_>, after: &Word<'_>) -> &'a str {
    &probe[before.letters_end()..after.start]
}

/// The only start index where `needle` occurs word for word in `haystack`, if
/// exactly one.
fn unique_match(haystack: &[Word<'_>], needle: &[Word<'_>]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    let mut found = None;
    for start in 0..=haystack.len() - needle.len() {
        let matched = needle
            .iter()
            .zip(&haystack[start..])
            .all(|(word, candidate)| candidate.normalized == word.normalized);
        if matched {
            if found.is_some() {
                return None;
            }
            found = Some(start);
        }
    }
    found
}

/// The request's words, when `text` ends in one full stop right after its last word:
/// not an ellipsis, not a mark standing apart, and not a dotted abbreviation or
/// identifier such as `U.S.` or `example.com.`.
fn trailing_stop_words(text: &str) -> Option<Vec<Word<'_>>> {
    let own = words(text);
    let last = own.last().filter(|_| own.len() >= EDGE_WORDS)?;
    let single_stop = trailing_marks(last.raw) == "." && !last.raw[..last.raw.len() - 1].contains('.');
    (last.end == text.len() && single_stop).then_some(own)
}

/// The request's words, when `text` starts with a plainly capitalized ordinary word
/// (`Final`, not `APK`, not quoted or bracketed) whose lowercase keeps its byte length.
fn leading_capital_words(text: &str) -> Option<Vec<Word<'_>>> {
    let own = words(text);
    let first = own.first().filter(|_| own.len() >= EDGE_WORDS)?;
    let initial = first.raw.chars().next()?;
    let mut lower = initial.to_lowercase();
    let lowered = lower.next()?;
    let plain = first.start == 0
        && initial.is_uppercase()
        && first.raw.chars().filter(|c| c.is_uppercase()).count() == 1
        && lower.next().is_none()
        && lowered.len_utf8() == initial.len_utf8();
    plain.then_some(own)
}

/// Whether `settle_trailing_edge` could change `text`, before any probe is decoded.
pub(crate) fn may_settle_trailing_edge(text: &str) -> bool {
    trailing_stop_words(text.trim_end()).is_some()
}

/// Whether `settle_leading_edge` could change `text`, before any probe is decoded.
pub(crate) fn may_settle_leading_edge(text: &str) -> bool {
    leading_capital_words(text.trim_start()).is_some()
}

/// Removes a full stop that ends `text` only because the request's audio ended there.
/// `probe` was decoded from the end of the request's own audio plus the caller's
/// trailing context.
pub(crate) fn settle_trailing_edge(text: &str, probe: &str) -> Option<String> {
    let text = text.trim_end();
    let own = trailing_stop_words(text)?;
    let probe_words = words(probe);
    let start = unique_match(&probe_words, &own[own.len() - EDGE_WORDS..])?;
    let probe_last = &probe_words[start + EDGE_WORDS - 1];
    // Nothing follows in the probe: it cannot show the sentence continuing.
    let next = probe_words.get(start + EDGE_WORDS)?;
    if !between(probe, probe_last, next).trim().is_empty() {
        return None;
    }
    Some(text[..text.len() - 1].to_owned())
}

/// Lowers a capital that starts `text` only because the request's audio began there.
/// `probe` was decoded from the caller's leading context plus the start of the
/// request's own audio.
pub(crate) fn settle_leading_edge(text: &str, probe: &str) -> Option<String> {
    let text = text.trim_start();
    let own = leading_capital_words(text)?;
    let probe_words = words(probe);
    let start = unique_match(&probe_words, &own[..EDGE_WORDS])?;
    let previous = probe_words.get(start.checked_sub(1)?)?;
    let probe_first = &probe_words[start];
    if !between(probe, previous, probe_first).trim().is_empty() {
        return None;
    }
    let initial = text.chars().next()?;
    let mut settled = String::with_capacity(text.len());
    settled.extend(initial.to_lowercase());
    settled.push_str(&text[initial.len_utf8()..]);
    // The probe must show this very word written as it will now read. A proper noun
    // stays capitalized there, and `iOS` must not become `ios`.
    let letters = |word: &str| -> String { word.chars().filter(|c| c.is_alphanumeric()).collect() };
    if letters(probe_first.raw) != letters(&settled[..own[0].end]) {
        return None;
    }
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
        // A mark set apart by a space, as French writes it, still ends the sentence.
        assert_eq!(settle_trailing_edge("Elle a dit non.", "a dit non ! Puis elle"), None);
        assert_eq!(settle_trailing_edge("Elle a dit non.", "a dit non . puis elle"), None);
    }

    #[test]
    fn a_stop_that_does_not_end_the_last_word_is_left_alone() {
        assert_eq!(settle_trailing_edge("We decided to take the. .", "to take the final one"), None);
        assert_eq!(settle_trailing_edge("We decided to take the. —", "to take the final one"), None);
        assert!(!may_settle_trailing_edge("We decided to take the. ."));
        assert!(may_settle_trailing_edge("We decided to take the. "));
    }

    #[test]
    fn a_comma_in_the_probe_leaves_the_original_boundary_alone() {
        assert_eq!(
            settle_trailing_edge("It needs a clearer.", "needs a clearer, more accurate sentence"),
            None
        );
        assert_eq!(settle_leading_edge("More accurate text.", "a clearer, more accurate text"), None);
    }

    #[test]
    fn only_the_same_words_count_as_a_match() {
        // `car` is not `cargo`: the probe may have heard a different sentence.
        assert_eq!(settle_trailing_edge("I bought a car.", "bought a cargo of fruit"), None);
        assert_eq!(
            settle_trailing_edge("We walked to the fro.", "walked to the front desk before lunch"),
            None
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
            settle_leading_edge("Puis elle est partie.", "dit non ! puis elle est"),
            None
        );
        assert_eq!(
            settle_leading_edge("Alice joined later.", "met with Alice joined later"),
            None
        );
        assert_eq!(settle_leading_edge("APK builds are ready.", "the APK builds are"), None);
        assert_eq!(settle_leading_edge("I think so.", "and I think so"), None);
        // The probe's spelling must be what the lowered word would read.
        assert_eq!(settle_leading_edge("Ios builds are ready.", "the iOS builds are"), None);
        assert_eq!(settle_leading_edge("« Final checklist", "take the « final checklist"), None);
        assert!(!may_settle_leading_edge("APK builds"));
        assert!(may_settle_leading_edge(" Final checklist"));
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

    #[test]
    fn a_second_window_must_confirm_a_continuation() {
        let before = speech(PROBE_BEFORE_CUT);
        let after = speech(PROBE_AFTER_CUT);
        for (second, expected) in [
            ("we held the checklist for Amy", Some("We held the checklist")),
            ("we held the checklist. For Amy", None),
        ] {
            let audio = probe_across(&before, &after).unwrap();
            let mut lengths = Vec::new();
            let mut decode = |samples: &mut Vec<f32>| {
                lengths.push(samples.len());
                samples.extend_from_slice(&[0.0; 320]);
                Some(if lengths.len() == 1 { "we held the checklist for Amy" } else { second }.to_owned())
            };
            let settled = audio.settle("We held the checklist.", settle_trailing_edge, &mut decode);
            assert_eq!(settled.as_deref(), expected);
            assert_eq!(lengths, [PROBE_BEFORE_CUT + PROBE_AFTER_CUT, PROBE_BEFORE_CUT + CONFIRMATION_AFTER_CUT]);
        }
    }

    fn ramp(from: usize, to: usize) -> Vec<f32> {
        (from..to).map(|i| i as f32).collect()
    }

    /// Syllable-like bursts over quiet room tone.
    fn speech(len: usize) -> Vec<f32> {
        (0..len)
            .map(|i| {
                let level = if (i / 3_200) % 2 == 0 { 0.3 } else { 0.001 };
                if (i / 16) % 2 == 0 { level } else { -level }
            })
            .collect()
    }

    fn room_tone(len: usize) -> Vec<f32> {
        (0..len).map(|i| if (i / 16) % 2 == 0 { 0.001 } else { -0.001 }).collect()
    }

    /// The request `from..to` of `recording`, framed as a caller with 3 s leading and
    /// 2 s trailing context frames it: zeros where no neighbouring audio exists.
    fn framed(recording: &[f32], from: usize, to: usize) -> EdgeAudio {
        let lead = 3_000 * SAMPLES_PER_MS;
        let trail = 2_000 * SAMPLES_PER_MS;
        let mut stream = vec![0.0; lead.saturating_sub(from)];
        stream.extend_from_slice(&recording[from.saturating_sub(lead)..(to + trail).min(recording.len())]);
        stream.resize(lead + (to - from) + trail, 0.0);
        let mut edges = EdgeAudio::new(3_000, 2_000);
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        assert!(edges.close());
        assert_eq!(own, recording[from..to]);
        edges
    }

    #[test]
    fn both_requests_at_one_cut_probe_the_same_audio() {
        let recording = speech(30 * 16_000);
        let cut = 14 * 16_000;
        let mut earlier = framed(&recording, 0, cut);
        let mut later = framed(&recording, cut, recording.len());
        let across = recording[cut - PROBE_BEFORE_CUT..cut + PROBE_AFTER_CUT].to_vec();
        let trailing = earlier.trailing_probe().unwrap();
        let leading = later.leading_probe().unwrap();
        assert_eq!(trailing.samples, across);
        assert_eq!(leading.samples, across);
        assert_eq!(trailing.confirmation_len, PROBE_BEFORE_CUT + CONFIRMATION_AFTER_CUT);
        assert_eq!(leading.confirmation_len, trailing.confirmation_len);
        assert!(earlier.leading_probe().is_none(), "the first request has nothing before it");
        assert!(later.trailing_probe().is_none(), "the last request has nothing after it");
    }

    #[test]
    fn a_side_of_the_cut_without_speech_is_not_probed() {
        let cut = 14 * 16_000;
        let mut recording = speech(cut - PROBE_BEFORE_CUT);
        recording.extend(room_tone(PROBE_BEFORE_CUT));
        recording.extend(speech(10 * 16_000));
        let mut earlier = framed(&recording, 0, cut);
        assert!(earlier.trailing_probe().is_none());
        let later = framed(&recording, cut, recording.len());
        assert!(later.leading_probe().is_none());
    }

    #[test]
    fn a_long_pause_preserves_the_original_punctuation() {
        let mut before = speech(16_000);
        let after = speech(16_000);
        before.extend(room_tone(8_000));
        assert!(can_probe_across(&before, &after));
        before.extend(room_tone(3_520));
        assert!(!can_probe_across(&before, &after));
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
            assert!(edges.close());
            assert_eq!(own, stream[lead..total - trail], "read size {read}");
            assert_eq!(edges.leading, stream[..lead]);
            assert!(edges.held.iter().eq(&stream[total - trail..]));
            assert_eq!(edges.head, stream[lead..lead + PROBE_AFTER_CUT]);
            assert!(edges.tail.iter().eq(&stream[total - trail - PROBE_BEFORE_CUT..total - trail]));
        }
    }

    #[test]
    fn declared_trailing_context_requires_a_complete_frame_and_eof() {
        let stream = ramp(0, 5 * 16_000);
        let mut edges = EdgeAudio::new(0, 2_000);
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        assert_eq!(own, stream[..3 * 16_000]);
        assert!(edges.trailing_probe().is_none());
        let mut truncated = EdgeAudio::new(1_000, 2_000);
        own.clear();
        truncated.admit(&stream[..2 * 16_000], &mut own);
        assert!(!truncated.close());
        assert!(own.is_empty());
    }

    #[test]
    fn declarations_are_clamped_and_absent_context_changes_nothing() {
        let stream = ramp(0, 16_000);
        let mut edges = EdgeAudio::new(0, 0);
        assert!(!edges.is_active());
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        assert!(edges.close());
        assert_eq!(own, stream);
        assert!(edges.leading_probe().is_none());
        assert!(edges.trailing_probe().is_none());
        let clamped = EdgeAudio::new(60_000, 60_000);
        assert_eq!(clamped.leading_wanted, MAX_LEADING_CONTEXT_MS * SAMPLES_PER_MS);
        assert_eq!(clamped.trailing_wanted, MAX_TRAILING_CONTEXT_MS * SAMPLES_PER_MS);
    }

    #[test]
    fn zero_filled_context_is_not_probed() {
        let lead = 3_000 * SAMPLES_PER_MS;
        let trail = 2_000 * SAMPLES_PER_MS;
        let speech = speech(12 * 16_000);
        let mut stream = vec![0.0; lead];
        stream.extend_from_slice(&speech);
        stream.extend(std::iter::repeat_n(0.0, trail));
        let mut edges = EdgeAudio::new(3_000, 2_000);
        let mut own = Vec::new();
        edges.admit(&stream, &mut own);
        assert!(edges.close());
        assert_eq!(own, speech);
        assert!(edges.leading_probe().is_none());
        assert!(edges.trailing_probe().is_none());
    }

    #[test]
    fn no_space_scripts_are_left_alone() {
        assert_eq!(settle_trailing_edge("我们决定。", "我们决定带上清单"), None);
    }
}
