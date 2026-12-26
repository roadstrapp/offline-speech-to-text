//! Conservative, local spelling cleanup for a preferred-word list.
//!
//! This is not Parakeet decoder bias: only a unique, very close spelling of
//! a listed single word is changed after recognition. Compound names restore
//! only their exact spelling and case, with identical punctuation. Exact correction pairs
//! remain available for larger or ambiguous recognition errors. For English
//! output, `sound_alike` may also propose short spoken windows that sound like
//! a listed name; exact matches always win over those proposals.

use crate::personal_corrections::ActiveRules;
use crate::transcript_guard::{left_boundary, match_folded, right_boundary, ProtectedText};
use sound_alike::Candidate;
use std::collections::{HashMap, HashSet};
use std::ops::Range;

#[path = "sound_alike.rs"]
pub(crate) mod sound_alike;

#[path = "granite_phrases.rs"]
pub(crate) mod granite_phrases;

/// Forms the speech models are known to write for names that users list often.
/// An entry applies only when the user lists the name itself.
const LISTED_NAME_MISHEARS: &[(&str, &str)] = &[
    ("white noise", "whemice"),
    ("white noise", "white mice"),
    ("white noise", "white nice"),
    ("white noise", "white moise"),
    ("amber", "enberost"),
];
const MAX_EXPANSION_BYTES: usize = 4096;
/// How many of a request's words, in the caller's order, may also replace a close
/// spelling. It is the size the user's own list is limited to, the size these guesses
/// were designed and measured for. Later words of a request only restore their exact
/// spelling: with a thousand ordinary words listed, a correctly recognized word is
/// too often one edit away from some other listed word.
pub(crate) const REQUEST_GUESSED_TERMS: usize = 128;

#[derive(Clone)]
struct Word<'a> {
    written: &'a str,
    folded: Vec<char>,
    /// Lowercase spelling used when a `keeps_case` request term fixes a close
    /// spelling on a lowercase token without injecting untrusted capitalization.
    folded_str: String,
    /// A close spelling of this word may be replaced, not only its exact form.
    guessed: bool,
    /// A caller-request word without orthographically distinctive casing: never
    /// rewrites the capitalization the recognizer chose.
    keeps_case: bool,
}

/// What a list may do. The user's own list restores its written form everywhere.
#[derive(Clone, Copy)]
struct Policy {
    /// Only this many leading terms may replace anything but their exact form.
    guessed_terms: usize,
    /// Only orthographically distinctive terms may rewrite capitalization; plain
    /// lowercase, simple Titlecase, ALL-CAPS, and non-distinctive phrases leave
    /// the recognizer's capitalization alone.
    distinctive_case_only: bool,
}

const OWN_LIST: Policy = Policy { guessed_terms: usize::MAX, distinctive_case_only: false };
const REQUEST: Policy = Policy { guessed_terms: REQUEST_GUESSED_TERMS, distinctive_case_only: true };

struct Phrase<'a> {
    written: &'a str,
    folded: String,
    char_count: usize,
    is_alias: bool,
}

#[cfg(test)]
pub(crate) fn apply(text: &str, terms: &[String]) -> String {
    apply_with_protected(text, terms, &[])
}

#[cfg(test)]
pub(crate) fn apply_with_protected(
    text: &str,
    terms: &[String],
    protected: &[Range<usize>],
) -> String {
    apply_with_ranges(text, terms, protected).0
}

/// Return protection in OUTPUT coordinates for the final filler pass.
#[cfg(test)]
pub(crate) fn apply_with_ranges(
    text: &str,
    terms: &[String],
    protected: &[Range<usize>],
) -> (String, Vec<Range<usize>>) {
    apply_inner(text, terms, protected, None, OWN_LIST, &ActiveRules::default())
}

/// Exact saved spellings already present in the input own their entire span.
pub(crate) fn exact_name_ranges(text: &str, terms: &[String]) -> Vec<Range<usize>> {
    let folded: Vec<_> = terms.iter().filter(|term| exact_name(term)).map(|term| term.to_lowercase()).collect();
    let mut matched = Vec::new();
    for (start, ch) in text.char_indices() {
        if !ch.is_alphanumeric() || !left_boundary(text, start) {
            continue;
        }
        for term in &folded {
            if let Some(end) = match_folded(text, start, term) {
                if right_boundary(text, end) && !compound_component(text, start, end) {
                    matched.push(start..end);
                }
            }
        }
    }
    matched
}

