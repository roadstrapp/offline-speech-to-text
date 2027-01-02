//! Small, conservative final-text cleanup for English dictation.
//!
//! `uh` and `um` can be meaningful elsewhere, so cleanup runs only when the output is known
//! to be English. Many models (Parakeet v3 in automatic mode, for one) do not report a
//! language, so [`looks_english`] lets clearly English text qualify on its own evidence.

use crate::transcript_guard::ProtectedText;
use std::ops::Range;

pub(crate) fn is_english_tag(tag: &str) -> bool {
    tag.eq_ignore_ascii_case("en")
        || tag.get(..3).is_some_and(|prefix| {
            prefix.eq_ignore_ascii_case("en-") || prefix.eq_ignore_ascii_case("en_")
        })
}

pub(crate) fn known_english_output(
    detected: Option<&str>,
    hint: Option<&str>,
    english_only_model: bool,
    translates_to_english: bool,
) -> bool {
    translates_to_english
        || detected
            .filter(|language| !language.is_empty())
            .or(hint)
            .map(is_english_tag)
            .unwrap_or(english_only_model)
}

/// English words that are not everyday words of the other languages a multilingual
/// model may transcribe (German `was`/`also`/`will`, Portuguese `do`, Spanish `has`
/// and French `on` are left out on purpose). Contractions with an apostrophe count too.
const ENGLISH_MARKERS: &[&str] = &[
    "the", "and", "up", "that", "this", "with", "have", "not", "but", "you", "your", "what",
    "which", "there", "their", "they", "would", "could", "should", "about", "from", "some",
    "then", "when", "been", "because", "look", "know", "think", "were", "going", "really",
    "right", "i", "we", "it", "is", "are", "of", "to", "my", "our", "does", "just", "how",
    "can", "if", "he", "she", "them", "his", "him", "its", "into", "than", "more", "out",
    "let", "get", "got", "make", "need", "want", "these", "those", "who", "where", "why",
    "here", "now", "okay", "be", "would",
];

/// Everyday words of the other languages Granite Speech 5 and Parakeet v3 transcribe.
/// One of them for every two English markers is already too much doubt.
const OTHER_LANGUAGE_MARKERS: &[&str] = &[
    "der", "die", "das", "und", "ist", "nicht", "ich", "ein", "eine", "mit", "auf", "für", "von",
    "zu", "dem", "den", "sich", "auch", "wir", "sie", "aber", "oder", "wie", "wenn", "bei", "nach",
    "noch", "durch", "über", "le", "la", "les", "des", "est", "une", "pas", "que", "qui", "je",
    "nous", "vous", "dans", "pour", "sur", "avec", "el", "los", "las", "una", "por", "con", "para",
    "pero", "como", "más", "não", "uma", "com", "mas", "são", "il", "della", "che", "sono", "per",
    "gli", "anche", "di", "se", "em", "na", "os",
];

fn english_contraction(word: &str) -> bool {
    word.is_ascii()
        && ["n't", "'s", "'m", "'ve", "'ll", "'re", "'d"].iter().any(|end| word.ends_with(end))
}

/// Whether the transcript itself is clearly English: at least two English markers
/// making up a fifth of its words, with other-language markers outnumbering at most
/// half of them. This is a fallback for unknown language, never an override of known
/// non-English output. Dictation is short, so the bar is evidence, not length.
pub(crate) fn looks_english(text: &str) -> bool {
    let (mut words, mut english, mut other) = (0usize, 0usize, 0usize);
    let mut sentence_start = true;
    for raw in text.split_whitespace() {
        let word = raw.trim_matches(|c: char| !(c.is_alphabetic() || c == '\''));
        let starts_sentence = std::mem::replace(
            &mut sentence_start,
            raw.ends_with(['.', '?', '!']),
        );
        if word.is_empty() {
            continue;
        }
        words += 1;
        let lower = word.to_lowercase();
        // A capitalised word inside a sentence may be a name ("The Who"), not prose.
        let name_like = !starts_sentence && word != "I" && word.chars().next().is_some_and(char::is_uppercase);
        if !name_like && (english_contraction(&lower) || ENGLISH_MARKERS.contains(&lower.as_str())) {
            english += 1;
        } else if OTHER_LANGUAGE_MARKERS.contains(&lower.as_str()) {
            other += 1;
        }
    }
    english >= 2 && english * 5 >= words && other * 2 <= english
}

