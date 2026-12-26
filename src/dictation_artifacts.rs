//! Small English repairs for text artifacts some models write: a hyphen followed by a
//! space inside a compound ("fast- performing") and a lower-case word after a full
//! stop, question mark or exclamation mark. Granite Speech 5 does both. Every repair
//! keeps text inside protected ranges (the user's own words, quotes, addresses)
//! untouched, and ignores the unsure cases: abbreviations, numbers, ellipses and
//! suspended hyphens such as "pre- and post-processing".
use std::ops::Range;

const SUSPENDED_HYPHEN_NEXT: &[&str] = &["and", "or", "nor", "but", "to", "through", "und", "oder"];
const ABBREVIATIONS: &[&str] = &[
    "mr", "mrs", "ms", "dr", "prof", "st", "vs", "etc", "eg", "ie", "approx", "inc", "ltd", "fig",
    "no", "vol", "dept", "est", "cf", "al", "jr", "sr", "aprox", "mon", "tue", "tues", "wed", "thu",
    "thur", "thurs", "fri", "sat", "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct",
    "nov", "dec", "min", "max", "avg", "ext", "tel", "ca", "ft", "lb", "oz", "approx", "misc",
];

fn inside(ranges: &[Range<usize>], offset: usize) -> bool {
    ranges.iter().any(|range| range.start <= offset && offset < range.end)
}

/// Returns the repaired text and the protected ranges moved to its offsets.
pub(crate) fn repair(text: String, protected: &[Range<usize>]) -> (String, Vec<Range<usize>>) {
    if !text.contains("- ") && !text.contains(". ") && !text.contains("? ") && !text.contains("! ") {
        return (text, protected.to_vec());
    }
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    // Byte offsets in `text` of the single spaces removed, in order.
    let mut removed: Vec<usize> = Vec::new();
    let mut copied = 0;
    let mut index = 0;
    while index < bytes.len() {
        let byte = bytes[index];
        if byte == b'-'
            && index > 0
            && bytes[index - 1].is_ascii_alphabetic()
            && bytes.get(index + 1) == Some(&b' ')
            && bytes.get(index + 2).is_some_and(u8::is_ascii_lowercase)
            && !inside(protected, index)
            && !inside(protected, index + 2)
        {
            let rest = &text[index + 2..];
            let next: String = rest.chars().take_while(|c| c.is_alphabetic()).collect();
            if !SUSPENDED_HYPHEN_NEXT.contains(&next.as_str()) {
                out.push_str(&text[copied..=index]);
                copied = index + 2;
                removed.push(index + 1);
                index += 2;
                continue;
            }
        }
        index += 1;
    }
    out.push_str(&text[copied..]);

    // Capitalise in the repaired text; map protection through the removals.
    let shift = |offset: usize| offset - removed.iter().take_while(|&&at| at < offset).count();
    let moved: Vec<Range<usize>> =
        protected.iter().map(|range| shift(range.start)..shift(range.end)).collect();
    let out_bytes = out.as_bytes();
    let mut capital_at: Vec<usize> = Vec::new();
    for (position, &byte) in out_bytes.iter().enumerate() {
        if !matches!(byte, b'.' | b'?' | b'!') || out_bytes.get(position + 1) != Some(&b' ') {
            continue;
        }
        let mut next = position + 1;
        while out_bytes.get(next) == Some(&b' ') {
            next += 1;
        }
        if !out_bytes.get(next).is_some_and(u8::is_ascii_lowercase) || inside(&moved, next) || inside(&moved, position) {
            continue;
        }
        // A lower-case start with a capital inside (iOS, eBay) is a name.
        let word_end = out[next..].find(|c: char| !c.is_alphanumeric()).map_or(out.len(), |at| next + at);
        if out[next..word_end].chars().any(|c| c.is_uppercase()) {
            continue;
        }
        if byte == b'.' {
            let start = out[..position]
                .char_indices()
                .rev()
                .find(|(_, c)| c.is_whitespace())
                .map_or(0, |(at, c)| at + c.len_utf8());
            let token = &out[start..position];
            let lower = token.trim_start_matches(|c: char| !c.is_alphanumeric()).to_lowercase();
            if token.chars().count() <= 1
                || token.contains('.')
                || token.chars().any(|c| c.is_ascii_digit())
                || ABBREVIATIONS.contains(&lower.as_str())
                || out_bytes.get(position.wrapping_sub(1)) == Some(&b'.')
            {
                continue;
            }
        }
        capital_at.push(next);
    }
    let mut out = out.into_bytes();
    for at in capital_at {
        out[at] = out[at].to_ascii_uppercase();
    }
    (String::from_utf8(out).expect("ASCII case change keeps UTF-8"), moved)
}

#[cfg(test)]
mod tests {
    use super::repair;

    fn fixed(text: &str) -> String {
        repair(text.to_string(), &[]).0
    }

    #[test]
    fn handles_unicode_space_and_abbreviations_and_suspended_hyphens() {
        assert_eq!(fixed("I saw\u{00a0}it. then left."), "I saw\u{00a0}it. Then left.");
        assert_eq!(fixed("We can meet on Mon. or Tue. or later."), "We can meet on Mon. or Tue. or later.");
        assert_eq!(fixed("We need neither pre- nor post-processing."), "We need neither pre- nor post-processing.");
    }

    #[test]
    fn leaves_mixed_case_names_after_a_sentence_end() {
        assert_eq!(repair("Done. iOS works.".to_string(), &[]).0, "Done. iOS works.");
    }

    #[test]
    fn joins_a_hyphen_left_open_inside_a_compound() {
        assert_eq!(fixed("a fast- performing application"), "a fast-performing application");
        assert_eq!(fixed("pre- and post-processing"), "pre- and post-processing");
        assert_eq!(fixed("one - two"), "one - two");
        assert_eq!(fixed("a- Big"), "a- Big");
    }

    #[test]
    fn capitalises_a_sentence_start_after_final_punctuation() {
        assert_eq!(fixed("make it accurate. keep working on this."), "make it accurate. Keep working on this.");
        assert_eq!(fixed("really? yes! ok"), "really? Yes! Ok");
    }

    #[test]
    fn leaves_abbreviations_numbers_and_ellipses_alone() {
        for text in ["see e.g. the list", "added in m.d.k. i think", "Dr. smith said", "etc. and more",
                     "issue 4888. then fix", "wait.. and see", "version 2. it", "a. b"] {
            assert_eq!(fixed(text), text, "{text}");
        }
    }

    #[test]
    fn keeps_protected_text_and_moves_its_range() {
        let text = "fast- one. iPhone and \"fast- two. x\" end";
        let quote = text.find('"').unwrap();
        let protected = vec![text.find("iPhone").unwrap()..text.find("iPhone").unwrap() + 6, quote..text.len() - 4];
        let (out, moved) = repair(text.to_string(), &protected);
        assert_eq!(out, "fast-one. iPhone and \"fast- two. x\" end");
        assert_eq!(&out[moved[0].clone()], "iPhone");
        assert_eq!(&out[moved[1].clone()], "\"fast- two. x\"");
    }
}
