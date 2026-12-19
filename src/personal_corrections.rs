//! Bounded exact transcript corrections shared by every model family.
//!
//! Recognition hints are backend-specific. These rules are deliberately
//! post-processing instead: Parakeet and other models get the same exact replacement
//! behavior without pretending that the runtime supports hotwords.
//! Malformed or ambiguous files are ignored. Legacy rows that change a number
//! are skipped so unrelated valid rows still work. Rule content is never logged.

use crate::transcript_guard::{left_boundary, match_folded, right_boundary, ProtectedText};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::ops::Range;
use std::path::Path;

pub(crate) const FILE_NAME: &str = "personal_corrections";
pub(crate) const DISABLED_FILE_NAME: &str = "personal_corrections_disabled";
const MAX_FILE_BYTES: u64 = 384 * 1024;
const MAX_RULES: usize = 32_768;
const FILLERS: &[&str] = &[" um ", " uh ", " um, ", " uh, ", " [um] ", " [uh] ", " (uh) ", " (um) "];
const INDEX_THRESHOLD: usize = 32;
const MAX_SIDE_CHARS: usize = 80;
const MAX_TOTAL_EXPANSION_BYTES: usize = 4096;

#[derive(Clone, Debug, PartialEq)]
pub(crate) struct Rule {
    heard_folded: String,
    heard_char_count: usize,
    written: String,
}

/// A suggestion must never turn a user's intended spelling back into
/// the exact error they corrected. Index only when a suggestion arrives.
#[derive(Default)]
pub(crate) struct ActiveRules<'a> {
    granite: bool,
    rules: &'a [Rule],
    index: std::cell::OnceCell<Directions<'a>>,
}

#[derive(Default)]
struct Directions<'a> {
    by_source: HashMap<&'a str, &'a str>,
    context: HashMap<&'a str, Vec<Context<'a>>>,
}

struct Context<'a> {
    prefix: &'a str,
    suffix: &'a str,
    expected: String,
}

// Compare whole words. Both sides must have a nonempty changed center.
fn common_edges(heard: &str, written: &str) -> Option<(usize, usize)> {
    let left: usize = heard.split_inclusive(' ').zip(written.split_inclusive(' '))
        .take_while(|(a, b)| a == b && a.ends_with(' '))
        .map(|(a, _)| a.len()).sum();
    let right: usize = heard[left..].rsplit(' ').zip(written[left..].rsplit(' '))
        .take_while(|(a, b)| a == b)
        .map(|(a, _)| a.len() + 1).sum();
    if left + right == 0 || left + right >= heard.len() || left + right >= written.len() {
        return None;
    }
    Some((left, right))
}

impl<'a> Directions<'a> {
    fn new(rules: &'a [Rule]) -> Self {
        let mut index = Self::default();
        for rule in rules {
            let heard = rule.heard_folded.as_str();
            index.by_source.insert(heard, &rule.written);
            if !heard.contains(' ') {
                continue;
            }
            // In "open Kotlin now => open Kotolin now", the proposed
            // spelling can be just "Kotlin". Record both surrounding words.
            let written = rule.written.to_lowercase();
            let Some((left, right)) = common_edges(heard, &written) else { continue };
            let end = heard.len() - right;
            index.context.entry(&heard[left..end]).or_default().push(Context {
                prefix: &heard[..left],
                suffix: &heard[end..],
                expected: written[left..written.len() - right].to_owned(),
            });
        }
        index
    }
}

fn context_bytes(mut chars: impl Iterator<Item = char>, mut remaining: usize) -> Option<usize> {
    let mut bytes = 0;
    while remaining > 0 {
        let ch = chars.next()?;
        remaining = remaining.checked_sub(ch.to_lowercase().count())?;
        bytes += ch.len_utf8();
    }
    Some(bytes)
}

impl<'a> ActiveRules<'a> {
    pub(crate) fn new(rules: Option<&'a [Rule]>, granite: bool) -> Self {
        Self { granite, rules: rules.unwrap_or_default(), ..Default::default() }
    }

    pub(crate) fn apply_exact(
        &self, text: &str, joins: &mut Vec<usize>,
    ) -> (String, Vec<std::ops::Range<usize>>) {
        if !self.granite {
            return if joins.is_empty() {
                apply_with_ranges(text, self.rules)
            } else {
                apply_with_joins(text, self.rules, joins)
            };
        }
        let (result, protected, edits) = apply_recording(text, self.rules, Some(joins));
        remap_joins(joins, &edits);
        (result, protected)
    }

