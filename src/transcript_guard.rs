//! Shared literal protection for model-independent transcript cleanup.
//! Ranges use the input's UTF-8 offsets; scan each immutable input afresh.
use std::ops::Range;

pub(crate) struct ProtectedText {
    ranges: Vec<Range<usize>>,
    // Only populated when matching Granite initialisms. A rule may
    // replace a whole dotted token, never just one of its letters.
    initials: Vec<Range<usize>>,
}

impl ProtectedText {
    pub(crate) fn new(text: &str, explicit: &[Range<usize>]) -> Self {
        Self::scan(text, explicit, true)
    }

    /// Admit only whole dotted initials for Granite and its exact rules.
    /// Quotes, code, addresses and earlier writes remain off limits.
    pub(crate) fn for_initials(text: &str, explicit: &[Range<usize>]) -> Self {
        Self::scan(text, explicit, false)
    }

    fn scan(text: &str, explicit: &[Range<usize>], protect_dotted: bool) -> Self {
        let mut ranges = explicit.to_vec();
        let mut quote: Option<(char, usize)> = None;
        let mut previous = None;
        let mut chars = text.char_indices().peekable();
        while let Some((offset, ch)) = chars.next() {
            let next = chars.peek().map(|(_, value)| *value);
            let internal =
                previous.is_some_and(is_word_character) && next.is_some_and(is_word_character);
            if let Some((delimiter, start)) = quote {
                let closes = match delimiter {
                    '“' => ch == '”',
                    '‘' => ch == '’' && !internal,
                    '\'' => ch == '\'' && !internal,
                    _ => ch == delimiter,
                };
                if closes {
                    ranges.push(start..offset + ch.len_utf8());
                    quote = None;
                }
            } else if matches!(ch, '"' | '“' | '`')
                || (matches!(ch, '\'' | '‘')
                    && !previous.is_some_and(is_word_character)
                    && next.is_some())
            {
                quote = Some((ch, offset));
            }
            previous = Some(ch);
        }
        if let Some((_, start)) = quote {
            ranges.push(start..text.len());
        }
        let mut initials = Vec::new();
        let mut offset = 0;
        for token in text.split_inclusive(char::is_whitespace) {
            if protected_token(token) {
                let body = token.trim_start_matches(['(', '[', '{']);
                let core = initials_core(body.trim_end());
                if !protect_dotted && core.contains('.') && is_letter_sequence(core) {
                    let start = offset + token.len() - body.len();
                    initials.push(start..start + core.len());
                } else {
                    ranges.push(offset..offset + token.len());
                }
            }
            offset += token.len();
        }
        ranges.sort_by_key(|range| range.start);
        let mut merged: Vec<Range<usize>> = Vec::new();
        for range in ranges {
            if let Some(last) = merged.last_mut().filter(|last| range.start <= last.end) {
                last.end = last.end.max(range.end);
            } else {
                merged.push(range);
            }
        }
        Self { ranges: merged, initials }
    }

    pub(crate) fn allows(&self, start: usize, end: usize) -> bool {
        if !self.initials.is_empty() {
            for at in [start, end] {
                let index = self.initials.partition_point(|range| range.end <= at);
                if self.initials.get(index).is_some_and(|range| range.start < at) {
                    return false;
                }
            }
        }
        let index = self.ranges.partition_point(|range| range.end <= start);
        self.ranges
            .get(index)
            .is_none_or(|range| range.start >= end)
    }
}

pub(crate) fn is_word_character(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_'
}

pub(crate) fn left_boundary(text: &str, offset: usize) -> bool {
    !text[..offset]
        .chars()
        .next_back()
        .is_some_and(is_word_character)
}

pub(crate) fn right_boundary(text: &str, offset: usize) -> bool {
    !text[offset..].chars().next().is_some_and(is_word_character)
}

/// Match lowercase scalars without slicing a Unicode lowercase expansion.
/// Capital sigma needs whole-candidate context, just like the saved spelling's
/// String::to_lowercase; scalar lowercase alone always produces medial sigma.
pub(crate) fn match_folded(text: &str, start: usize, folded: &str) -> Option<usize> {
    let mut expected = folded.chars();
    let mut has_capital_sigma = false;
    for (relative, ch) in text[start..].char_indices() {
        has_capital_sigma |= ch == 'Σ';
        for lower in ch.to_lowercase() {
            let wanted = expected.next()?;
            if wanted != lower && !(ch == 'Σ' && wanted == 'ς') {
                return None;
            }
        }
        if expected.clone().next().is_none() {
            let end = start + relative + ch.len_utf8();
            return (!has_capital_sigma || text[start..end].to_lowercase() == folded)
                .then_some(end);
        }
    }
    None
}

pub(crate) fn initials_core(token: &str) -> &str {
    let token = token.trim_end_matches([')', ']', '}', ',', ';', ':', '?', '!']);
    token.strip_suffix('.').unwrap_or(token)
}

pub(crate) fn is_letter_sequence(core: &str) -> bool {
    (1..=19).contains(&core.len()) && core.len() % 2 == 1
        && core.bytes().enumerate().all(|(i, b)| {
            if i % 2 == 0 { b.is_ascii_alphabetic() } else { b == b'.' }
        })
}

fn protected_token(token: &str) -> bool {
    let mut chars = token.chars().peekable();
    let mut previous = None;
    let mut dotted = false;
    while let Some(ch) = chars.next() {
        if ch == '.'
            && previous.is_some_and(char::is_alphanumeric)
            && chars.peek().is_some_and(|next| next.is_alphanumeric())
        {
            dotted = true;
            break;
        }
        previous = Some(ch);
    }
    token.contains("://")
        || token.contains('@')
        || token.contains('/')
        || token.contains('\\')
        || token.contains('`')
        || token
            .get(..4)
            .is_some_and(|prefix| prefix.eq_ignore_ascii_case("www."))
        || dotted
}
