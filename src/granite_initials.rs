//! Granite sometimes writes one letter per word, with a full stop after
//! each one. Only join *whole* tokens, never fragments of a URL or path.
use crate::personal_corrections::ActiveRules;
use crate::transcript_guard::{initials_core, is_letter_sequence, ProtectedText};
use std::ops::Range;

// Two letters or multiple words could easily be people's initials.
// Require a familiar initialism for these ambiguous cases.
fn familiar(word: &str) -> bool {
    const FAMILIAR: &[&str] = &[
        "MDK", "PR", "VPN", "AI", "API", "APK", "SDK", "URL", "USB", "CPU", "GPU", "DNS", "GPS",
        "HTML", "HTTP", "HTTPS", "SQL", "JSON", "IP", "PDF", "SSH", "TCP", "UDP", "UI", "UX", "QA",
        "ID", "QR", "SMS", "MMS", "CI", "CD", "OS", "PC", "IT",
    ];
    FAMILIAR.contains(&word)
}

struct Candidate {
    letters: String,
    end: usize,
    spaced: bool,
}

fn candidate(text: &str) -> Option<Candidate> {
    let mut best = None;
    let mut letters = String::new();
    let mut start = 0;
    loop {
        let rest = &text[start..];
        let size = rest.find(char::is_whitespace).unwrap_or(rest.len());
        let core = initials_core(&rest[..size]);
        let end = core.len() + usize::from(rest[core.len()..].starts_with('.'));
        // Smooth speech can also produce these three lowercase words.
        // Do not case-fold general words such as "it", "us", "id" or "ai".
        if start == 0 && matches!(core, "mdk" | "pr" | "vpn" | "Mdk" | "Vpn") {
            return Some(Candidate {
                letters: core.to_ascii_uppercase(),
                end: core.len(),
                spaced: false,
            });
        }
        if !is_letter_sequence(core) {
            break;
        }
        letters.extend(
            core.bytes()
                .step_by(2)
                .map(|b| b.to_ascii_uppercase() as char),
        );
        let compact = start == 0
            && letters.len() >= 3
            && !matches!(letters.as_str(), "AKA" | "WRT" | "USA" | "RIP");
        // "Option A. I think" and "I D..." are not reliable pairs.
        let ambiguous = start > 0
            && letters.len() == 2
            && letters.contains('I')
            && (core.len() == end || text.as_bytes().get(1) != Some(&b'.'));
        if compact || (familiar(&letters) && !ambiguous) {
            best = Some(Candidate {
                letters: letters.clone(),
                end: start + end,
                spaced: start != 0,
            });
        }
        if letters.len() >= 5 || end != size {
            break;
        }
        let next = rest[size..].trim_start_matches([' ', '\t']);
        if next.len() == rest.len() - size {
            break;
        }
        start = text.len() - next.len();
    }
    best
}

