//! Gives a transcript that was decoded with a keyword list (right words, no sentence
//! punctuation, few capitals) the punctuation and capitals of a plain decode of the same audio.
//!
//! Granite's keyword-biased prompt returns the listed names spelled correctly but drops
//! sentence punctuation, so the app decodes the audio a second time without the list and
//! lines the two texts up word by word. The words always come from the keyword decode; only
//! the punctuation and sentence capitals are taken from the plain decode.

/// Fraction of the keyword decode's words that must line up with the plain decode before any
/// punctuation is taken from it. Below this the two decodes disagree too much to trust.
const MIN_MATCHED_SHARE: f32 = 0.5;

fn is_sentence_mark(c: char) -> bool {
    matches!(c, '.' | '?' | '!' | '…' | '。' | '？' | '！')
}

fn key(word: &str) -> String {
    word.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase).collect()
}

/// True when the text already carries sentence punctuation worth keeping.
pub(crate) fn has_sentence_punctuation(text: &str) -> bool {
    text.chars().any(is_sentence_mark)
}

/// Splits a whitespace token into (leading marks, core, trailing marks).
fn split_marks(word: &str) -> (&str, &str, &str) {
    let start = word.char_indices().find(|(_, c)| c.is_alphanumeric()).map(|(at, _)| at);
    let Some(start) = start else {
        return ("", "", word);
    };
    let end = word
        .char_indices()
        .rev()
        .find(|(_, c)| c.is_alphanumeric())
        .map(|(at, c)| at + c.len_utf8())
        .unwrap_or(word.len());
    (&word[..start], &word[start..end], &word[end..])
}

/// One step of the alignment: `a` and `b` are word ranges, `exact` marks equal keys.
struct Chunk {
    a: std::ops::Range<usize>,
    b: std::ops::Range<usize>,
    exact: bool,
}

fn align(a: &[String], b: &[String]) -> Vec<Chunk> {
    let (n, m) = (a.len(), b.len());
    let width = m + 1;
    let mut cost = vec![0u32; (n + 1) * width];
    for i in 0..=n {
        for j in 0..=m {
            let mut best = if i == 0 && j == 0 { 0 } else { u32::MAX };
            let at = i * width + j;
            if i > 0 {
                best = best.min(cost[(i - 1) * width + j].saturating_add(1));
            }
            if j > 0 {
                best = best.min(cost[i * width + j - 1].saturating_add(1));
            }
            if i > 0 && j > 0 {
                let step = if a[i - 1] == b[j - 1] { 0 } else { 1 };
                best = best.min(cost[(i - 1) * width + j - 1].saturating_add(step));
            }
            // A name split or joined differently: "white noise" against "whitenoise".
            if i > 1 && j > 0 && format!("{}{}", a[i - 2], a[i - 1]) == b[j - 1] {
                best = best.min(cost[(i - 2) * width + j - 1]);
            }
            if i > 0 && j > 1 && format!("{}{}", b[j - 2], b[j - 1]) == a[i - 1] {
                best = best.min(cost[(i - 1) * width + j - 2]);
            }
            cost[at] = best;
        }
    }
    let (mut i, mut j) = (n, m);
    let mut steps: Vec<Chunk> = Vec::new();
    while i > 0 || j > 0 {
        let here = cost[i * width + j];
        if i > 1 && j > 0 && cost[(i - 2) * width + j - 1] == here && format!("{}{}", a[i - 2], a[i - 1]) == b[j - 1] {
            steps.push(Chunk { a: i - 2..i, b: j - 1..j, exact: true });
            i -= 2;
            j -= 1;
        } else if i > 0 && j > 1 && cost[(i - 1) * width + j - 2] == here && format!("{}{}", b[j - 2], b[j - 1]) == a[i - 1] {
            steps.push(Chunk { a: i - 1..i, b: j - 2..j, exact: true });
            i -= 1;
            j -= 2;
        } else if i > 0 && j > 0 && a[i - 1] == b[j - 1] && cost[(i - 1) * width + j - 1] == here {
            steps.push(Chunk { a: i - 1..i, b: j - 1..j, exact: true });
            i -= 1;
            j -= 1;
        } else if i > 0 && j > 0 && cost[(i - 1) * width + j - 1].saturating_add(1) == here {
            steps.push(Chunk { a: i - 1..i, b: j - 1..j, exact: false });
            i -= 1;
            j -= 1;
        } else if i > 0 && cost[(i - 1) * width + j].saturating_add(1) == here {
            steps.push(Chunk { a: i - 1..i, b: j..j, exact: false });
            i -= 1;
        } else {
            steps.push(Chunk { a: i..i, b: j - 1..j, exact: false });
            j -= 1;
        }
    }
    steps.reverse();
    // Neighbouring mismatches become one chunk so a changed name keeps the punctuation
    // that followed the whole span it replaced.
    let mut merged: Vec<Chunk> = Vec::new();
    for step in steps {
        match merged.last_mut() {
            Some(last) if !last.exact && !step.exact => {
                last.a.end = step.a.end;
                last.b.end = step.b.end;
            }
            _ => merged.push(step),
        }
    }
    merged
}