#[cfg(test)]
pub(crate) fn remove_fillers_owned(text: String) -> String {
    remove_with_protected_owned(text, &[])
}

pub(crate) fn remove_with_protected_owned(text: String, protected: &[Range<usize>]) -> String {
    if !text
        .as_bytes()
        .windows(2)
        .any(|pair| pair.eq_ignore_ascii_case(b"uh") || pair.eq_ignore_ascii_case(b"um"))
    {
        return text;
    }
    let cleaned = remove_with_protected(&text, protected);
    if cleaned == text {
        text
    } else {
        cleaned
    }
}

#[cfg(test)]
pub(crate) fn remove_fillers(text: &str) -> String {
    remove_with_protected(text, &[])
}

fn remove_with_protected(text: &str, protected: &[Range<usize>]) -> String {
    let mut output = String::with_capacity(text.len());
    // The separator at the output tail may predate several removed fillers.
    let mut copied: Vec<Range<usize>> = Vec::new();
    let mut copy_from = 0;
    let mut has_prefix_content = false;
    // Each pending sentence start refers to the source, even when a later filler trims output.
    let mut recapitalize = Vec::new();
    let guard = ProtectedText::new(text, protected);

    for (start, character) in text.char_indices() {
        if start < copy_from || !matches!(character, 'u' | 'U') {
            continue;
        }
        let Some(word) = text.get(start..start + 2) else {
            continue;
        };
        if matches!(word, "uh" | "Uh" | "um" | "Um")
            && is_standalone(text, start, start + 2)
            && guard.allows(start, start + 2)
        {
            let paired_brackets = (text[..start].ends_with('(')
                && text[start + 2..].starts_with(')'))
                || (text[..start].ends_with('[') && text[start + 2..].starts_with(']'));
            let remove_start = if paired_brackets { start - 1 } else { start };
            let preceding = &text[copy_from..remove_start];
            has_prefix_content |= preceding.chars().any(|part| !part.is_whitespace());
            output.push_str(preceding);
            if !preceding.is_empty() {
                copied.push(copy_from..remove_start);
            }
            let word_end = start + 2;
            let after_period = text[word_end..]
                .strip_prefix('.')
                .filter(|rest| rest.chars().next().is_none_or(char::is_whitespace));
            if let Some(rest) = after_period.filter(|_| !paired_brackets) {
                let dot_end = word_end + 1;
                if !guard.allows(start, dot_end) {
                    cancel_capitalization(&mut recapitalize, text, start);
                    copy_from = start;
                    continue;
                }
                if has_prefix_content {
                    // This dot blocked case transfer in the original scanner.
                    cancel_capitalization(&mut recapitalize, text, start);
                    if let Some(edit) =
                        single_period_edit(&output, rest, dot_end).filter(|edit| {
                            guard.allows(start, edit.resume.max(dot_end))
                                && allows_tail_trim(&copied, edit.trim_left, &guard)
                        })
                    {
                        output.truncate(output.len() - edit.trim_left);
                        trim_copied_tail(&mut copied, edit.trim_left);
                        copy_from = edit.resume;
                    } else {
                        copy_from = start;
                    }
                    continue;
                }
            }
            let starts_sentence = character == 'U'
                && output
                    .trim_end_matches(is_inline_space)
                    .chars()
                    .next_back()
                    .is_none_or(|previous| matches!(previous, '.' | '!' | '?' | '…') || is_line_break(previous));
            let mut end = word_end;
            if paired_brackets {
                end += 1;
            }
            if text[end..].starts_with(',') {
                end += 1;
            }
            let following = text[end..].chars().next();
            let before_trim = output.len();
            if following.is_none() || following.is_some_and(is_tight_punctuation) {
                trim_end_space(&mut output);
                if following.is_some_and(is_tight_punctuation) && output.ends_with(',') {
                    output.pop();
                }
            } else if following.is_some_and(is_line_break) {
                trim_end_inline_space(&mut output);
            }
            trim_copied_tail(&mut copied, before_trim - output.len());
            if !has_prefix_content {
                // A leading "Uh..." is a filler sentence, not leftover
                // punctuation before the next word. Never return an empty
                // transcript, though.
                while let Some(mark) = text[end..]
                    .chars()
                    .next()
                    .filter(|mark| is_tight_punctuation(*mark))
                {
                    end += mark.len_utf8();
                }
            }
            if !has_prefix_content || output.chars().next_back().is_some_and(char::is_whitespace) {
                while text[end..].starts_with(is_inline_space) {
                    end += text[end..].chars().next().unwrap().len_utf8();
                }
            }
            // A preceding filler may have deferred capitalization onto this filler.
            // Move that source pointer past the entire removed chain before checking protection.
            advance_capitalization(&mut recapitalize, text, remove_start..end);
            if starts_sentence {
                recapitalize.push(end);
            }
            copy_from = end;
        }
    }
    output.push_str(&text[copy_from..]);
    copied.push(copy_from..text.len());

    // Both the targets and copied spans are in source order. Walk them backward
    // so capitalization that changes byte length cannot shift an earlier target.
    let mut spans = copied.into_iter().rev().peekable();
    let mut span_end = output.len();
    for source in recapitalize.into_iter().rev() {
        let source = capitalization_target(text, source);
        while let Some(range) = spans.peek().filter(|range| source < range.start) {
            span_end -= range.len();
            spans.next();
        }
        let Some(range) = spans.peek().filter(|range| range.contains(&source)) else {
            continue;
        };
        let at = span_end - (range.end - source);
        let first = output[at..].chars().next().expect("copied character");
        if first.is_lowercase() && guard.allows(source, source + first.len_utf8()) {
            let uppercase = first.to_uppercase().collect::<String>();
            output.replace_range(at..at + first.len_utf8(), &uppercase);
        }
    }
    if output.chars().any(char::is_alphanumeric) {
        output
    } else {
        // A sole filler is still a recognized utterance. Returning an empty
        // string would be mistaken for failed recognition by some callers.
        text.to_string()
    }
}