    pub(crate) fn granite(&self) -> bool {
        self.granite
    }

    pub(crate) fn examples(&self) -> impl Iterator<Item = (&str, &str)> {
        self.rules.iter().map(|rule| (rule.heard_folded.as_str(), rule.written.as_str()))
    }

    pub(crate) fn has_rules(&self) -> bool {
        !self.rules.is_empty()
    }

    /// The editor accepts what the user sees, which may contain initials
    /// absent from the raw transcript. Apply only matches touching those
    /// initials, once, on immutable text. Raw and acoustic writes are final.
    pub(crate) fn apply_formatted(
        &self,
        text: String,
        raw_len: usize,
        formatted: &[Range<usize>],
        protected: &mut Vec<Range<usize>>,
        joins: &mut [usize],
    ) -> String {
        if self.rules.is_empty() || formatted.is_empty() {
            return text;
        }
        let guard = RuleGuard {
            granite: self.granite,
            literals: ProtectedText::new(&text, protected),
            formatted: Some((formatted, joins)),
        };
        let limit = raw_len.saturating_add(MAX_TOTAL_EXPANSION_BYTES);
        let (output, writes, edits) = apply_matching(&text, self.rules, &guard, joins, limit);
        if edits.is_empty() || output.len() > limit {
            return text;
        }
        remap_disjoint(&edits, joins, protected, writes);
        output
    }

    // Only bridge separators that English cleanup itself can remove, or
    // horizontal spacing the editor normalizes. Never rescan suggested text.
    pub(crate) fn apply_gaps(
        &self, text: String, raw_len: usize, protected: &mut Vec<Range<usize>>,
        joins: &mut [usize], english: bool, terms: &[String],
    ) -> String {
        use crate::preferred_terms::{exact_name_ranges, granite_phrases::prose, sound_alike};
        if (self.rules.is_empty() && terms.is_empty()) || !(text.contains("  ") || text.contains('\t')
            || (english && FILLERS.iter().any(|gap| text.contains(gap))))
        {
            return text;
        }
        let guard = ProtectedText::new(&text, protected);
        let names = std::cell::OnceCell::new();
        let limit = raw_len.saturating_add(MAX_TOTAL_EXPANSION_BYTES);
        let tokens = sound_alike::tokens(&text);
        let mut output = String::new();
        let mut edits = Vec::new();
        let mut writes = Vec::new();
        let mut copied = 0;
        for (i, first) in tokens.list.iter().enumerate() {
            let start = first.stem.start;
            if start < copied { continue; }
            // Up to four words with one extra hesitation. Look up only
            // windows containing an actual formatting change, longest first.
            let mut heard = String::new();
            let mut changed = false;
            let mut exact = None;
            let mut preferred = None;
            let mut end = first.stem.end;
            let mut j = i + 1;
            for _ in 1..4 {
                let Some(mut last) = tokens.list.get(j) else { break };
                let mut gap = &text[end..last.stem.start];
                if english {
                    if let Some(next) = tokens.list.get(j + 1) {
                        let space = &text[end..next.stem.start];
                        if FILLERS.contains(&space) {
                            let saved = names.get_or_init(|| ProtectedText::new(&text,
                                &exact_name_ranges(&text, terms)));
                            if !saved.allows(end, next.stem.start) { break; }
                            gap = space;
                            last = next;
                            j += 1;
                        }
                    }
                }
                if gap.is_empty() || !(gap.bytes().all(|c| matches!(c, b' ' | b'\t'))
                    || (english && FILLERS.contains(&gap))) { break; }
                if last.stem.end - start > 4 * MAX_SIDE_CHARS { break; }
                if heard.is_empty() { heard.push_str(&text[first.stem.clone()]); }
                heard.push(' ');
                heard.push_str(&text[last.stem.clone()]);
                end = last.stem.end;
                j += 1;
                changed |= gap != " ";
                if !changed { continue; }
                if !guard.allows(start, end) || sound_alike::spans_join(joins, start, end) { break; }
                if !prose(&text, start, end) { continue; }
                let folded = heard.to_lowercase();
                let index = self.index.get_or_init(|| Directions::new(self.rules));
                if let Some(&written) = index.by_source.get(folded.as_str()) {
                    if !already_written(&folded, written, &text, start, end, &guard) {
                        exact = Some((end, written));
                    }
                }
                if let Some(term) = terms.iter().find(|t| t.eq_ignore_ascii_case(&heard)) {
                    preferred = Some((end, term.as_str()));
                }
            }
            if let Some((end, written)) = exact.or(preferred) {
                output.push_str(&text[copied..start]);
                let at = output.len();
                output.push_str(written);
                if output.len() > limit { return text; }
                writes.push(at..output.len());
                edits.push(Edit { input_start: start, input_end: end, output_end: output.len() });
                copied = end;
            }
        }
        if edits.is_empty() || output.len().saturating_add(text.len() - copied)
            > limit { return text; }
        output.push_str(&text[copied..]);
        remap_disjoint(&edits, joins, protected, writes);
        output
    }