fn capitalise(word: &str) -> String {
    let mut chars = word.chars();
    match chars.next() {
        Some(first) => first.to_uppercase().chain(chars).collect(),
        None => String::new(),
    }
}

/// Returns `keywords_text` with the punctuation and sentence capitals of `plain_text`, or the
/// keyword text unchanged when it already has sentence punctuation or the two do not line up.
pub(crate) fn transfer(keywords_text: &str, plain_text: &str) -> String {
    if has_sentence_punctuation(keywords_text) {
        return keywords_text.to_string();
    }
    let a_raw: Vec<&str> = keywords_text.split_whitespace().collect();
    let b_raw: Vec<&str> = plain_text.split_whitespace().collect();
    if a_raw.len() < 3 || b_raw.len() < 3 {
        return keywords_text.to_string();
    }
    let a_keys: Vec<String> = a_raw.iter().map(|w| key(w)).collect();
    let b_keys: Vec<String> = b_raw.iter().map(|w| key(w)).collect();
    // Tokens without letters or digits carry no word to line up.
    if a_keys.iter().any(|k| k.is_empty()) || b_keys.iter().any(|k| k.is_empty()) {
        return keywords_text.to_string();
    }
    let chunks = align(&a_keys, &b_keys);
    let matched: usize = chunks.iter().filter(|c| c.exact).map(|c| c.a.len()).sum();
    if (matched as f32) < MIN_MATCHED_SHARE * a_raw.len() as f32 {
        return keywords_text.to_string();
    }

    let mut words: Vec<String> = a_raw.iter().map(|w| w.to_string()).collect();
    for chunk in &chunks {
        if chunk.b.is_empty() {
            continue;
        }
        let first_b = split_marks(b_raw[chunk.b.start]);
        let last_b = split_marks(b_raw[chunk.b.end - 1]);
        if chunk.a.is_empty() {
            // Words the plain decode has and the keyword decode lacks: keep their closing mark.
            if !last_b.2.is_empty() && chunk.a.start > 0 {
                let previous = words[chunk.a.start - 1].clone();
                let (lead, core, tail) = split_marks(&previous);
                let closes = last_b.2.chars().any(is_sentence_mark);
                if tail.is_empty() || (closes && !tail.chars().any(is_sentence_mark)) {
                    words[chunk.a.start - 1] = format!("{lead}{core}{}", last_b.2);
                }
            }
            continue;
        }
        let start = chunk.a.start;
        let end = chunk.a.end - 1;
        let first = words[start].clone();
        let (_, core, _) = split_marks(&first);
        let b_upper = first_b.1.chars().next().is_some_and(char::is_uppercase);
        let a_upper = core.chars().next().is_some_and(char::is_uppercase);
        let mut head = core.to_string();
        if b_upper && !a_upper && chunk.exact {
            head = capitalise(core);
        } else if b_upper && !a_upper {
            // A changed word keeps the keyword decode's spelling; only a sentence start
            // (which the plain decode marks with a capital after a mark) is capitalised.
            let sentence_start = chunk.b.start == 0
                || split_marks(b_raw[chunk.b.start - 1]).2.chars().any(is_sentence_mark);
            if sentence_start {
                head = capitalise(core);
            }
        }
        words[start] = format!("{}{}{}", first_b.0, head, split_marks(&first).2);
        if chunk.exact || end > start || !last_b.2.is_empty() {
            let last = words[end].clone();
            let (lead, core, _) = split_marks(&last);
            words[end] = format!("{lead}{core}{}", last_b.2);
        }
    }
    // A word that follows a sentence mark starts a sentence.
    for at in 1..words.len() {
        let ends_sentence = split_marks(&words[at - 1]).2.chars().any(is_sentence_mark);
        if ends_sentence {
            let (lead, core, tail) = split_marks(&words[at]);
            if core.chars().next().is_some_and(char::is_lowercase) {
                words[at] = format!("{lead}{}{tail}", capitalise(core));
            }
        }
    }
    if !words[0].is_empty() {
        let (lead, core, tail) = split_marks(&words[0]);
        if core.chars().next().is_some_and(char::is_lowercase) && b_raw.first().is_some_and(|w| split_marks(w).1.chars().next().is_some_and(char::is_uppercase)) {
            words[0] = format!("{lead}{}{tail}", capitalise(core));
        }
    }
    words.join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn takes_sentence_marks_and_capitals_from_the_plain_decode() {
        let keywords = "Ask White Noise Android to open the pull request for Marmot the White Noise app talks to MDK over Marmot protocol";
        let plain = "Ask Whitenoise Android to open the pull request for marmot. The Whitenoise app talks to MDK over marmot protocol.";
        assert_eq!(
            transfer(keywords, plain),
            "Ask White Noise Android to open the pull request for Marmot. The White Noise app talks to MDK over Marmot protocol."
        );
    }

    #[test]
    fn a_changed_word_keeps_the_keyword_spelling_and_the_following_mark() {
        let keywords = "run the eval again on the Parakeet model then we ship";
        let plain = "Run the eval again on the Padakee model, then we ship.";
        assert_eq!(transfer(keywords, plain), "Run the eval again on the Parakeet model, then we ship.");
    }

    #[test]
    fn keeps_questions_and_commas() {
        let keywords = "what does the eval say about the Granite model yes please";
        let plain = "What does the eval say about the granite model? Yes, please.";
        assert_eq!(transfer(keywords, plain), "What does the eval say about the Granite model? Yes, please.");
    }

    #[test]
    fn text_that_already_has_punctuation_is_unchanged() {
        let keywords = "Hello there. How are you";
        assert_eq!(transfer(keywords, "Hello there, how are you?"), keywords);
    }

    #[test]
    fn decodes_that_disagree_are_left_alone() {
        let keywords = "alpha beta gamma delta epsilon zeta";
        let plain = "One two three four five six.";
        assert_eq!(transfer(keywords, plain), keywords);
    }

    #[test]
    fn short_or_unspaced_text_is_unchanged() {
        assert_eq!(transfer("hello world", "Hello, world."), "hello world");
        assert_eq!(transfer("今日は晴れです", "今日は、晴れです。"), "今日は晴れです");
    }

    #[test]
    fn a_missing_word_in_the_keyword_decode_still_gets_the_mark() {
        let keywords = "please send the build to Amber today";
        let plain = "Please send the build to Amber today, okay.";
        assert_eq!(transfer(keywords, plain), "Please send the build to Amber today.");
    }
}
