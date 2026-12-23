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
        // An undotted article in "a P.I." isn't the first letter of API.
        if letters == "A" && text.as_bytes().get(1) != Some(&b'.') && end > 1 {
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
    raw_len: usize,
    protected: &mut Vec<Range<usize>>,
    joins: &mut [usize],
    active: &ActiveRules<'_>,
) -> String {
    let literals = std::cell::OnceCell::new();
    let context = std::cell::OnceCell::new();
    let mut formatted = Vec::new();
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
        // A protected neighboring write cannot be part of a new exact
        // replacement, but it can establish a saved spelling's context.
        if !protected.is_empty() && active.has_rules() {
            context.get_or_init(|| ProtectedText::for_initials(&text, &[]));
            let proposed = found.letters.to_ascii_lowercase();
            if active.reverses_context(&text, &span, &proposed, &context)
                || (raw.ends_with('.')
                    && active.reverses_context(&text, &(start..end - 1), &proposed, &context))
            {
                continue;
            }
        }
        // Keep a full stop in prose at the end of a sentence, but drop the
        // final letter marker in a list of initials or before punctuation.
        if raw.ends_with('.')
            && (capital || (next.is_empty() && prose) || rest.starts_with(['\r', '\n']))
        {
            found.letters.push('.');
        }
        output.push_str(&text[copied..start]);
        if active.has_rules() {
            let count = found.letters.trim_end_matches('.').len();
            formatted.push(output.len()..output.len() + count);
        }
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
    for range in protected.iter_mut() {
        *range = moved(range.start)..moved(range.end);
    }
    for join in joins.iter_mut() {
        *join = moved(*join);
    }
    active.apply_formatted(output, raw_len, &formatted, protected, joins)
}

#[cfg(test)]
mod tests {
    use super::super::{finish_job, finish_request, trace_request, Format, OutputLanguage};
    use super::*;

    fn granite(raw: &str) -> String {
        finish_job(
            Format::GRANITE,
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
            "I need a P.I. for this.",
            "A p.i. can help.",
            "I need a P. I. for this.",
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
        let expected = "MyKit open Pull Request v.p.n. VpnName VpnName now";
        let normal = finish_job(
            Format::GRANITE,
            raw.into(),
            OutputLanguage::Unknown,
            None,
            Some(&rules),
            &[],
            &[],
            &[],
        );
        let (traced, stages) = trace_request(
            Format::GRANITE,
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
            finish_job(
            Format::GRANITE,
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
    fn exact_rules_apply_to_the_displayed_initials_and_whole_phrases() {
        for (raw, rules, expected) in [
            ("m.d.k. p.r.", "MDK PR => m.d.k. p.r.", "m.d.k. p.r."),
            (
                "Use m.d.k. p.r.",
                "MDK PR => m.d.k. p.r.",
                "Use m.d.k. p.r.",
            ),
            ("p.r.", "PR => pull request", "pull request"),
            (
                "launch m.d.k.",
                "launch => use\nuse MDK => use m.d.k.",
                "use m.d.k.",
            ),
            ("v.p. n.", "VPN => corporate network", "corporate network"),
            (
                "Open p.r. today.",
                "open PR today => Review today",
                "Review today.",
            ),
            (
                "v.p. n. now",
                "VPN => network\nnetwork => wrong",
                "network now",
            ),
            (
                "p.r. now",
                "p.r. => raw\nPR now => wrong\nraw => wrong",
                "raw now",
            ),
            (
                "one p.r.",
                "one => two\ntwo PR => wrong\nPR => request",
                "two request.",
            ),
            (
                "Use p.r.",
                "PR => pull request\npull request => wrong",
                "Use pull request.",
            ),
            ("m.d.k. p.r.", "PR => wrong\nMDK PR => both", "both"),
            ("m.d.k. p.r.", "MDK => m.d.k.\nMDK PR => both", "both"),
        ] {
            let rules = crate::personal_corrections::parse(rules).unwrap();
            assert_eq!(
                finish_job(
            Format::GRANITE,
                    raw.into(),
                    OutputLanguage::Unknown,
                    None,
                    Some(&rules),
                    &[],
                    &[],
                    &[]
                ),
                expected,
                "{raw}"
            );
        }
    }

    #[test]
    fn formatted_rules_cannot_cross_acoustic_writes_or_unaligned_joins() {
        let terms = ["PinePark".to_string()];
        let rules = crate::personal_corrections::parse(
            "PinePark PR => wrong\nPR VPN => wrong\nPR => request\nVPN => network",
        )
        .unwrap();
        let raw = "Pine Park p.r. v.p.n. now";
        let edits = [crate::granite_acoustic::Edit {
            span: 0..9,
            heard: "Pine Park".into(),
            term: "PinePark".into(),
        }];
        let joins = [raw.find("v.p.n.").unwrap()];
        let result = finish_job(
            Format::GRANITE,
            raw.into(),
            OutputLanguage::Unknown,
            Some(&terms),
            Some(&rules),
            &joins,
            &[],
            &edits,
        );
        assert_eq!(result, "PinePark request network now");
    }

    #[test]
    fn formatted_writes_shift_previous_protection_and_joins_for_both_rule_indexes() {
        let input = format!("{} p.r. déjà v.p. n. now", "🪴".repeat(90));
        let raw_join = input.find("v.p.").unwrap();
        let prior = input.find("déjà").unwrap();
        let prefix = "PR => pull request\nVPN => accès réseau\ndéjà => wrong\n";
        let extras: String = (0..40).map(|i| format!("test{i} => new{i}\n")).collect();
        for list in [prefix.to_owned(), format!("{prefix}{extras}")] {
            let rules = crate::personal_corrections::parse(&list).unwrap();
            let active = ActiveRules::new(Some(&rules), true);
            let mut protected = vec![prior..prior + "déjà".len()];
            let mut joins = [raw_join];
            let out = repair(
                input.clone(),
                input.len(),
                &mut protected,
                &mut joins,
                &active,
            );
            let writes: Vec<_> = protected.into_iter().map(|range| &out[range]).collect();
            assert_eq!(writes, ["pull request", "déjà", "accès réseau"]);
            assert_eq!(&out[joins[0]..], "accès réseau now");
        }
    }

    #[test]
    fn raw_and_formatted_rules_share_the_expansion_ceiling() {
        let replacement = "z".repeat(75);
        let rules = crate::personal_corrections::parse(&format!(
            "one => {replacement}\nPR => {replacement}"
        ))
        .unwrap();
        // Each pass separately would fit. The combined growth would exceed 4096 bytes.
        let raw = "one ".repeat(35) + &"p.r. ".repeat(35);
        let expected = format!("{replacement} ").repeat(35) + &"PR ".repeat(34) + "PR. ";
        assert_eq!(
            finish_job(
            Format::GRANITE,
                raw,
                OutputLanguage::Other,
                None,
                Some(&rules),
                &[],
                &[],
                &[]
            ),
            expected
        );
    }

    #[test]
    fn respects_and_remaps_utf8_writes_and_unaligned_window_boundaries() {
        let input = "🌿 m.d.k. v.p. n. éclair p.r. now";
        let start = input.find("éclair").unwrap();
        let mut protected = vec![start..start + "éclair".len()];
        let mut joins = [input.find(" n.").unwrap()];
        let output = repair(
            input.to_string(),
            input.len(),
            &mut protected,
            &mut joins,
            &ActiveRules::default(),
        );
        assert_eq!(output, "🌿 MDK v.p. n. éclair PR now");
        assert_eq!(&output[protected[0].clone()], "éclair");
        assert_eq!(&output[joins[0]..], " n. éclair PR now");
    }
}
