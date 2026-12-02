//! Bounded exact transcript corrections shared by every model family.
//!
//! Recognition hints are backend-specific. These rules are deliberately
//! post-processing instead: Parakeet and other models get the same explicit,
//! opt-in behavior without pretending that the runtime supports hotwords.
//! Malformed or ambiguous files are ignored. Legacy rows that change a number
//! are skipped so unrelated valid rows still work. Rule content is never logged.

use crate::transcript_guard::{left_boundary, match_folded, right_boundary, ProtectedText};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::path::Path;

pub(crate) const FILE_NAME: &str = "personal_corrections";
pub(crate) const ENABLED_FILE_NAME: &str = "personal_corrections_enabled";
const MAX_FILE_BYTES: u64 = 384 * 1024;
const MAX_RULES: usize = 32_768;
const INDEX_THRESHOLD: usize = 32;
const MAX_SIDE_CHARS: usize = 80;
const MAX_TOTAL_EXPANSION_BYTES: usize = 4096;

#[derive(Clone, Debug, PartialEq)]
pub(crate) struct Rule {
    heard_folded: String,
    heard_char_count: usize,
    written: String,
}

pub(crate) fn load(files_dir: &Path) -> Option<Vec<Rule>> {
    if !files_dir.join(ENABLED_FILE_NAME).is_file() {
        return None;
    }
    let path = files_dir.join(FILE_NAME);
    let metadata = std::fs::metadata(&path).ok()?;
    if !metadata.is_file() || metadata.len() > MAX_FILE_BYTES {
        return None;
    }
    let mut raw = String::new();
    std::fs::File::open(path)
        .ok()?
        .take(MAX_FILE_BYTES + 1)
        .read_to_string(&mut raw)
        .ok()?;
    parse_rows(&raw, true).ok().filter(|rules| !rules.is_empty())
}

#[cfg(test)]
pub(crate) fn parse(raw: &str) -> Result<Vec<Rule>, ()> {
    parse_rows(raw, false)
}

fn parse_rows(raw: &str, allow_inactive: bool) -> Result<Vec<Rule>, ()> {
    if raw.len() as u64 > MAX_FILE_BYTES {
        return Err(());
    }
    let mut rules = Vec::new();
    let mut seen = HashSet::new();
    let mut legacy_sources = HashMap::<String, usize>::new();
    let mut legacy_indices = Vec::new();
    for line in raw.lines() {
        if contains_unsafe_character(line) {
            return Err(());
        }
        let trimmed = line.trim_matches(dictionary_space);
        if trimmed.is_empty() {
            continue;
        }
        let mut pieces = trimmed.split("=>");
        let heard = normalize(pieces.next().ok_or(())?);
        let written = normalize(pieces.next().ok_or(())?);
        if pieces.next().is_some()
            || heard.is_empty()
            || written.is_empty()
            || heard.chars().count() > MAX_SIDE_CHARS
            || written.chars().count() > MAX_SIDE_CHARS
            || contains_unsafe_character(&heard)
            || contains_unsafe_character(&written)
        {
            return Err(());
        }
        let heard_char_count = heard.chars().count();
        let heard_folded = heard.to_lowercase();
        if !seen.insert(heard_folded.clone()) || seen.len() > MAX_RULES {
            return Err(());
        }
        // An older editor could save a nonbreaking-space-only side. Leave
        // that row editable while applying the other saved corrections.
        if heard.chars().all(char::is_whitespace) || written.chars().all(char::is_whitespace) {
            if allow_inactive {
                continue;
            }
            return Err(());
        }
        let legacy_source = if heard.chars().any(nonbreaking_space) {
            let source = legacy_space_form(&heard);
            let source_char_count = source.chars().count();
            let source_folded = source.to_lowercase();
            *legacy_sources.entry(source_folded.clone()).or_default() += 1;
            Some((source_folded, source_char_count))
        } else {
            None
        };
        // Old numeric mismatches remain in the alias collision count.
        if digits(&heard) != digits(&written) {
            if allow_inactive {
                continue;
            }
            return Err(());
        }
        if let Some((source, char_count)) = legacy_source {
            legacy_indices.push(rules.len());
            rules.push(Rule {
                heard_folded: source,
                heard_char_count: char_count,
                written: legacy_space_form(&written),
            });
        }
        rules.push(Rule {
            heard_folded,
            heard_char_count,
            written,
        });
    }
    // Keep the historical output for a singleton ordinary-space source.
    // A source involved in a legacy collision now uses its literal pair.
    for rule in &mut rules {
        if rule.written.chars().any(nonbreaking_space)
            && !rule.heard_folded.chars().any(nonbreaking_space)
            && !legacy_sources.contains_key(&rule.heard_folded)
        {
            rule.written = legacy_space_form(&rule.written);
        }
    }
    // Keep an ordinary-space alias only if no other saved form claims it.
    // Retaining aliases in place keeps their original file order.
    if !legacy_indices.is_empty() {
        let mut aliases = legacy_indices.into_iter().peekable();
        let mut index = 0;
        rules.retain(|rule| {
            let is_alias = aliases.next_if_eq(&index).is_some();
            index += 1;
            !is_alias
                || (!seen.contains(&rule.heard_folded)
                    && legacy_sources.get(&rule.heard_folded) == Some(&1))
        });
    }
    // Longest exact source wins when rules overlap. The stable tie break keeps
    // the user's file order for sources with the same character length.
    rules.sort_by_key(|rule| std::cmp::Reverse(rule.heard_char_count));
    Ok(rules)
}