/// Words another app sent for this one request. Applied after the user's own list,
/// whose matches arrive in `protected`, so a request can add spellings but never
/// change or weaken what the user's list did. The first `REQUEST_GUESSED_TERMS`
/// words may also repair close misspellings and known spoken aliases; later words
/// only match their exact form (and still block close-spelling guesses). No request
/// word is matched by sound: that guess joins ordinary words into a listed name and
/// is kept for the list the user wrote. Caller vocabularies are not trusted casing
/// instructions, so only orthographically distinctive identifiers (such as CamelCase
/// words, letter-leading alphanumeric identifiers, or exact multiword phrases whose
/// cased tokens are all distinctive) rewrite capitalization; plain lowercase,
/// Titlecase, ALL-CAPS, and ordinary phrases leave the recognizer's case alone.
pub(crate) fn apply_request(
    text: &str,
    terms: &[String],
    protected: &[Range<usize>],
    active: &ActiveRules<'_>,
) -> (String, Vec<Range<usize>>) {
    apply_inner(text, terms, protected, None, REQUEST, active)
}

/// As `apply_with_ranges`, also proposing English sound-alike windows that
/// `gate` allows. No window spans one of `joins` (ascending byte offsets in
/// `text`).
pub(crate) fn apply_with_sound_alike(
    text: &str,
    terms: &[String],
    protected: &[Range<usize>],
    gate: sound_alike::Gate,
    joins: &[usize],
    active: &ActiveRules<'_>,
) -> (String, Vec<Range<usize>>) {
    apply_inner(text, terms, protected, Some((gate, joins)), OWN_LIST, active)
}