pub(super) fn repair(
    text: String,
    protected: &mut [Range<usize>],
    joins: &mut [usize],
    active: &ActiveRules<'_>,
) -> String {
    let literals = std::cell::OnceCell::new();
    let mut edits = Vec::new();
    let mut output = String::new();
    let mut copied = 0;
    let mut offset = 0;
    let mut prose = false;
    for chunk in text.split_inclusive(char::is_whitespace) {
        let token = chunk.trim_start_matches(['(', '[', '{']);
        offset += chunk.len();
        let start = offset - token.len();
        if start < copied || token.trim().is_empty() {
            continue;
        }
        let Some(mut found) = candidate(&text[start..]) else {
            prose = true;
            continue;
        };
        let end = start + found.end;
        let span = start..end;
        let guard = literals.get_or_init(|| ProtectedText::for_initials(&text, protected));
        let boundary = joins.partition_point(|&join| join <= start);
        if !guard.allows(start, end) || joins.get(boundary).is_some_and(|&join| join < end) {
            continue;
        }
        let raw = &text[span.clone()];
        let rest = &text[end..];
        let next = rest.trim_start();
        let capital = next.starts_with(char::is_uppercase)
            && !next
                .split_whitespace()
                .next()
                .is_some_and(|word| familiar(initials_core(word)))
            && candidate(next).is_none();
        if capital
            && (found.spaced || found.letters.len() == 2 || !familiar(&found.letters))
            && raw.starts_with(char::is_uppercase)
            && !matches!(
                next.split_whitespace().next(),
                Some("Then" | "I" | "It" | "This" | "The" | "We" | "Please")
            )
        {
            // J.R.R. Tolkien, P. R. Smith.
            continue;
        }
        // A saved direction may include the final dot or leave it to the
        // sentence. Neither spelling may be changed back into its source.
        if active.reverses(&text, &span, &found.letters, &literals)
            || (raw.ends_with('.')
                && active.reverses(&text, &(start..end - 1), &found.letters, &literals))
        {
            continue;
        }
        // Keep a full stop in prose at the end of a sentence, but drop the
        // final letter marker in a list of initials or before punctuation.
        if raw.ends_with('.')
            && (capital || (next.is_empty() && prose) || rest.starts_with(['\r', '\n']))
        {
            found.letters.push('.');
        }
        output.push_str(&text[copied..start]);
        output.push_str(&found.letters);
        copied = end;
        edits.push((end, output.len()));
    }
    if edits.is_empty() {
        return text;
    }
    output.push_str(&text[copied..]);
    // Only disjoint edits are accepted. Every protected endpoint and every
    // unaligned window join moves by the cumulative shift to its left.
    let moved = |offset: usize| {
        let count = edits.partition_point(|&(end, _)| end <= offset);
        if count == 0 {
            return offset;
        }
        let (end, written) = edits[count - 1];
        written + (offset - end)
    };
    for range in protected {
        *range = moved(range.start)..moved(range.end);
    }
    for join in joins {
        *join = moved(*join);
    }
    output
}

#[cfg(test)]
mod tests {
    use super::super::{finish_granite_request, finish_request, trace_request, OutputLanguage};
    use super::*;

    fn granite(raw: &str) -> String {
        finish_granite_request(
            raw.to_owned(),
            OutputLanguage::Unknown,
            None,
            None,
            &[],
            &[],
            &[],
        )
    }

    #[test]
    fn joins_spelled_initials_without_swallowing_neighbors_or_sentence_stops() {
        for (raw, expected) in [
            ("m.d.k. p.r. v.p. n.", "MDK PR VPN"),
            ("m.d.k. p.r. v.p. n. etcetera", "MDK PR VPN etcetera"),
            ("M. d. K. p. R. V. p. N.", "MDK PR VPN"),
            ("M D K P R V P N", "MDK PR VPN"),
            (
                "Can you check m.d.k before lunch?",
                "Can you check MDK before lunch?",
            ),
            (
                "Use the m.d.k., p.r. and v.p. n.!",
                "Use the MDK, PR and VPN!",
            ),
            ("Use the (v.p. n.) now.", "Use the (VPN) now."),
            (
                "Merge my p.r. Then connect the v.p. n.",
                "Merge my PR. Then connect the VPN.",
            ),
            (
                "Try a.p.i. over h.t.t.p.s. instead.",
                "Try API over HTTPS instead.",
            ),
            ("Unlisted x.y.z. works.", "Unlisted XYZ works."),
            (
                "Please check the mdk change today.",
                "Please check the MDK change today.",
            ),
            ("I opened a pr before lunch.", "I opened a PR before lunch."),
            ("Can you turn on the vpn?", "Can you turn on the VPN?"),
            ("The vpn. Then another pr.", "The VPN. Then another PR."),
        ] {
            assert_eq!(granite(raw), expected, "{raw}");
            assert_eq!(granite(expected), expected, "second pass for {raw}");
            assert_eq!(
                finish_request(raw.into(), OutputLanguage::Other, None, None, &[], &[]),
                raw
            );
        }
    }