#[cfg(test)]
pub(crate) fn apply(text: &str, rules: &[Rule]) -> String {
    apply_with_ranges(text, rules).0
}

/// Return replacement ranges so later spelling cleanup preserves exact rules.
pub(crate) fn apply_with_ranges(
    text: &str,
    rules: &[Rule],
) -> (String, Vec<std::ops::Range<usize>>) {
    let (result, protected, _) = apply_recording(text, rules);
    (result, protected)
}

/// As `apply_with_ranges`, also moving `joins` (byte offsets in `text`) to
/// output offsets. A join strictly inside a replaced span is dropped.
pub(crate) fn apply_with_joins(
    text: &str,
    rules: &[Rule],
    joins: &mut Vec<usize>,
) -> (String, Vec<std::ops::Range<usize>>) {
    let (result, protected, edits) = apply_recording(text, rules);
    joins.retain_mut(|join| {
        let index = edits.partition_point(|edit| edit.input_end <= *join);
        if edits
            .get(index)
            .is_some_and(|edit| edit.input_start < *join)
        {
            return false;
        }
        if let Some(edit) = index.checked_sub(1).map(|before| &edits[before]) {
            *join = *join - edit.input_end + edit.output_end;
        }
        true
    });
    (result, protected)
}

struct Edit {
    input_start: usize,
    input_end: usize,
    output_end: usize,
}

/// Sorted folded keys let us discard the whole nonmatching range at each
/// byte, even when thousands of rules begin with the same word.
struct RuleIndex<'a> {
    keys: Vec<(Cow<'a, str>, usize)>,
}

impl<'a> RuleIndex<'a> {
    fn new(rules: &'a [Rule]) -> Self {
        let mut keys: Vec<_> = rules
            .iter()
            .enumerate()
            .map(|(index, rule)| {
                let folded = rule.heard_folded.as_str();
                let key = if folded.contains('ς') {
                    Cow::Owned(folded.replace('ς', "σ"))
                } else {
                    Cow::Borrowed(folded)
                };
                (key, index)
            })
            .collect();
        keys.sort_unstable_by(|a, b| a.0.cmp(&b.0));
        Self { keys }
    }