fn apply_inner<'a>(
    text: &str,
    terms: &'a [String],
    protected: &[Range<usize>],
    sound: Option<(sound_alike::Gate, &[usize])>,
    policy: Policy,
    active: &ActiveRules<'_>,
) -> (String, Vec<Range<usize>>) {
    if text.is_empty() || terms.is_empty() {
        return (text.to_string(), protected.to_vec());
    }
    let mut words = Vec::new();
    let mut phrases = Vec::new();
    // Listed words and names a sound-alike window may become.
    let mut eligible = Vec::new();
    let mut seen = HashSet::new();
    let joins = sound.map(|(_, joins)| joins).unwrap_or_default();
    for (index, term) in terms.iter().enumerate() {
        let folded = term.to_lowercase();
        if !seen.insert(folded.clone()) {
            continue;
        }
        if !policy.distinctive_case_only {
            // Mishearings of a listed name that no spelling rule can reach.
            for (name, heard) in LISTED_NAME_MISHEARS {
                if *name == folded {
                    phrases.push(Phrase {
                        written: term,
                        folded: (*heard).to_string(),
                        char_count: heard.chars().count(),
                        is_alias: true,
                    });
                }
            }
        }
        let guessed = index < policy.guessed_terms;
        let is_word = !term.is_empty() && term.chars().all(char::is_alphabetic);
        let keeps_case = policy.distinctive_case_only && !has_distinctive_case(term);
        // A non-distinctive request word past the guessed tier changes nothing itself,
        // but stays listed so its exact form still blocks a close-spelling guess.
        if keeps_case && !is_word {
            // Non-distinctive phrase casing is left to the recognizer.
            continue;
        }
        if is_word {
            let is_npub = folded == "npub";
            let folded_chars = folded.chars().collect();
            words.push(Word {
                written: term,
                folded: folded_chars,
                folded_str: folded,
                guessed,
                keeps_case,
            });
            eligible.push(term.as_str());
            if is_npub && guessed {
                let alias_written = if keeps_case { "npub" } else { term.as_str() };
                // Decoder output may split the spoken prefix into two words.
                // Keep these forms tied to the user's explicit npub entry.
                for heard in ["en pub", "en pop", "n pub", "n pop", "m pups"] {
                    phrases.push(Phrase {
                        written: alias_written,
                        folded: heard.to_string(),
                        char_count: heard.chars().count(),
                        is_alias: true,
                    });
                }
            }
        } else if exact_name(term) {
            // Exact multiword spelling/case is safe to restore without
            // guessing whether an unrelated phrase was spoken.
            phrases.push(Phrase {
                written: term,
                char_count: term.chars().count(),
                folded,
                is_alias: false,
            });
            eligible.push(term.as_str());
        }
    }
    // A bulk dictionary is particularly likely to contain ordinary words
    // that are one edit from other valid words. Keep only distinctive guesses.
    if policy.distinctive_case_only
        && words.iter().filter(|word| word.keeps_case).count() > policy.guessed_terms
    {
        for word in &mut words {
            if word.keeps_case { word.guessed = false; }
        }
        phrases.retain(|phrase| !phrase.is_alias);
    }
    if words.is_empty() && phrases.is_empty() {
        return (text.to_string(), protected.to_vec());
    }
    // Longer exact phrases win; a user's exact phrase always beats a known
    // spoken alias of the same length.
    phrases.sort_by_key(|phrase| (phrase.is_alias, std::cmp::Reverse(phrase.char_count)));

    // Exact matches are hard: nothing may overlap them. Close spellings and
    // sound-alike windows are fuzzy proposals resolved afterwards.
    let mut hard = Vec::new();
    let mut fuzzy = Vec::new();
    // Reuse the scalar buffer across candidates. Keep String's contextual
    // lowercase rules (for example Greek final sigma) when filling it.
    let mut folded = Vec::new();
    let mut offset = 0;
    let guard = ProtectedText::new(text, protected);
    while offset < text.len() {
        let ch = text[offset..].chars().next().unwrap();
        // Exact names may contain digits (or start with one). Match the whole
        // name before the alphabetic fuzzy-word scan; digits are never guessed.
        if ch.is_alphanumeric() && left_boundary(text, offset) {
            if let Some((end, written, alias)) =
                match_phrase(text, offset, &phrases, &guard, joins, policy.distinctive_case_only)
            {
                // An alias is a guess. Keep scanning so exact saved words
                // inside it can block the substitution, regardless of order.
                if alias && !policy.distinctive_case_only {
                    fuzzy.push(Candidate::new(offset..end, written));
                } else {
                    hard.push(Candidate::new(offset..end, written));
                    offset = end;
                    continue;
                }
            }
        }
        if !ch.is_alphabetic() {
            offset += ch.len_utf8();
            continue;
        }
        let start = offset;
        while offset < text.len() {
            let next = text[offset..].chars().next().unwrap();
            if !next.is_alphabetic() {
                break;
            }
            offset += next.len_utf8();
        }
        let joined_to_other_token = text[..start]
            .chars()
            .next_back()
            .is_some_and(|value| value.is_alphanumeric() || value == '_')
            || text[offset..]
                .chars()
                .next()
                .is_some_and(|value| value.is_alphanumeric() || value == '_');
        if !guard.allows(start, offset) || joined_to_other_token {
            continue;
        }
        if compound_component(text, start, offset) {
            continue;
        }
        folded.clear();
        let lower = text[start..offset].to_lowercase();
        folded.extend(lower.chars());
        let preserve_caps = policy.distinctive_case_only && is_all_caps(&text[start..offset]);
        let common = policy.distinctive_case_only && sound_alike::is_common_word(&lower);
        let first_fuzzy = fuzzy.len();
        for word in &words {
            if word.folded == folded {
                fuzzy.truncate(first_fuzzy);
                if !word.keeps_case && !preserve_caps {
                    hard.push(Candidate::new(start..offset, word.written));
                }
                break;
            }
            if !word.guessed || preserve_caps || common
                || (word.keeps_case && text[start..offset].chars().any(is_upper_or_title))
            {
                continue;
            }
            let guess_written =
                if word.keeps_case { word.folded_str.as_str() } else { word.written };
            // A few spoken identifier forms are too different from their
            // spelling for edit distance to recover. Keep these aliases
            // explicit and conditional on the user listing that identifier;
            // a general phonetic rewrite would change ordinary words.
            if known_spoken_alias(&folded, &word.folded) {
                fuzzy.push(Candidate::new(start..offset, guess_written));
                continue;
            }
            // Three common leading letters and the same ending make a one-
            // edit typo a useful guess without treating short ordinary words
            // as interchangeable. Five-letter preferred names can recover
            // an inserted vowel (Noster -> Nostr); shorter words still need
            // an explicit spoken alias. Never change grammatical suffixes.
            if word.folded.len() < 5
                || folded.len() < 5
                || word.folded.get(..3) != folded.get(..3)
                || word.folded.len().abs_diff(folded.len()) > 1
                || !one_edit_away(&word.folded, &folded)
            {
                continue;
            }
            // A different last letter is a grammatical suffix in an ordinary
            // word. A word outside the English lexicon has no such reading, so
            // a dropped or added final letter (Kotling -> Kotlin) is a mishear
            // unless it is a plural or past-tense ending.
            let ending_mishear = |l: Option<&char>| {
                l.is_some_and(|l| l.is_ascii_lowercase() && !matches!(l, 'a' | 'e' | 'i' | 'o' | 'u' | 's' | 'd'))
            };
            let relaxed_ending = sound.is_some_and(|(gate, _)| gate.single);
            if word.folded.last() != folded.last()
                && (!relaxed_ending
                    || !ending_mishear(folded.last())
                    || !ending_mishear(word.folded.last())
                    || sound_alike::is_common_word(&lower))
            {
                continue;
            }
            // An ordinary English word that happens to be one edit from a listed
            // name ("postures" vs "Postgres") must sound the same before being
            // rewritten; distinct consonant skeletons stay literal.
            if sound_alike::is_common_word(&lower) {
                let heard_key = sound_alike::fold(&lower).map(|f| sound_alike::key(&f));
                let term_key = sound_alike::fold(&word.folded_str).map(|f| sound_alike::key(&f));
                if !matches!(
                    (heard_key, term_key),
                    (Some(a), Some(b)) if sound_alike::keys_match(a.as_bytes(), b.as_bytes())
                ) {
                    continue;
                }
            }
            fuzzy.push(Candidate::new(start..offset, guess_written));
        }
        // A guessed spelling must be a whole word: letters joined to a
        // combining mark, symbol or another script are left alone.
        if fuzzy.len() > first_fuzzy
            && !sound_alike::is_stem(text, start, offset)
        {
            fuzzy.truncate(first_fuzzy);
        }
    }
    if !policy.distinctive_case_only && sound.is_some_and(|(gate, _)| gate.single) {
        slot_homophones(text, &words, &hard, &mut fuzzy, &guard, joins);
    }
    if let Some((gate, joins)) = sound.filter(|(gate, _)| gate.is_open()) {
        let terms = sound_alike::Terms::new(&eligible);
        if !terms.is_empty() {
            let tokens = sound_alike::tokens(text);
            let baseline = fuzzy.len();
            sound_alike::candidates(
                text,
                &tokens,
                &terms,
                gate,
                joins,
                |start, end| guard.allows(start, end),
                &mut fuzzy,
            );
            if active.granite() && gate.multi {
                granite_phrases::propose(text, &tokens, &eligible, active, joins, &guard, &mut fuzzy, baseline);
            }
            // A one-edit or alias match wins over any sound-alike guess
            // for the same words.
            if baseline > 0 {
                let mut spelled: Vec<Range<usize>> = fuzzy[..baseline].iter().map(|c| c.range.clone()).collect();
                spelled.sort_unstable_by_key(|range| range.start);
                spelled.dedup_by(|next, kept| {
                    let overlaps = next.start < kept.end;
                    if overlaps {
                        kept.end = kept.end.max(next.end);
                    }
                    overlaps
                });
                let mut kept = baseline;
                for index in baseline..fuzzy.len() {
                    let guess = &fuzzy[index].range;
                    let after = spelled.partition_point(|range| range.end <= guess.start);
                    if spelled.get(after).is_none_or(|range| guess.end <= range.start) {
                        fuzzy.swap(kept, index);
                        kept += 1;
                    }
                }
                fuzzy.truncate(kept);
            }
        }
    }
    resolve(&mut hard, fuzzy);
    // A shared surname or suffix can hide large changes to a short word.
    // Without language evidence, allow only one edit when joining common
    // words by sound. Apply both vetoes after resolving overlaps so that
    // rejecting one suggestion cannot promote a competing guess.
    let literals = std::cell::OnceCell::new();
    let common_only = sound.is_some_and(|(gate, _)| gate.multi_common_only);
    hard.retain(|edit| {
        (!common_only || edit.joined_edits <= 1)
            && !active.reverses(text, &edit.range, edit.written, &literals)
    });

    // Bound the whole output, not each edit, so a later shrinking edit can
    // offset an earlier growing one.
    let removed: usize = hard.iter().map(|candidate| candidate.range.len()).sum();
    let Some(output_len) = hard
        .iter()
        .try_fold(text.len() - removed, |len, candidate| len.checked_add(candidate.written.len()))
        .filter(|&len| len <= text.len().saturating_add(MAX_EXPANSION_BYTES))
    else {
        return (text.to_string(), protected.to_vec());
    };
    let mut output = String::with_capacity(output_len);
    let mut matched_ranges = Vec::with_capacity(hard.len() + protected.len());
    let mut edits = Vec::with_capacity(hard.len());
    let mut copied = 0;
    for candidate in &hard {
        output.push_str(&text[copied..candidate.range.start]);
        let output_start = output.len();
        output.push_str(candidate.written);
        matched_ranges.push(output_start..output.len());
        edits.push((candidate.range.end, output.len()));
        copied = candidate.range.end;
    }
    output.push_str(&text[copied..]);
    // Explicit replacements cannot overlap edits because the guard rejected
    // those matches. Remap their offsets using the last preceding edit.
    let mut inherited = protected.to_vec();
    inherited.sort_by_key(|range| range.start);
    let mut edit_index = 0;
    let mut delta = 0isize;
    for range in inherited {
        while let Some(&(input_end, output_end)) = edits.get(edit_index) {
            if input_end > range.start {
                break;
            }
            delta = output_end as isize - input_end as isize;
            edit_index += 1;
        }
        matched_ranges
            .push((range.start as isize + delta) as usize..(range.end as isize + delta) as usize);
    }
    matched_ranges.sort_by_key(|range| range.start);
    (output, matched_ranges)
}