    pub(crate) fn reverses(
        &self, text: &str, span: &std::ops::Range<usize>, after: &str,
        literals: &std::cell::OnceCell<ProtectedText>,
    ) -> bool {
        if self.rules.is_empty() || &text[span.clone()] == after {
            return false;
        }
        // Treat extra spaces inside a proposed phrase just as we do for
        // exact matches. Keep the surrounding words for contextual rules,
        // and never reuse byte offsets from the original text after folding.
        let raw = &text[span.clone()];
        if self.granite && (raw.contains("  ") || raw.contains('\t')) {
            let from = text[..span.start].char_indices().rev().nth(MAX_SIDE_CHARS)
                .map_or(0, |(offset, _)| offset);
            let to = text[span.end..].char_indices().nth(MAX_SIDE_CHARS + 1)
                .map_or(text.len(), |(offset, _)| span.end + offset);
            let mut context = text[from..span.start].to_owned();
            let start = context.len();
            context.push_str(&raw.split_ascii_whitespace().collect::<Vec<_>>().join(" "));
            let end = context.len();
            context.push_str(&text[span.end..to]);
            return self.reverses(&context, &(start..end), after, &std::cell::OnceCell::new());
        }
        let index = self.index.get_or_init(|| Directions::new(self.rules));
        let proposed = after.to_lowercase();
        let before = text[span.clone()].to_lowercase();
        let reverses = |range: &Range<usize>, from: &str, to: &str| {
            index.by_source.get(to).is_some_and(|wanted| wanted.to_lowercase() == from)
                || self.reverses_context(text, range, to, literals)
        };
        if reverses(span, &before, &proposed) {
            return true;
        }
        // A proposal can include unchanged words that the direction index
        // treats as context. Compare the actual change as well as the phrase.
        let Some((left, right)) = common_edges(&before, &proposed) else { return false };
        let original = &text[span.clone()];
        let start = context_bytes(original.chars(), before[..left].chars().count());
        let end = context_bytes(original.chars().rev(), before[before.len() - right..].chars().count());
        let (Some(start), Some(end)) = (start, end) else { return false };
        reverses(&(span.start + start..span.end - end),
            &before[left..before.len() - right], &proposed[left..proposed.len() - right])
    }

    /// Check only a saved phrase's surrounding words. In Granite these
    /// words may already be protected writes, which still count as context.
    pub(crate) fn reverses_context(
        &self, text: &str, span: &Range<usize>, proposed: &str,
        literals: &std::cell::OnceCell<ProtectedText>,
    ) -> bool {
        if self.rules.is_empty() { return false; }
        let index = self.index.get_or_init(|| Directions::new(self.rules));
        let Some(contexts) = index.context.get(proposed) else { return false };
        // Fold a bounded neighborhood once per proposal, even when many
        // rules share the same spelling in different sentences.
        let before = text[span.clone()].to_lowercase();
        let start = text[..span.start].char_indices().rev().nth(MAX_SIDE_CHARS - 1)
            .map_or(0, |(offset, _)| offset);
        let end = text[span.end..].char_indices().nth(MAX_SIDE_CHARS)
            .map_or(text.len(), |(offset, _)| span.end + offset);
        let left = text[start..span.start].to_lowercase();
        let right = text[span.end..end].to_lowercase();
        contexts.iter().any(|context| {
            if before != context.expected || !left.ends_with(context.prefix) || !right.starts_with(context.suffix) {
                return false;
            }
            // Match folded lengths without splitting a lowercase expansion.
            let prefix = context_bytes(text[..span.start].chars().rev(), context.prefix.chars().count());
            let suffix = context_bytes(text[span.end..].chars(), context.suffix.chars().count());
            let (Some(prefix), Some(suffix)) = (prefix, suffix) else { return false };
            let start = span.start - prefix;
            let end = span.end + suffix;
            // A saved adjacent word may be part of the context. Quoted
            // text and literals must still be ineligible for exact rules.
            left_boundary(text, start) && right_boundary(text, end)
                && literals.get_or_init(|| ProtectedText::new(text, &[])).allows(start, end)
        })
    }
}