    #[test]
    fn leaves_ordinary_abbreviations_names_and_literals_alone() {
        for raw in [
            "The U.S. and U.K. meet at 9 a.m. or 6 p.m.",
            "Examples e.g. and i.e. or a.k.a. here.",
            "Ask J.R.R. Tolkien and J. K. Rowling.",
            "Please ask P.R. Brown for details.",
            "Dr. P. R. Smith and J. R. R. Tolkien.",
            "I chose option A. I chose option B.",
            "Option C. I cannot decide.",
            "Select option A I think.",
            "Don't change mbk, mvk or B art.",
            "Use https://m.d.k/ and vpn.com or m.d.k@example.org",
            "m.d.k.txt www.p.r. m.d.k/abc v.p.n-2 älgvpn _mdk 1.2.3",
            "Try `m.d.k.` or “p.r. and v.p.n.” in quotes.",
            "Use 'mdk' or \"vpn\" here.",
            "v.p.\nn. stays split",
            "v.p., n. stays split",
        ] {
            assert_eq!(granite(raw), raw, "{raw}");
        }
    }

    #[test]
    fn corrections_beat_formatting_even_for_dotted_forms() {
        let rules = crate::personal_corrections::parse(
            "m => wrong\nm.d.k. => MyKit\nopen p.r. => open Pull Request\ncustom => v.p.n.\nvpn => VpnName"
        ).unwrap();
        let raw = "m.d.k. open p.r. custom vpn v.p. n. now";
        let expected = "MyKit open Pull Request v.p.n. VpnName VPN now";
        let normal = finish_granite_request(
            raw.into(),
            OutputLanguage::Unknown,
            None,
            Some(&rules),
            &[],
            &[],
            &[],
        );
        let (traced, stages) = trace_request(
            true,
            raw.into(),
            OutputLanguage::Unknown,
            None,
            Some(&rules),
            &[],
            &[],
            &[],
        );
        assert_eq!(normal, expected);
        assert_eq!(traced, normal);
        assert_eq!(stages.raw_before_cleanup, raw);
        assert_eq!(
            stages.after_corrections,
            "MyKit open Pull Request v.p.n. VpnName v.p. n. now"
        );
        assert_eq!(stages.result, normal);
    }

    #[test]
    fn saved_directions_survive_sentence_punctuation_and_other_models_keep_literals() {
        let rules = crate::personal_corrections::parse(
            "MDK => m.d.k.\nVPN => v.p.n\nopen p.r. => open Pull Request",
        )
        .unwrap();
        let raw = "Use m.d.k. Then use v.p.n.";
        assert_eq!(
            finish_granite_request(
                raw.into(),
                OutputLanguage::English,
                None,
                Some(&rules),
                &[],
                &[],
                &[]
            ),
            raw
        );
        assert_eq!(
            finish_request(
                "open p.r.".into(),
                OutputLanguage::English,
                None,
                Some(&rules),
                &[],
                &[]
            ),
            "open p.r."
        );
        assert_eq!(
            finish_request(
                "open p.r.".into(),
                OutputLanguage::English,
                None,
                Some(&rules),
                &[4],
                &[]
            ),
            "open p.r."
        );
    }

    #[test]
    fn respects_and_remaps_utf8_writes_and_unaligned_window_boundaries() {
        let input = "🌿 m.d.k. v.p. n. éclair p.r. now";
        let start = input.find("éclair").unwrap();
        let mut protected = [start..start + "éclair".len()];
        let mut joins = [input.find(" n.").unwrap()];
        let output = repair(
            input.to_string(),
            &mut protected,
            &mut joins,
            &ActiveRules::default(),
        );
        assert_eq!(output, "🌿 MDK v.p. n. éclair PR now");
        assert_eq!(&output[protected[0].clone()], "éclair");
        assert_eq!(&output[joins[0]..], " n. éclair PR now");
    }
}