struct PeriodEdit {
    trim_left: usize,
    resume: usize,
}

fn single_period_edit(output: &str, rest: &str, dot_end: usize) -> Option<PeriodEdit> {
    let before = output.trim_end_matches(is_inline_space);
    let previous = before.chars().next_back()?;
    let after = rest.trim_start_matches(is_inline_space);
    if is_line_break(previous) || after.starts_with(['.', '…']) {
        return None;
    }
    let repeated_stop = matches!(previous, '?' | '!')
        || before.strip_suffix('.').is_some_and(|prefix| {
            !prefix.ends_with(char::is_whitespace)
                && prefix.split_whitespace().next_back().is_some_and(|word| {
                    // Leave initials, short abbreviations and dotted tokens alone.
                    word.chars().count() >= 4
                        && word.chars().all(char::is_alphabetic)
                        && word.chars().skip(1).all(char::is_lowercase)
                })
        });
    if repeated_stop {
        let at_line_end = after.is_empty() || after.starts_with(is_line_break);
        let use_left_separator = output.ends_with(is_inline_space);
        return Some(PeriodEdit {
            trim_left: if at_line_end {
                output.len() - before.len()
            } else {
                0
            },
            resume: if at_line_end || use_left_separator {
                dot_end + rest.len() - after.len()
            } else {
                dot_end
            },
        });
    }
    // A genuine stop can belong to the hesitation. Keep that dot when it can
    // move to the preceding words without crossing a line or another mark.
    let before = before
        .strip_suffix(',')
        .unwrap_or(before)
        .trim_end_matches(is_inline_space);
    let mut previous = before.chars().rev();
    let last = previous.next()?;
    if is_line_break(last)
        || is_tight_punctuation(last)
        || (matches!(last, '"' | '\'' | '”' | '’' | ')' | ']' | '}')
            && previous.next().is_some_and(is_tight_punctuation))
    {
        return None;
    }
    Some(PeriodEdit {
        trim_left: output.len() - before.len(),
        resume: dot_end - 1,
    })
}

