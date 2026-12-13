//! Granite often changes word boundaries from one utterance to the next.
//! Index examples by their intended name. Never use a near match to one
//! mistake to authorize a still more distant spelling on the next request.
//! All guesses enter the existing collision, exact-word and direction checks.
use super::{
    sound_alike::{self, Candidate, Tokens},
    ActiveRules, ProtectedText,
};
use std::collections::HashMap;

struct Name<'a> {
    written: &'a str,
    first: String,
    last: String,
    examples: Vec<(String, String)>,
    support: usize,
}

fn pair(text: &str) -> Option<(&str, &str)> {
    let (a, b) = text.split_once(' ')?;
    [a, b]
        .iter()
        .all(|word| (3..=24).contains(&word.len()) && word.bytes().all(|c| c.is_ascii_alphabetic()))
        .then_some((a, b))
}

fn variant(heard: &str, target: &str, slot: bool) -> bool {
    if heard.len() < 4
        || target.len() < 4
        || heard.as_bytes()[0] != target.as_bytes()[0]
        || heard.len().abs_diff(target.len()) > 1
        || sound_alike::is_common_word(heard)
        || ["s", "d", "ed"].iter().any(|suffix| heard.strip_suffix(suffix) == Some(target))
    {
        return false;
    }
    let distance = sound_alike::osa(heard.as_bytes(), target.as_bytes());
    (slot && distance == 1) || (distance <= 2 && sound_alike::key(heard) == sound_alike::key(target))
}

impl Name<'_> {
    fn accepts(&self, a: &str, b: &str, slot: bool) -> bool {
        if self.support < 2 {
            return false;
        }
        if a == self.first {
            b == self.last || variant(b, &self.last, slot)
        } else {
            b == self.last && variant(a, &self.first, slot)
        }
    }
}

// Real words can be valid in their own right. Only compare them with
// examples in an explicit app slot. A generic preposition is not sufficient.
fn product_suffix(text: &str, start: usize, end: usize, joins: &[usize], guard: &ProtectedText) -> bool {
    let suffix = text[end..].trim_start_matches([' ', '\t']);
    let at = text.len() - suffix.len();
    let word = suffix.split(|c: char| !c.is_alphabetic()).next().unwrap_or("");
    at > end
        && ["app", "android", "chat", "client", "installer", "dashboard", "plugin", "messaging"]
            .iter()
            .any(|v| word.eq_ignore_ascii_case(v))
        && crate::transcript_guard::right_boundary(text, at + word.len())
        && !sound_alike::spans_join(joins, start, at + word.len())
        && guard.allows(start, at + word.len())
}

fn app_slot(text: &str, start: usize, end: usize, joins: &[usize], guard: &ProtectedText) -> bool {
    let before = text[..start].trim_end_matches([' ', '\t']);
    let verb = before.rsplit(char::is_whitespace).next().unwrap_or("");
    let at = before.len() - verb.len();
    before.len() < start
        && ["open", "launch", "install", "uninstall", "reinstall", "update", "download", "restart"]
            .iter()
            .any(|v| v.eq_ignore_ascii_case(verb))
        && !sound_alike::spans_join(joins, at, end)
        && guard.allows(at, end)
}

// An explicit app reference or a messaging action tied to a destination
// gives stronger evidence than a preposition or an "open" command alone.
fn messaging_context(text: &str, start: usize, end: usize, joins: &[usize], guard: &ProtectedText) -> bool {
    if product_suffix(text, start, end, joins, guard) {
        return true;
    }
    let before = &text[..start];
    let mut previous = before.rsplit(' ');
    if previous.next() != Some("") {
        return false;
    }
    let (Some(prep), Some(noun)) = (previous.next(), previous.next()) else { return false };
    if !["chat", "conversation", "group"].iter().any(|w| w.eq_ignore_ascii_case(noun)) {
        return false;
    }
    let mut from = start - prep.len() - noun.len() - 2;
    // Forwarding a conversation to someone names a recipient. Only
    // grant the wider match for a move to a different platform.
    if prep.eq_ignore_ascii_case("to") {
        let Some(mut verb) = previous.next() else { return false };
        if ["a", "the", "this", "our", "my"].iter().any(|w| w.eq_ignore_ascii_case(verb)) {
            from -= verb.len() + 1;
            let Some(action) = previous.next() else { return false };
            verb = action;
        }
        if !["move", "switch", "migrate", "shift"].iter().any(|w| w.eq_ignore_ascii_case(verb)) {
            return false;
        }
        from -= verb.len() + 1;
    } else if !prep.eq_ignore_ascii_case("in") && !prep.eq_ignore_ascii_case("on") {
        return false;
    }
    !sound_alike::spans_join(joins, from, end) && guard.allows(from, end)
}