/// A short listed name (Sol) that the recognizer writes as a common word one
/// letter away (so). The word alone is far too ordinary to change, so it is only
/// proposed where the listing itself marks a name slot: after another listed name
/// in a list ("Opus, then Neon, then so."), or as the object of a request to a
/// person ("ask so to review") when another listed name appears in the text. The
/// heard word must be missing a final consonant and either end its clause
/// or lead into a verb.
fn slot_homophones<'a>(
    text: &str,
    words: &[Word<'a>],
    hard: &[Candidate<'a>],
    fuzzy: &mut Vec<Candidate<'a>>,
    guard: &ProtectedText,
    joins: &[usize],
) {
    const SEPARATORS: [&str; 3] = ["then", "and", "or"];
    const ASKS: [&str; 4] = ["ask", "tell", "ping", "cc"];
    const ANCHOR_BYTES: usize = 120;
    let mut by_stem: HashMap<&[char], Vec<&str>> = HashMap::new();
    for word in words.iter().filter(|w| w.guessed && !w.keeps_case && (3..=4).contains(&w.folded.len())) {
        let Some((&last, stem)) = word.folded.split_last() else { continue };
        if last.is_ascii_lowercase() && !matches!(last, 'a' | 'e' | 'i' | 'o' | 'u') {
            by_stem.entry(stem).or_default().push(word.written);
        }
    }
    if by_stem.is_empty() {
        return;
    }
    let named_spans: HashSet<_> = hard.iter().chain(fuzzy.iter())
        .map(|candidate| (candidate.range.start, candidate.range.end))
        .collect();
    let named_words: HashSet<_> = words.iter().map(|word| word.folded_str.as_str()).collect();
    let mut tokens: Vec<(usize, usize)> = Vec::new();
    let mut start = None;
    for (at, ch) in text.char_indices().chain(std::iter::once((text.len(), ' '))) {
        match (ch.is_alphabetic(), start) {
            (true, None) => start = Some(at),
            (false, Some(from)) => {
                tokens.push((from, at));
                start = None;
            }
            _ => {}
        }
    }
    let lower = |index: usize| text[tokens[index].0..tokens[index].1].to_lowercase();
    let named = |index: usize| {
        named_spans.contains(&tokens[index]) || named_words.contains(lower(index).as_str())
    };
    let gap_is_plain = |from: usize, to: usize| {
        let next = joins.partition_point(|&join| join < from);
        joins.get(next).is_none_or(|&join| join > to)
            && text[from..to].chars().all(|c| matches!(c, ' ' | '\t' | ','))
    };
    let mut found = Vec::new();
    for index in 1..tokens.len() {
        let (from, to) = tokens[index];
        if !(2..=4).contains(&(to - from)) {
            continue;
        }
        let heard = lower(index);
        let chars: Vec<char> = heard.chars().collect();
        let Some(spellings) = by_stem.get(chars.as_slice()) else { continue };
        if !sound_alike::is_common_word(&heard)
            || matches!(heard.as_str(), "me" | "us" | "him" | "her" | "you" | "them" | "it" | "no" | "not")
            || !guard.allows(from, to)
            || !sound_alike::is_stem(text, from, to)
            || compound_component(text, from, to)
        {
            continue;
        }
        let boundary = joins.partition_point(|&join| join < to);
        let context_end = joins.get(boundary).copied().unwrap_or(text.len());
        let rest = text[to..context_end].trim_start_matches(' ');
        let ends_clause = rest.starts_with(['.', '?', '!', ';'])
            || (context_end == text.len() && rest.trim_end_matches([',', ' ']).is_empty());
        let leads_verb = tokens.get(index + 1).is_some_and(|&(next_start, next_end)| {
            next_end <= context_end && text[to..next_start].bytes().all(|byte| byte == b' ')
                && text[next_start..next_end].eq_ignore_ascii_case("to")
        });
        if !(ends_clause || leads_verb) || !gap_is_plain(tokens[index - 1].1, from) {
            continue;
        }
        let previous = lower(index - 1);
        let in_list = if SEPARATORS.contains(&previous.as_str()) {
            index >= 2 && !text[tokens[index - 1].1..from].contains(',')
                && gap_is_plain(tokens[index - 2].1, tokens[index - 1].0) && named(index - 2)
        } else {
            text[tokens[index - 1].1..from].contains(',') && named(index - 1)
        };
        let first = hard.partition_point(|candidate| candidate.range.end < from.saturating_sub(ANCHOR_BYTES));
        for &written in spellings {
            let asked = ASKS.contains(&previous.as_str())
                && hard[first..].iter().take_while(|candidate| {
                    candidate.range.start <= to.saturating_add(ANCHOR_BYTES)
                }).any(|candidate| {
                    let context = if candidate.range.end <= from {
                        candidate.range.end..from
                    } else if to <= candidate.range.start {
                        to..candidate.range.start
                    } else {
                        return false;
                    };
                    candidate.written != written
                        && !text[context].contains(['.', '?', '!', '\n'])
                        && !sound_alike::spans_join(
                            joins, from.min(candidate.range.start), to.max(candidate.range.end),
                        )
                });
            if in_list || asked {
                found.push(Candidate::new(from..to, written));
            }
        }
    }
    fuzzy.extend(found);
}

/// Add each fuzzy cluster that one written form covers whole to `hard`.
/// Fuzzy proposals overlapping an exact match are dropped. Overlapping
/// proposals form a cluster; it is applied only if every proposal spanning
/// the entire cluster names the same listed word, otherwise nothing changes.
fn resolve<'a>(hard: &mut Vec<Candidate<'a>>, mut fuzzy: Vec<Candidate<'a>>) {
    fuzzy.retain(|candidate| {
        let index = hard.partition_point(|exact| exact.range.end <= candidate.range.start);
        hard.get(index).map_or(true, |exact| exact.range.start >= candidate.range.end)
    });
    fuzzy.sort_by_key(|candidate| (candidate.range.start, std::cmp::Reverse(candidate.range.end)));
    let mut first = 0;
    while first < fuzzy.len() {
        let span_start = fuzzy[first].range.start;
        let mut span_end = fuzzy[first].range.end;
        let mut next = first + 1;
        while next < fuzzy.len() && fuzzy[next].range.start < span_end {
            span_end = span_end.max(fuzzy[next].range.end);
            next += 1;
        }
        let mut covering = fuzzy[first..next]
            .iter()
            .filter(|candidate| candidate.range == (span_start..span_end));
        if let Some(chosen) = covering.next() {
            if covering.all(|other| other.written == chosen.written) {
                hard.push(chosen.clone());
            }
        }
        first = next;
    }
    hard.sort_by_key(|candidate| candidate.range.start);
}