fn allows_tail_trim(copied: &[Range<usize>], mut count: usize, guard: &ProtectedText) -> bool {
    for range in copied.iter().rev() {
        if count == 0 {
            break;
        }
        let trimmed = count.min(range.len());
        if !guard.allows(range.end - trimmed, range.end) {
            return false;
        }
        count -= trimmed;
    }
    count == 0
}

fn trim_copied_tail(copied: &mut Vec<Range<usize>>, mut count: usize) {
    while count != 0 {
        let range = copied.last_mut().expect("copied output bytes");
        let trimmed = count.min(range.len());
        range.end -= trimmed;
        count -= trimmed;
        if range.start == range.end {
            copied.pop();
        }
    }
}

fn capitalization_target(text: &str, source: usize) -> usize {
    text[source..]
        .find(|next: char| !next.is_whitespace())
        .map_or(text.len(), |offset| source + offset)
}

fn advance_capitalization(recapitalize: &mut [usize], text: &str, removed: Range<usize>) {
    for source in recapitalize {
        if *source < removed.end && removed.contains(&capitalization_target(text, *source)) {
            *source = removed.end;
        }
    }
}

fn cancel_capitalization(recapitalize: &mut Vec<usize>, text: &str, filler: usize) {
    recapitalize.retain(|&source| {
        source > filler || capitalization_target(text, source) != filler
    });
}

fn is_standalone(text: &str, start: usize, end: usize) -> bool {
    let before = text[..start].chars().next_back();
    let after = text[end..].chars().next();
    !before.is_some_and(is_word_or_hyphen)
        && !after.is_some_and(is_word_or_hyphen)
        && !(after.is_some_and(|character| matches!(character, '\'' | '’'))
            && text[end + after.unwrap().len_utf8()..]
                .chars()
                .next()
                .is_some_and(char::is_alphanumeric))
}

fn is_word_or_hyphen(character: char) -> bool {
    character.is_alphanumeric() || matches!(character, '_' | '-' | '‐' | '‑' | '–' | '—')
}

fn is_tight_punctuation(character: char) -> bool {
    matches!(character, '.' | '?' | '!' | ':' | ';' | '…')
}

fn is_line_break(character: char) -> bool {
    matches!(character, '\n' | '\r' | '\u{2028}' | '\u{2029}')
}

fn is_inline_space(character: char) -> bool {
    character.is_whitespace() && !is_line_break(character)
}

fn trim_end_space(output: &mut String) {
    output.truncate(output.trim_end_matches(char::is_whitespace).len());
}

fn trim_end_inline_space(output: &mut String) {
    output.truncate(output.trim_end_matches(is_inline_space).len());
}

#[cfg(test)]
mod tests {
    use super::{known_english_output, looks_english, remove_fillers, remove_fillers_owned};

    #[test]
    fn unchanged_text_reuses_the_original_allocation() {
        let original = String::from("A different sentence.");
        let original_pointer = original.as_ptr();
        let cleaned = remove_fillers_owned(original);
        assert_eq!(cleaned, "A different sentence.");
        assert_eq!(cleaned.as_ptr(), original_pointer);
    }

    #[test]
    fn cleanup_requires_a_known_english_output() {
        assert!(known_english_output(Some("en"), None, false, false));
        assert!(known_english_output(None, Some("en-US"), false, false));
        assert!(known_english_output(None, Some("EN_gb"), false, false));
        assert!(known_english_output(None, None, true, false));
        assert!(known_english_output(Some(""), Some("en"), false, false));
        assert!(known_english_output(Some("de"), None, false, true));
        assert!(!known_english_output(None, None, false, false));
        assert!(!known_english_output(Some("de"), Some("en"), false, false));
        assert!(!known_english_output(None, Some("fr-FR"), true, false));
    }