// Require the same stressed vowel spelling for a changed onset. For
// changed final stops require a matching key up to the final consonant.
// Only ASCII words from a strongly supported two-part name reach here.
fn near_sound(heard: &str, target: &str) -> bool {
    if !(3..=24).contains(&heard.len()) || heard.len().abs_diff(target.len()) > 2 {
        return false;
    }
    let a = sound_alike::key(heard);
    let b = sound_alike::key(target);
    if a.len() != b.len() || a.len() < 3 {
        return false;
    }
    let rhyme =
        |word: &str| word.get(1..).unwrap_or("").replace("oy", "oi").trim_end_matches('e').to_owned();
    if a[1..] == b[1..] && a.as_bytes()[0] != b.as_bytes()[0] && rhyme(heard) == rhyme(target) {
        return true;
    }
    let last = a.len() - 1;
    let stops = |ch| matches!(ch, b'T' | b'D' | b'P' | b'B' | b'K' | b'G');
    let (x, y) = (a.as_bytes()[last], b.as_bytes()[last]);
    a[..last] == b[..last]
        && x != y
        && stops(x)
        && stops(y)
        && heard.as_bytes()[0] == target.as_bytes()[0]
        && sound_alike::osa(heard.as_bytes(), target.as_bytes()) <= 2
        && (matches!(
            (x, y),
            (b'T', b'D') | (b'D', b'T') | (b'B', b'P') | (b'P', b'B') | (b'K', b'G') | (b'G', b'K')
        ) || !sound_alike::is_common_word(heard))
}

fn close(a: &str, b: &str) -> bool {
    a.len() >= 4
        && b.len() >= 4
        && a.len().abs_diff(b.len()) <= 1
        && a.as_bytes()[0] == b.as_bytes()[0]
        && a[a.len() - 2..] == b[b.len() - 2..]
        && !a.as_bytes().windows(2).any(|p| p[0] == p[1])
        && sound_alike::osa(a.as_bytes(), b.as_bytes()) <= 2
        && (sound_alike::key(a) == sound_alike::key(b)
            || (a.ends_with('e') && b.ends_with('e') && sound_alike::osa(a.as_bytes(), b.as_bytes()) == 1))
}

impl Name<'_> {
    fn in_slot(&self, a: &str, b: &str) -> bool {
        if self.examples.len() < 2 {
            return false;
        }
        // Keep one side verbatim. Check a close spelling against the
        // actual examples, never the result of a previous suggestion.
        let near_target = |word: &str, target: &str| {
            word.len().abs_diff(target.len()) <= 2
                && sound_alike::osa(word.as_bytes(), target.as_bytes()) <= 2
        };
        // One changed letter in two independent examples can also
        // corroborate the same spelling. Require an unchanged onset.
        let mut votes = 0;
        let mut onset = false;
        for (x, y) in &self.examples {
            if (a == x && close(b, y) && near_target(b, &self.last))
                || (b == y && close(a, x) && near_target(a, &self.first))
            {
                return true;
            }
            if a == x
                && b.len() >= 4
                && b.len() == y.len()
                && sound_alike::osa(b.as_bytes(), y.as_bytes()) == 1
            {
                votes += 1;
                onset |= b.as_bytes()[0] == y.as_bytes()[0];
            }
        }
        votes >= 2 && onset
    }
}