fn match_phrase<'a>(
    text: &str,
    start: usize,
    phrases: &[Phrase<'a>],
    guard: &ProtectedText,
    joins: &[usize],
    preserve_caps: bool,
) -> Option<(usize, &'a str, bool)> {
    for phrase in phrases {
        let Some(end) = match_folded(text, start, &phrase.folded) else {
            continue;
        };
        if phrase.is_alias
            && (sound_alike::spans_join(joins, start, end)
                || (matches!(phrase.folded.as_str(), "white mice" | "white nice")
                    && !has_product_suffix(text, end, joins)))
        {
            continue;
        }
        if right_boundary(text, end)
            && guard.allows(start, end)
            && !compound_component(text, start, end)
            && (!preserve_caps || (!overwrites_all_caps(&text[start..end], phrase.written)
                && !(phrase.is_alias && phrase.written == "npub"
                    && text[start..end].chars().any(is_upper_or_title))))
        {
            return Some((end, phrase.written, phrase.is_alias));
        }
    }
    None
}

fn has_product_suffix(text: &str, end: usize, joins: &[usize]) -> bool {
    let tail = &text[end..];
    let word_tail = tail.trim_start_matches([' ', '\t']);
    let start = text.len() - word_tail.len();
    let word_end = word_tail.find(|ch: char| !ch.is_alphabetic()).unwrap_or(word_tail.len());
    let suffix = &word_tail[..word_end];
    let join = joins.partition_point(|&join| join < end);
    start > end
        && (suffix.eq_ignore_ascii_case("app") || suffix.eq_ignore_ascii_case("android"))
        && right_boundary(text, start + word_end)
        && joins.get(join).is_none_or(|&join| join >= start + word_end)
}