pub(crate) fn load(files_dir: &Path) -> Option<Vec<Rule>> {
    if files_dir.join(DISABLED_FILE_NAME).is_file() {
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
        let blank_heard = heard.chars().all(char::is_whitespace);
        let legacy_source = if !blank_heard && heard.chars().any(nonbreaking_space) {
            let source = legacy_space_form(&heard);
            let source_char_count = source.chars().count();
            let source_folded = source.to_lowercase();
            *legacy_sources.entry(source_folded.clone()).or_default() += 1;
            Some((source_folded, source_char_count))
        } else {
            None
        };
        // An older editor could save these inactive rows. A nonblank source
        // still claims its alias even when the replacement can't be applied.
        if blank_heard || written.chars().all(char::is_whitespace)
            || digits(&heard) != digits(&written)
        {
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
    let (result, protected, _) = apply_recording(text, rules, None);
    (result, protected)
}

/// As `apply_with_ranges`, also moving `joins` (byte offsets in `text`) to
/// output offsets. A join strictly inside a replaced span is dropped.
pub(crate) fn apply_with_joins(
    text: &str,
    rules: &[Rule],
    joins: &mut Vec<usize>,
) -> (String, Vec<std::ops::Range<usize>>) {
    let (result, protected, edits) = apply_recording(text, rules, None);
    remap_joins(joins, &edits);
    (result, protected)
}

fn remap_disjoint(edits: &[Edit], joins: &mut [usize], protected: &mut Vec<Range<usize>>, writes: Vec<Range<usize>>) {
    // No accepted match contains a join or an earlier write.
    let moved = |offset: usize| {
        let count = edits.partition_point(|edit| edit.input_end <= offset);
        if count == 0 { return offset; }
        let edit = &edits[count - 1];
        edit.output_end + (offset - edit.input_end)
    };
    for join in joins {
        *join = moved(*join);
    }
    for range in protected.iter_mut() {
        *range = moved(range.start)..moved(range.end);
    }
    protected.extend(writes);
    protected.sort_unstable_by_key(|range| range.start);
}

fn remap_joins(joins: &mut Vec<usize>, edits: &[Edit]) {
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
}

/// Apply exact rules on the unchanged recognition text, then insert only
/// disjoint acoustic proposals. A proposal can neither erase nor create an
/// exact-rule match. Both sets of written ranges are protected downstream.
pub(crate) fn apply_with_acoustic(
    text: String,
    active: &ActiveRules<'_>,
    joins: &mut Vec<usize>,
    acoustic: &[crate::granite_acoustic::Edit],
    terms: &[String],
    after_corrections: impl FnOnce(&str),
) -> (String, Vec<std::ops::Range<usize>>) {
    let saved = crate::preferred_terms::exact_name_ranges(&text, terms);
    let guard = ProtectedText::new(&text, &saved);
    let mut eligible = Vec::new();
    for edit in acoustic {
        if edit.span.is_empty()
            || !guard.allows(edit.span.start, edit.span.end)
            || !terms.contains(&edit.term)
        {
            continue;
        }
        let Some(heard) = text.get(edit.span.clone()) else { continue };
        if heard != edit.heard && heard.to_lowercase() != edit.heard.to_lowercase() {
            continue;
        }
        let mut replacement = Cow::Borrowed(edit.term.as_str());
        if edit.span.start == 0
            && heard.chars().next().is_some_and(char::is_uppercase)
            && edit.term.chars().any(char::is_lowercase)
            && !edit.term.chars().any(char::is_uppercase)
        {
            let first = edit.term.chars().next().expect("nonempty term");
            let (initial, remainder) = edit.term.split_at(first.len_utf8());
            replacement = Cow::Owned(initial.to_uppercase() + remainder);
        }
        eligible.push((edit, replacement));
    }
    let (mut output, mut protected, exact) = match active.rules {
        [] => (text, Vec::new(), Vec::new()),
        rules => apply_recording(&text, rules, active.granite.then_some(joins.as_slice())),
    };
    remap_joins(joins, &exact);
    after_corrections(&output);

    // An exact write can quote a disjoint proposal or complete a saved
    // phrase around it. Inspect these boundaries in the corrected text.
    let corrected_guard = (!exact.is_empty() && !eligible.is_empty()).then(|| {
        ProtectedText::new(&output, &crate::preferred_terms::exact_name_ranges(&output, terms))
    });
    let literals = std::cell::OnceCell::new();
    let mut translated = Vec::new();
    for (edit, replacement) in eligible {
        let index = exact.partition_point(|exact| exact.input_end <= edit.span.start);
        if exact.get(index).is_some_and(|exact| exact.input_start < edit.span.end) {
            continue;
        }
        let span = if index == 0 {
            edit.span.clone()
        } else {
            let before = &exact[index - 1];
            edit.span.start - before.input_end + before.output_end
                ..edit.span.end - before.input_end + before.output_end
        };
        if corrected_guard.as_ref().is_some_and(|guard| !guard.allows(span.start, span.end)) {
            continue;
        }
        if !active.reverses(&output, &span, &replacement, &literals) {
            translated.push((span, replacement));
        }
    }
    translated.sort_unstable_by_key(|(span, _)| std::cmp::Reverse(span.start));
    let mut cutoff = output.len();
    for (span, replacement) in translated {
        if span.end > cutoff {
            continue;
        }
        cutoff = span.start;
        let edit = Edit {
            input_start: span.start,
            input_end: span.end,
            output_end: span.start + replacement.len(),
        };
        output.replace_range(span, &replacement);
        remap_joins(joins, std::slice::from_ref(&edit));
        for range in &mut protected {
            if range.start >= edit.input_end {
                range.start = range.start - edit.input_end + edit.output_end;
                range.end = range.end - edit.input_end + edit.output_end;
            }
        }
        protected.push(edit.input_start..edit.output_end);
    }
    protected.sort_unstable_by_key(|range| range.start);
    (output, protected)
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
        guard: &RuleGuard,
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

struct RuleGuard<'a> {
    granite: bool,
    literals: ProtectedText,
    // Output ranges of joined initials and unaligned window boundaries.
    formatted: Option<(&'a [Range<usize>], &'a [usize])>,
}

impl RuleGuard<'_> {
    fn allows(&self, start: usize, end: usize) -> bool {
        if let Some((spans, joins)) = self.formatted {
            let index = spans.partition_point(|span| span.end <= start);
            if spans.get(index).is_none_or(|span| span.start >= end) {
                return false;
            }
            let next = joins.partition_point(|&join| join <= start);
            if joins.get(next).is_some_and(|&join| join < end) {
                return false;
            }
        }
        self.literals.allows(start, end)
    }
}

fn match_end(rule: &Rule, text: &str, start: usize, guard: &RuleGuard) -> Option<usize> {
    let end = match_folded(text, start, &rule.heard_folded)?;
    (right_boundary(text, end) && guard.allows(start, end)).then_some(end)
}

// A short correction can match the first part of an already correct
// spelling when the decoder puts a space inside its last word. Only
// account for a literal continuation. Never guess which letters follow.
fn split_end(rule: &Rule, text: &str, end: usize) -> Option<usize> {
    let heard = &rule.heard_folded;
    let (_, stem) = heard.rsplit_once(' ')?;
    let written = rule.written.to_lowercase();
    let rest = written.strip_prefix(heard)?;
    let stop = end + 1 + rest.len();
    (stem.len() >= 2 && rest.len() >= 3 && rest.bytes().all(|c| c.is_ascii_lowercase())
        && text[end..].starts_with(' ') && text[end + 1..].starts_with(rest)
        && right_boundary(text, stop)).then_some(stop)
}

// A correction can expand a prefix, a suffix or a word in the middle.
// Compare only context outside the matched source. This also handles a
// source that was recognized with extra spaces or an interior hesitation.
fn already_written(
    heard: &str, written: &str, text: &str, start: usize, end: usize, literals: &ProtectedText,
) -> bool {
    if !written.contains(' ') { return false; }
    let written = written.to_lowercase();
    if written.len() <= heard.len() { return false; }
    written.match_indices(heard).any(|(at, _)| {
        let prefix = &written[..at];
        let suffix = &written[at + heard.len()..];
        let mut left = start;
        if !prefix.is_empty() {
            let Some(prefix) = prefix.strip_suffix(' ') else { return false };
            let before = &text[..start];
            let before = FILLERS.iter().find_map(|gap| before.strip_suffix(gap))
                .unwrap_or_else(|| before.trim_end_matches([' ', '\t']));
            if before.len() == start { return false; }
            let Some(bytes) = context_bytes(before.chars().rev(), prefix.chars().count()) else {
                return false;
            };
            left = before.len() - bytes;
            if !left_boundary(text, left) || before[left..].to_lowercase() != prefix { return false; }
        }
        let mut right = end;
        if !suffix.is_empty() {
            let Some(suffix) = suffix.strip_prefix(' ') else { return false };
            let after = &text[end..];
            let after = FILLERS.iter().find_map(|gap| after.strip_prefix(gap))
                .unwrap_or_else(|| after.trim_start_matches([' ', '\t']));
            let offset = text.len() - after.len();
            if offset == end { return false; }
            let Some(stop) = match_folded(text, offset, suffix) else { return false };
            if !right_boundary(text, stop) { return false; }
            right = stop;
        }
        literals.allows(left, right)
    })
}


fn apply_recording(text: &str, rules: &[Rule], granite_joins: Option<&[usize]>) -> (String, Vec<std::ops::Range<usize>>, Vec<Edit>) {
    if text.is_empty() || rules.is_empty() {
        return (text.to_string(), Vec::new(), Vec::new());
    }
    let granite = granite_joins.is_some();
    let literals = if granite {
        ProtectedText::for_initials(text, &[])
    } else {
        ProtectedText::new(text, &[])
    };
    let guard = RuleGuard { granite, literals, formatted: None };
    apply_matching(text, rules, &guard, granite_joins.unwrap_or_default(), text.len().saturating_add(MAX_TOTAL_EXPANSION_BYTES))
}

fn apply_matching(
    text: &str,
    rules: &[Rule],
    guard: &RuleGuard,
    joins: &[usize],
    limit: usize,
) -> (String, Vec<Range<usize>>, Vec<Edit>) {
    let mut edits = Vec::new();
    let mut result = String::with_capacity(text.len());
    let mut protected = Vec::new();
    let mut offset = 0;
    let index = (rules.len() > INDEX_THRESHOLD).then(|| RuleIndex::new(rules));
    while offset < text.len() {
        if let Some((spans, _)) = guard.formatted {
            let next = spans.partition_point(|span| span.end <= offset);
            let Some(span) = spans.get(next) else {
                result.push_str(&text[offset..]);
                break;
            };
            // A saved source can reach back at most MAX_SIDE_CHARS
            // Unicode characters. Copy more distant prose verbatim.
            let mut first = span.start.saturating_sub(4 * MAX_SIDE_CHARS);
            while !text.is_char_boundary(first) {
                first += 1;
            }
            if offset < first {
                result.push_str(&text[offset..first]);
                offset = first;
            }
        }
        let current = text[offset..]
            .chars()
            .next()
            .expect("valid character boundary");
        let lookup = |at| match &index {
            Some(index) => index.find(rules, text, at, guard),
            None => rules.iter().enumerate().find_map(|(index, rule)| {
                match_end(rule, text, at, guard).map(|end| (index, end))
            }),
        };
        if let Some((index, mut end)) = left_boundary(text, offset).then(|| lookup(offset)).flatten() {
            if guard.granite && guard.formatted.is_none() {
                if let Some(stop) = split_end(&rules[index], text, end) {
                    // Another exact rule may own that fragment. In that case
                    // retain both independent writes at their original spans.
                    if guard.allows(offset, stop) && lookup(end + 1).is_none() {
                        if crate::preferred_terms::sound_alike::spans_join(joins, offset, stop) {
                            result.push_str(&text[offset..end]);
                            offset = end;
                            continue;
                        }
                        end = stop;
                    }
                }
            }
            if guard.granite && already_written(
                &rules[index].heard_folded, &rules[index].written, text, offset, end, &guard.literals,
            ) {
                // Consume only this source. Another word in the same phrase
                // can still have an independent correction.
                result.push_str(&text[offset..end]);
                offset = end;
                continue;
            }
            // A saved dotted spelling may already supply the sentence stop.
            if guard.formatted.is_some() && rules[index].written.ends_with('.')
                && text[end..].starts_with('.') && guard.allows(offset, end + 1)
            {
                end += 1;
            }
            let start = result.len();
            result.push_str(&rules[index].written);
            protected.push(start..result.len());
            edits.push(Edit {
                input_start: offset,
                input_end: end,
                output_end: result.len(),
            });
            offset = end;
            if result.len() > limit {
                return (text.to_string(), Vec::new(), Vec::new());
            }
        } else {
            result.push(current);
            offset += current.len_utf8();
        }
    }
    // Unchanged trailing text can also put the final result over budget.
    if guard.granite && result.len() > limit {
        return (text.to_owned(), Vec::new(), Vec::new());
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

#[cfg(test)]
mod granite_expansion_tests {
    use super::*;

    #[test]
    fn only_expand_standalone_sources_and_keep_join_offsets() {
        for source in ["white", "noise"] {
            let rules = parse(&format!("{source} => White Noise")).unwrap();
            let input = format!("White Noise WHITE NOISE {source}");
            let start = input.len() - source.len();
            let mut joins = vec![6, start, input.len()];
            let (output, writes) = ActiveRules::new(Some(&rules), true).apply_exact(&input, &mut joins);
            assert_eq!(output, "White Noise WHITE NOISE White Noise");
            assert_eq!(writes, vec![start..output.len()]);
            assert_eq!(joins, vec![6, start, output.len()]);
        }
        let rules = parse("white => White Noise").unwrap();
        assert_eq!(apply("White Noise", &rules), "White Noise Noise");
    }

    #[test]
    fn longest_rule_and_independent_neighbors_still_win_without_cascading() {
        let padding: String = (0..=INDEX_THRESHOLD)
            .map(|n| format!("item{n} => word{n}\n"))
            .collect();
        for extra in ["", padding.as_str()] {
            for (saved, input, expected) in [
                ("white => White Noise\nwhite noise => Quiet", "White Noise", "Quiet"),
                ("white => White Noise\nnoise => Sound", "White Noise, white", "White Sound, White Noise"),
                ("noise => White Noise\nwhite => Pale", "White Noise", "Pale Noise"),
                ("white noise => White Noise", "white noise", "White Noise"),
                ("white => White Noise", "white noiseless", "White Noise noiseless"),
                ("noise => White Noise", "offwhite noise", "offwhite White Noise"),
                ("case => İpek Case", "İpek case, \"case\" /case", "İpek case, \"case\" /case"),
            ] {
                let rules = parse(&format!("{extra}{saved}")).unwrap();
                assert_eq!(apply_recording(input, &rules, Some(&[])).0, expected, "{saved}");
            }
        }
    }

    #[test]
    fn formatted_context_at_a_join_can_prevent_but_never_create_a_write() {
        let rules = parse("api => API Guide\napi guide => Manual").unwrap();
        let input = "API Guide API";
        let mut joins = [4, input.len()];
        let mut protected = Vec::new();
        let output = ActiveRules::new(Some(&rules), true).apply_formatted(
            input.to_owned(), input.len(), &[0..3, 10..13], &mut protected, &mut joins,
        );
        assert_eq!(output, "API Guide API Guide");
        assert_eq!(joins, [4, output.len()]);
        assert_eq!(protected, vec![10..output.len()]);
    }

    #[test]
    fn unchanged_tail_cannot_hide_an_over_budget_expansion() {
        let rules = parse(&format!("x => {}\nwhite => White Noise", "a".repeat(80))).unwrap();
        let input = "x ".repeat(52) + "White Noise.";
        let (output, protected, edits) = apply_recording(&input, &rules, Some(&[]));
        assert_eq!(output, input);
        assert!(protected.is_empty() && edits.is_empty());
    }
}