// Some listed mishearings are also ordinary nouns. Match a product command
// or a short, local software context, never a keyword elsewhere in the sentence.
fn product_reference(text: &str, start: usize, end: usize, joins: &[usize], guard: &ProtectedText) -> bool {
    if app_slot(text, start, end, joins, guard) || messaging_context(text, start, end, joins, guard) {
        return true;
    }
    let before = text[..start].trim_end_matches([' ', '\t']);
    let prep = before.rsplit([' ', '\t']).next().unwrap_or("");
    let at = before.len() - prep.len();
    let allowed = |from, to| !sound_alike::spans_join(joins, from, to) && guard.allows(from, to);
    let one_of = |word: &str, set: &[&str]| set.iter().any(|w| word.eq_ignore_ascii_case(w));
    let after = text[end..].trim_start_matches([' ', '\t', ',']);
    if before.len() < start && one_of(prep, &["in", "on", "via", "through"]) {
        // A message destination is useful evidence. The subject of a
        // shared article or study can still be an ordinary noun.
        let left = before[..at].trim_end_matches([' ', '\t']);
        if let Some((verb, object)) = left.rsplit_once([' ', '\t']) {
            let action = verb.rsplit([' ', '\t']).next().unwrap_or("");
            if one_of(object, &["it", "this", "that"])
                && one_of(action, &["send", "sent", "share", "shared", "forward", "forwarded"])
            {
                return allowed(verb.len() - action.len(), end);
            }
        }
        let noun = left.rsplit([' ', '\t']).next().unwrap_or("");
        if one_of(noun, &["message", "messages", "reply", "invitation", "login"])
            && !prep.eq_ignore_ascii_case("on")
        {
            return allowed(left.len() - noun.len(), end);
        }
        let mut right = after;
        for _ in 0..5 {
            let word = right.split(|c: char| !c.is_alphabetic()).next().unwrap_or("");
            if word.is_empty() { break; }
            if one_of(word, &["composer", "notifications", "settings",
                "android", "login", "inbox", "reinstall", "encryption"]) {
                return allowed(at, text.len() - right.len() + word.len());
            }
            right = right[word.len()..].trim_start_matches([' ', '\t']);
        }
    }
    if after.len() == text.len() - end { return false; }
    for phrase in ["on android", "for android", "on ios", "for ios", "keeps crashing",
        "is crashing", "notifications", "composer", "developer", "repository"] {
        if after.get(..phrase.len()).is_some_and(|s| s.eq_ignore_ascii_case(phrase)) {
            let stop = text.len() - after.len() + phrase.len();
            if crate::transcript_guard::right_boundary(text, stop) && allowed(start, stop) {
                return true;
            }
        }
    }
    false
}

fn listed_aliases<'a>(
    text: &str, tokens: &Tokens, names: &HashMap<&str, Name<'a>>, joins: &[usize],
    guard: &ProtectedText, out: &mut Vec<Candidate<'a>>,
) {
    for &(target, heard) in super::LISTED_NAME_MISHEARS {
        let Some((a, b)) = pair(heard) else { continue };
        let Some(name) = names.values().find(|n| n.written.eq_ignore_ascii_case(target)) else { continue };
        for token in &tokens.list {
            let start = token.stem.start;
            if !text[token.stem.clone()].eq_ignore_ascii_case(a) { continue; }
            let tail = &text[token.stem.end..];
            let after = tail.trim_start_matches([' ', '\t']);
            if after.len() == tail.len() || !after.get(..b.len()).is_some_and(|s| s.eq_ignore_ascii_case(b)) {
                continue;
            }
            let end = text.len() - after.len() + b.len();
            if !prose(text, start, end) || !guard.allows(start, end)
                || sound_alike::spans_join(joins, start, end)
                || text[end..].strip_prefix('.').is_some_and(|tail| tail.starts_with(char::is_alphanumeric))
            { continue; }
            // A standalone label needs corroboration from the user's saved
            // examples. Sentences with a literal meaning stay untouched.
            let label = text[..start].trim().is_empty()
                && text[end..].trim_matches([' ', '.', '?', '!']).is_empty()
                && name.in_slot(a, b);
            if label || product_reference(text, start, end, joins, guard) {
                out.push(Candidate::new(start..end, name.written));
            }
        }
    }
}