    #[test]
    fn removes_standalone_filler_and_its_comma() {
        assert_eq!(remove_fillers("I uh think so"), "I think so");
        assert_eq!(remove_fillers("Well, uh, I agree"), "Well, I agree");
        assert_eq!(remove_fillers("Uh, we should go"), "We should go");
        assert_eq!(remove_fillers("I, uh, think so"), "I, think so");
        assert_eq!(remove_fillers("I think uh."), "I think.");
        assert_eq!(remove_fillers("I said uh: maybe"), "I said: maybe");
        assert_eq!(remove_fillers("I, uh. Okay"), "I. Okay");
        assert_eq!(remove_fillers("Uh. We should go"), "We should go");
        assert_eq!(remove_fillers("Uh... we should go"), "We should go");
        assert_eq!(remove_fillers("Uh, über alles"), "Über alles");
        assert_eq!(remove_fillers("I uh uh agree"), "I agree");
        assert_eq!(remove_fillers("I (uh) think"), "I think");
        assert_eq!(remove_fillers("I [uh] think"), "I think");
        assert_eq!(remove_fillers("I UH agree"), "I UH agree");
        assert_eq!(remove_fillers("I uh\nthink so"), "I\nthink so");
    }

    #[test]
    fn restores_sentence_case_after_a_mid_text_filler() {
        assert_eq!(
            remove_fillers("Flow state for the masses. Uh look it up and tell me."),
            "Flow state for the masses. Look it up and tell me."
        );
        assert_eq!(remove_fillers("Really? Um, no."), "Really? No.");
        assert_eq!(remove_fillers("One.\nUh two"), "One.\nTwo");
        assert_eq!(remove_fillers("I think uh it works"), "I think it works");
        assert_eq!(remove_fillers("Done. uh over"), "Done. over");
    }

    #[test]
    fn clearly_english_text_qualifies_without_a_reported_language() {
        assert!(looks_english(
            "And he also has some kind of training for flow state for the masses. Uh look it up and tell me what it is."
        ));
        assert!(looks_english("Uh look it up"));
        assert!(looks_english("I uh think so"));
        assert!(looks_english("Work on these issues um, to the full workflow you will present"));
        assert!(!looks_english("Wir treffen uns um acht Uhr und gehen um den See"));
        assert!(!looks_english("O resultado do projeto foi muito bom para um cliente do banco"));
        assert!(!looks_english("Tú has hecho lo que te pedí y no me lo has dicho"));
        assert!(!looks_english("Ich will das nicht, also gehen wir um den See"));
        assert!(!looks_english("Um den Tisch herum, und das ist es"));
        assert!(!looks_english("Je pense que c'est um très bien, merci"));
        assert!(!looks_english("Hallo, heute ist es schön. Uh, das ist gut."));
        assert!(!looks_english(""));
    }

    #[test]
    fn removes_um_without_changing_literal_or_meaningful_tokens() {
        assert_eq!(remove_fillers("Um, we um should uh go."), "We should go.");
        assert_eq!(remove_fillers("I (um) think"), "I think");
        for text in [
            "um",
            "Um, uh.",
            "umbrella hum umber",
            "um-hum",
            "'um'",
            "`uh um`",
            "Use `uh` and `um` here",
            "https://example.org/um",
            "folder/um",
            "um@example.org",
            "I went to UM last year",
            "University (UM) and UH",
            "a ` stray um and uh",
        ] {
            assert_eq!(remove_fillers(text), text);
        }
    }

    #[test]
    fn preserves_words_names_quotes_and_addresses() {
        let text = "huh uh-oh Uhuru 'uh' “uh” https://example.org/uh user@uh.example uh.example example.org/uh folder/uh";
        assert_eq!(remove_fillers(text), text);
        assert_eq!(
            remove_fillers("She said \"uh, maybe\""),
            "She said \"uh, maybe\""
        );
        assert_eq!(remove_fillers("uh's meaning"), "uh's meaning");
        assert_eq!(remove_fillers("uh’s meaning"), "uh’s meaning");
        assert_eq!(remove_fillers("uh–huh"), "uh–huh");
        assert_eq!(remove_fillers("Uhr umher"), "Uhr umher");
    }

    #[test]
    fn never_turns_a_complete_recognition_into_empty_text() {
        assert_eq!(remove_fillers("uh"), "uh");
        assert_eq!(remove_fillers("Uh, uh."), "Uh, uh.");
    }
}