fn exact_name(term: &str) -> bool {
    let chars: Vec<char> = term.chars().collect();
    chars.iter().any(|ch| ch.is_alphabetic())
        && chars.iter().enumerate().all(|(index, ch)| {
            ch.is_alphanumeric()
                || (matches!(ch, ' ' | '-' | '\'' | '‘' | '’')
                    && index > 0
                    && index + 1 < chars.len()
                    && chars[index - 1].is_alphanumeric()
                    && chars[index + 1].is_alphanumeric())
        })
}

fn is_all_caps(text: &str) -> bool {
    text.chars().any(is_upper_or_title) && !text.chars().any(char::is_lowercase)
}

fn overwrites_all_caps(text: &str, written: &str) -> bool {
    text.split_whitespace().zip(written.split_whitespace())
        .any(|(source, target)| is_all_caps(source) && source != target)
}

fn is_upper_or_title(ch: char) -> bool {
    ch.is_uppercase() || (!ch.is_lowercase() && ch.to_lowercase().ne(std::iter::once(ch)))
}

/// True when a caller term has orthographically distinctive casing across every
/// cased token: CamelCase words (`GitHub`, `iOS`, `McDonald's`, `ÜberApp`,
/// `МоскваСити`) or letter-leading alphanumeric codes (`GPT-4o`, `UTF-8`,
/// `OAuth2`, `K8s`). Rejects lowercase, Titlecase, ALL-CAPS, pluralized
/// acronyms (`ITs`), sticky-shift typos (`THis`), 2-char typos (`tO`, `iT`),
/// and digit-leading ordinals/times (`1ST`, `5PM`).
fn has_distinctive_case(term: &str) -> bool {
    let is_cased = |ch: char| ch.is_lowercase() || is_upper_or_title(ch);
    let is_camel = |seg: &str| {
        let mut seen_lower = false;
        seg.chars().count() >= 3
            && seg.chars().all(char::is_alphabetic)
            // Never interpret mistyped casing of an ordinary English function
            // word as a distinctive identifier (e.g. aND or tHe).
            && !sound_alike::is_function_word(&seg.to_lowercase())
            && seg.chars().any(|ch| {
                seen_lower |= ch.is_lowercase();
                seen_lower && ch.is_uppercase()
            })
    };
    let is_distinctive_token = |token: &str| {
        let base = ["'s", "’s", "‘s"]
            .into_iter()
            .find_map(|suffix| token.strip_suffix(suffix))
            .unwrap_or(token);
        if !base.chars().any(|ch| matches!(ch, '\'' | '‘' | '’'))
            && base.chars().next().is_some_and(char::is_alphabetic)
            && base.chars().any(|ch| ch.is_ascii_digit())
            && base.chars().any(char::is_uppercase)
        {
            return true;
        }
        let mut saw = false;
        for seg in base.split('-') {
            if is_camel(seg) {
                saw = true;
            } else if seg.chars().any(is_cased) {
                return false;
            }
        }
        saw
    };
    let mut saw = false;
    for token in term.split(' ') {
        if is_distinctive_token(token) {
            saw = true;
        } else if token.chars().any(is_cased) {
            return false;
        }
    }
    saw
}