pub(super) fn propose<'a>(
    text: &str,
    tokens: &Tokens,
    terms: &[&'a str],
    active: &ActiveRules<'_>,
    joins: &[usize],
    guard: &ProtectedText,
    out: &mut Vec<Candidate<'a>>,
    baseline: usize,
) {
    let mut names = HashMap::new();
    let mut compact = HashMap::new();
    for &written in terms {
        // For a misplaced boundary preserve every letter and capital,
        // including non-ASCII names. Reject competing segmentations.
        if written.contains(' ') && written.chars().filter(|ch| ch.is_uppercase()).take(2).count() == 2 {
            compact
                .entry(written.replace(' ', ""))
                .and_modify(|entry| *entry = None)
                .or_insert(Some(written));
        }
        let Some((a, b)) = pair(written) else {
            continue;
        };
        if written.bytes().all(|c| !c.is_ascii_lowercase()) {
            continue;
        }
        names.insert(
            written,
            Name {
                written,
                first: a.to_ascii_lowercase(),
                last: b.to_ascii_lowercase(),
                examples: Vec::new(),
                support: 0,
            },
        );
    }
    if !compact.is_empty() {
        let mut joined = String::new();
        for (i, first) in tokens.list.iter().enumerate() {
            let start = first.stem.start;
            if !text[start..].starts_with(char::is_uppercase) {
                continue;
            }
            joined.clear();
            let mut end = start;
            for token in tokens.list.iter().skip(i).take(3) {
                if end != start && &text[end..token.stem.start] != " " {
                    break;
                }
                end = token.stem.end;
                if end - start > 4 * 80
                    || !guard.allows(start, end)
                    || sound_alike::spans_join(joins, start, end)
                {
                    break;
                }
                joined.push_str(&text[token.stem.clone()]);
                if let Some(&Some(written)) = compact.get(&joined) {
                    if prose(text, start, end) && text[start..end] != *written {
                        out.push(Candidate::new(start..end, written));
                    }
                }
            }
        }
    }
    if names.is_empty() {
        return;
    }
    // Generic joined-word sound matching loses the boundary that distinguishes
    // real neighbors such as “green nose” and “green noise”.
    let mut i = 0;
    out.retain(|candidate| {
        i += 1;
        if i <= baseline || candidate.joined_edits == 0 {
            return true;
        }
        let Some(name) = names.get(candidate.written) else {
            return true;
        };
        let raw = &text[candidate.range.clone()];
        let Some((a, b)) = pair(raw) else {
            return false;
        };
        let a = a.to_ascii_lowercase();
        let b = b.to_ascii_lowercase();
        let changed = if a == name.first {
            &b
        } else if b == name.last {
            &a
        } else {
            // Retain a phonetic hit for two unrecognized spellings. Neither
            // component is an ordinary word that the match could erase.
            return !sound_alike::is_common_word(&a)
                && !sound_alike::is_common_word(&b)
                && prose(text, candidate.range.start, candidate.range.end);
        };
        prose(text, candidate.range.start, candidate.range.end)
            && (!sound_alike::is_common_word(changed)
                || product_suffix(text, candidate.range.start, candidate.range.end, joins, guard))
    });

    let mut spellings = HashMap::<String, Option<&str>>::new();
    let mut register = |key: String, written: &'a str| {
        spellings
            .entry(key)
            .and_modify(|prior| {
                if *prior != Some(written) {
                    *prior = None;
                }
            })
            .or_insert(Some(written));
    };
    for name in names.values() {
        register(format!("{}{}", name.first, name.last), name.written);
    }
    for (heard, written) in active.examples() {
        let Some(name) = names.get_mut(written) else {
            continue;
        };
        let Some((first, rest)) = heard.split_once(' ') else { continue };
        let last = rest.rsplit(' ').next().unwrap_or(rest);
        if (first == name.first) ^ (last == name.last) {
            name.support += 1;
            if let Some((a, b)) = pair(heard) {
                register(format!("{a}{b}"), name.written);
                if name.examples.len() < 16 {
                    name.examples.push((a.to_owned(), b.to_owned()));
                }
            }
        }
    }

    listed_aliases(text, tokens, &names, joins, guard, out);

    // Bound candidate checks for large dictionaries. Anchors narrow the
    // normal scan to names sharing one complete word with the input.
    let mut anchors = HashMap::<&str, Vec<&Name>>::new();
    for name in names.values().filter(|n| n.support >= 2) {
        anchors.entry(&name.first).or_default().push(name);
        if name.first != name.last {
            anchors.entry(&name.last).or_default().push(name);
        }
    }

    let families: Vec<_> = names.values().filter(|n| n.examples.len() >= 2).collect();
    for (index, token) in tokens.list.iter().enumerate() {
        let start = token.stem.start;
        let end = token.stem.end;
        let heard = &text[start..end];
        if heard.len() > 48
            || !heard.bytes().all(|c| c.is_ascii_alphabetic())
            || !guard.allows(start, end)
            || sound_alike::spans_join(joins, start, end)
        {
            continue;
        }
        if !prose(text, start, end) {
            continue;
        }
        let first = heard.to_ascii_lowercase();
        let mixed = heard.bytes().skip(1).any(|c| c.is_ascii_uppercase());
        if let Some(&Some(target)) = spellings.get(&first) {
            if !mixed && !sound_alike::is_common_word(&first) {
                out.push(Candidate::new(start..end, target));
            }
        }
        if mixed {
            continue;
        }
        if !families.is_empty()
            && first.len() >= 7
            && (app_slot(text, start, end, joins, guard) || product_suffix(text, start, end, joins, guard))
            && !sound_alike::is_common_word(&first)
        {
            for name in &families {
                let Some(tail) = first.strip_prefix(&name.first) else {
                    continue;
                };
                if name.accepts(&name.first, tail, true)
                    || name.in_slot(&name.first, tail)
                    || name
                        .examples
                        .iter()
                        .any(|(a, b)| a == &name.first && b.len() >= 5 && &b[1..] == tail)
                {
                    out.push(Candidate::new(start..end, name.written));
                }
            }
        }
        if anchors.is_empty() {
            continue;
        }
        let Some(next) = tokens.list.get(index + 1) else {
            continue;
        };
        let gap = &text[end..next.stem.start];
        let last = &text[next.stem.clone()];
        let stop = next.stem.end;
        if gap != " "
            || !last.bytes().all(|c| c.is_ascii_alphabetic())
            || last.bytes().skip(1).any(|c| c.is_ascii_uppercase())
            || !prose(text, start, stop)
            || !guard.allows(start, stop)
            || sound_alike::spans_join(joins, start, stop)
        {
            continue;
        }
        let last = last.to_ascii_lowercase();
        let message = messaging_context(text, start, stop, joins, guard);
        let slot = message || app_slot(text, start, stop, joins, guard);
        if slot {
            for name in &families {
                if name.in_slot(&first, &last) {
                    out.push(Candidate::new(start..stop, name.written));
                }
            }
        }
        let title = text[next.stem.clone()].starts_with(char::is_uppercase)
            || (start > 0 && heard.starts_with(char::is_uppercase));
        if title && !slot {
            continue;
        }
        let left = anchors.get(first.as_str()).into_iter().flatten();
        let right = anchors.get(last.as_str()).into_iter().flatten();
        for name in left.chain(right) {
            let supported = message
                && name.examples.len() >= 3
                && ((first == name.first && near_sound(&last, &name.last))
                    || (last == name.last && near_sound(&first, &name.first)));
            if supported || name.accepts(&first, &last, slot) {
                out.push(Candidate::new(start..stop, name.written));
            }
        }
    }
}

// Do not split identifiers, hashtags or function calls into words.
pub(crate) fn prose(text: &str, start: usize, end: usize) -> bool {
    let before = text[..start].chars().next_back();
    let after = &text[end..];
    before.is_none_or(|c| c.is_whitespace() || c == '(')
        && !after.starts_with("::")
        && after
            .chars()
            .next()
            .is_none_or(|c| c.is_whitespace() || matches!(c, '.' | ',' | '!' | '?' | ';' | ':' | ')' | '…'))
}