    fn find(
        &self,
        rules: &[Rule],
        text: &str,
        start: usize,
        guard: &ProtectedText,
    ) -> Option<(usize, usize)> {
        let mut keys = self.keys.as_slice();
        let mut depth = 0;
        let mut best = None;
        for ch in text[start..].chars() {
            for lower in ch.to_lowercase() {
                // Match both Greek sigma forms in the index. The final
                // check uses the original contextual case matching.
                let canonical = if lower == 'ς' { 'σ' } else { lower };
                for &byte in canonical.encode_utf8(&mut [0; 4]).as_bytes() {
                    let at_depth =
                        |key: &(Cow<'_, str>, usize)| key.0.as_bytes().get(depth).copied();
                    let first = keys.partition_point(|key| at_depth(key) < Some(byte));
                    keys = &keys[first..];
                    let last = keys.partition_point(|key| at_depth(key) == Some(byte));
                    keys = &keys[..last];
                    if keys.is_empty() {
                        return best;
                    }
                    if let [(_, index)] = keys {
                        if best.is_none_or(|(previous, _)| *index < previous) {
                            if let Some(end) = match_end(&rules[*index], text, start, guard) {
                                return Some((*index, end));
                            }
                        }
                        return best;
                    }
                    depth += 1;
                }
            }
            for (_, index) in keys.iter().take_while(|(key, _)| key.len() == depth) {
                if best.is_none_or(|(previous, _)| *index < previous) {
                    if let Some(end) = match_end(&rules[*index], text, start, guard) {
                        best = Some((*index, end));
                    }
                }
            }
        }
        best
    }
}

fn match_end(rule: &Rule, text: &str, start: usize, guard: &ProtectedText) -> Option<usize> {
    let end = match_folded(text, start, &rule.heard_folded)?;
    (right_boundary(text, end) && guard.allows(start, end)).then_some(end)
}

fn apply_recording(text: &str, rules: &[Rule]) -> (String, Vec<std::ops::Range<usize>>, Vec<Edit>) {
    let mut edits = Vec::new();
    if text.is_empty() || rules.is_empty() {
        return (text.to_string(), Vec::new(), edits);
    }
    let mut result = String::with_capacity(text.len());
    let mut protected = Vec::new();
    let mut offset = 0;
    let guard = ProtectedText::new(text, &[]);
    let index = (rules.len() > INDEX_THRESHOLD).then(|| RuleIndex::new(rules));
    while offset < text.len() {
        let current = text[offset..]
            .chars()
            .next()
            .expect("valid character boundary");
        let replacement = left_boundary(text, offset)
            .then(|| match &index {
                Some(index) => index.find(rules, text, offset, &guard),
                None => rules.iter().enumerate().find_map(|(index, rule)| {
                    match_end(rule, text, offset, &guard).map(|end| (index, end))
                }),
            })
            .flatten();
        if let Some((index, end)) = replacement {
            let start = result.len();
            result.push_str(&rules[index].written);
            protected.push(start..result.len());
            edits.push(Edit {
                input_start: offset,
                input_end: end,
                output_end: result.len(),
            });
            offset = end;
            if result.len() > text.len().saturating_add(MAX_TOTAL_EXPANSION_BYTES) {
                return (text.to_string(), Vec::new(), Vec::new());
            }
        } else {
            result.push(current);
            offset += current.len_utf8();
        }
    }
    (result, protected, edits)
}

fn normalize(value: &str) -> String {
    value.split(dictionary_space).filter(|word| !word.is_empty()).collect::<Vec<_>>().join(" ")
}

fn dictionary_space(character: char) -> bool {
    // The Java editor deliberately preserves these nonbreaking spaces in
    // dictionary entries. Distinct saved forms must stay distinct here.
    character.is_whitespace() && !nonbreaking_space(character)
}

fn nonbreaking_space(character: char) -> bool {
    matches!(character, '\u{00a0}' | '\u{2007}' | '\u{202f}')
}

fn legacy_space_form(value: &str) -> String {
    value.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn contains_unsafe_character(value: &str) -> bool {
    value.chars().any(|character| {
        character.is_control() || matches!(character, '"' | '\'' | '‘' | '’' | '“' | '”')
    })
}

fn digits(value: &str) -> String {
    value
        .chars()
        .filter(|character| character.is_numeric())
        .collect()
}
