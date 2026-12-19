//! Vocabulary protection shared by the schema-2 and schema-3 safety kernels.
use crate::v2::atoms::{Atom, Atoms, CLOSING_MARKS, SENTENCE_MARKS};
use std::collections::{HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;

/// Custom vocabulary and learned terms. Deletion protection uses individual
/// words, and rendering protection uses whole entries.
#[derive(Clone, Debug, Default)]
pub(crate) struct ProtectedTerms {
    deletion_words: HashSet<String>,
    entries: HashMap<String, Vec<Vec<EntryAtom>>>,
}

#[derive(Clone, Debug)]
struct EntryAtom {
    core: String,
    trailing_sep: String,
}

#[derive(Clone, Copy, Default)]
pub(crate) struct SavedAtom {
    /// End of the saved text in the original core, or zero for no match.
    pub(crate) core_end: usize,
    pub(crate) protects_separator: bool,
}

impl ProtectedTerms {
    pub(crate) fn contains(&self, word: &str) -> bool {
        self.deletion_words.contains(bare(&fold(word)))
    }

    /// Each word of a term is protected against deletion, except single letters.
    pub(crate) fn new<'a>(terms: impl IntoIterator<Item = &'a str>) -> Self {
        let mut protected = Self::default();
        for term in terms {
            protected
                .deletion_words
                .extend(term.split_whitespace().map(fold).filter_map(|word| {
                    let word = bare(&word);
                    (word.chars().count() >= 2).then(|| word.to_owned())
                }));
            let entry: Vec<_> = Atoms::new(term.trim())
                .items
                .into_iter()
                .map(|atom| EntryAtom {
                    core: fold(atom.core),
                    trailing_sep: atom.trailing_sep.to_owned(),
                })
                .collect();
            if let Some(first) = entry.first() {
                protected
                    .entries
                    .entry(bare(&first.core).to_owned())
                    .or_default()
                    .push(entry);
            }
        }
        protected
    }

    /// Find complete entries before any edits. Preserve delimiters within the
    /// entry and permit wrapping quotes and sentence punctuation around it.
    pub(crate) fn matching_atoms(&self, atoms: &[Atom<'_>]) -> Vec<SavedAtom> {
        let mut matched = vec![SavedAtom::default(); atoms.len()];
        if self.entries.is_empty() {
            return matched;
        }
        let words: Vec<_> = atoms.iter().map(|atom| fold(atom.core)).collect();
        for (start, word) in words.iter().enumerate() {
            let Some(entries) = self.entries.get(bare(word)) else {
                continue;
            };
            for entry in entries {
                let (last, interior) = entry.split_last().expect("nonempty saved entry");
                let last_index = start + interior.len();
                let Some(source_last) = words.get(last_index) else {
                    continue;
                };
                let Some(suffix_len) =
                    external_suffix_len(source_last, &last.core, interior.is_empty(), true)
                else {
                    continue;
                };
                if !atoms[last_index]
                    .trailing_sep
                    .starts_with(&last.trailing_sep)
                    || suffix_len != 0 && !last.trailing_sep.is_empty()
                    || !interior.iter().enumerate().all(|(i, atom)| {
                        external_suffix_len(&words[start + i], &atom.core, i == 0, false).is_some()
                            && matches_separator(atoms[start + i].trailing_sep, &atom.trailing_sep)
                    })
                {
                    continue;
                }
                for i in start..last_index {
                    matched[i] = SavedAtom {
                        core_end: atoms[i].core.len(),
                        protects_separator: true,
                    };
                }
                // The allowed external suffix glyphs are invariant under folding.
                let end = atoms[last_index].core.len() - suffix_len;
                matched[last_index].core_end = matched[last_index].core_end.max(end);
                matched[last_index].protects_separator |= !last.trailing_sep.is_empty();
            }
        }
        matched
    }
}

fn fold(word: &str) -> String {
    word.to_lowercase().nfc().collect()
}

/// Remove leading punctuation (except "$", "#") and trailing punctuation
/// (except "%") for the deletion lookup and the first-word index.
fn bare(word: &str) -> &str {
    word.trim_start_matches(|ch| !(is_word_character(ch) || ch == '$' || ch == '#'))
        .trim_end_matches(|ch| !(is_word_character(ch) || ch == '%'))
}

fn matches_separator(actual: &str, expected: &str) -> bool {
    actual == expected
        || [actual, expected]
            .iter()
            .all(|sep| !sep.is_empty() && sep.chars().all(char::is_whitespace))
}

fn external_suffix_len(word: &str, expected: &str, first: bool, last: bool) -> Option<usize> {
    let match_suffix = |word: &str| {
        let suffix = word.strip_prefix(expected)?;
        (suffix.is_empty()
            || last
                && suffix
                    .chars()
                    .all(|ch| SENTENCE_MARKS.contains(&ch) || CLOSING_MARKS.contains(&ch)))
        .then_some(suffix.len())
    };
    let opening_marks = ['"', '\'', '“', '‘', '(', '[', '{'];
    let mut unwrapped = word;
    loop {
        if let Some(len) = match_suffix(unwrapped) {
            return Some(len);
        }
        let ch = unwrapped.chars().next()?;
        if !first || !opening_marks.contains(&ch) {
            return None;
        }
        unwrapped = &unwrapped[ch.len_utf8()..];
    }
}

fn is_word_character(ch: char) -> bool {
    ch.is_alphabetic() || ch.is_numeric() || ch == '_'
}