fn compound_component(text: &str, start: usize, end: usize) -> bool {
    let before = text[..start].chars().next_back();
    if before == Some('-') || text[end..].starts_with('-') {
        return true;
    }
    // A possessive suffix may follow a corrected name, but neither half of
    // an unknown apostrophe-joined name is a fuzzy spelling candidate.
    if matches!(before, Some('\'' | '‘' | '’')) {
        let prefix = &text[..start - before.unwrap().len_utf8()];
        if prefix.chars().next_back().is_some_and(char::is_alphabetic) {
            return true;
        }
    }
    if let Some(quote @ ('\'' | '‘' | '’')) = text[end..].chars().next() {
        let tail = &text[end + quote.len_utf8()..];
        if tail.chars().next().is_some_and(char::is_alphabetic)
            && !(tail.starts_with('s') && right_boundary(tail, 1))
        {
            return true;
        }
    }
    false
}

fn known_spoken_alias(candidate: &[char], preferred: &[char]) -> bool {
    // Speech models may render the name of the Nostr public-key prefix as
    // "enpub" or "enpop". These are whole-token aliases, not a general
    // English sound-alike rule. They apply only when npub is in the user's
    // private preferred-word list and only outside protected text.
    preferred == ['n', 'p', 'u', 'b']
        && (candidate == ['e', 'n', 'p', 'u', 'b'] || candidate == ['e', 'n', 'p', 'o', 'p'])
}

fn one_edit_away(a: &[char], b: &[char]) -> bool {
    if a == b || a.len().abs_diff(b.len()) > 1 {
        return false;
    }
    if a.len() == b.len() {
        let mut first = None;
        let mut second = None;
        for index in 0..a.len() {
            if a[index] != b[index] {
                if first.is_none() {
                    first = Some(index);
                } else if second.is_none() {
                    second = Some(index);
                } else {
                    return false;
                }
            }
        }
        return match (first, second) {
            (Some(_), None) => true,
            (Some(left), Some(right)) => {
                right == left + 1 && a[left] == b[right] && a[right] == b[left]
            }
            _ => false,
        };
    }
    let (long, short) = if a.len() > b.len() { (a, b) } else { (b, a) };
    let mut i = 0;
    let mut j = 0;
    let mut skipped = false;
    while i < long.len() && j < short.len() {
        if long[i] == short[j] {
            i += 1;
            j += 1;
        } else if skipped {
            return false;
        } else {
            skipped = true;
            i += 1;
        }
    }
    true
}
