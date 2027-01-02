//! One final cleanup pass after raw recognition windows have been assembled.
#[path = "granite_initials.rs"]
mod granite_initials;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum OutputLanguage { English, Other, Unknown }
impl OutputLanguage {
    pub(crate) fn combine(self, next: Self) -> Self {
        match (self, next) {
            (Self::Other, _) | (_, Self::Other) => Self::Other,
            (Self::Unknown, _) | (_, Self::Unknown) => Self::Unknown,
            _ => Self::English,
        }
    }

    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::English => "english",
            Self::Other => "other",
            Self::Unknown => "unknown",
        }
    }
}

/// How a job's text is finished, whatever its words.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct Format {
    /// The text came from a Granite model.
    pub(crate) granite: bool,
    /// The user asked for the words as spoken: "um" and "uh" stay.
    pub(crate) exact_words: bool,
}

impl Format {
    #[cfg(test)]
    pub(crate) const GRANITE: Self = Self { granite: true, exact_words: false };
}

#[cfg(test)]
pub(crate) fn finish(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
) -> String {
    finish_with_joins(raw_text, language, preferred_terms, corrections, &[])
}

/// `joins` are byte offsets in `raw_text` where two recognition results were
/// concatenated without alignment; no sound-alike window spans one.
#[cfg(test)]
pub(crate) fn finish_with_joins(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
) -> String {
    finish_body(Format::default(), raw_text, language, preferred_terms, corrections, joins, &[], &[], |_, _| {})
}

/// The cleanup of every job. `joins` are byte offsets in `raw_text` where two
/// recognition results were concatenated without alignment; no sound-alike window
/// spans one. `request_terms` are the words the caller of a recognition-service
/// request sent for it (`RecognizerIntent.EXTRA_BIASING_STRINGS`), empty otherwise;
/// they apply after the user's list.
#[cfg(test)]
pub(crate) fn finish_request(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
) -> String {
    finish_body(Format::default(), raw_text, language, preferred_terms, corrections, joins, request_terms, &[], |_, _| {})
}

#[cfg(test)]
pub(crate) fn finish_request_with_acoustic(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
    acoustic: &[crate::granite_acoustic::Edit],
) -> String {
    if acoustic.is_empty() {
        return finish_request(raw_text, language, preferred_terms, corrections, joins, request_terms);
    }
    finish_body(Format::default(), raw_text, language, preferred_terms, corrections, joins, request_terms, acoustic, |_, _| {})
}

pub(crate) fn finish_job(
    format: Format,
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
    acoustic: &[crate::granite_acoustic::Edit],
) -> String {
    finish_body(format, raw_text, language, preferred_terms, corrections, joins, request_terms, acoustic, |_, _| {})
}

/// Per-stage UTF-8 byte ceiling for opt-in caller-audio transcript diagnostics.
pub(crate) const MAX_TRACE_STAGE_BYTES: usize = 4096;
const TRUNCATION_MARKER: &str = "...[truncated]";

/// Bounded stage snapshots captured from a single `finish_body` pass when
/// opt-in transcript diagnostics are enabled for a caller-audio request.
#[derive(Clone, PartialEq, Eq)]
pub(crate) struct CleanupTrace {
    /// Assembled raw text before cleanup (after context-edge punctuation settlement).
    pub(crate) raw_before_cleanup: String,
    /// Text after exact personal corrections.
    pub(crate) after_corrections: String,
    /// Text after user preferred words.
    pub(crate) after_preferred: String,
    /// Text after caller request terms (`EXTRA_BIASING_STRINGS`).
    pub(crate) after_request: String,
    /// Bounded copy of the final text returned by cleanup.
    pub(crate) result: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CleanupStage {
    RawBeforeCleanup,
    AfterCorrections,
    AfterPreferred,
    AfterRequest,
}

/// Truncates `text` to at most `max_bytes` UTF-8 bytes on a char boundary,
/// appending an explicit truncation marker when shortened.
pub(crate) fn bound_trace_text(text: &str, max_bytes: usize) -> String {
    if text.len() <= max_bytes {
        return text.to_string();
    }
    if max_bytes <= TRUNCATION_MARKER.len() {
        let mut end = max_bytes;
        while end > 0 && !TRUNCATION_MARKER.is_char_boundary(end) {
            end -= 1;
        }
        return TRUNCATION_MARKER[..end].to_string();
    }
    let mut prefix_limit = max_bytes - TRUNCATION_MARKER.len();
    while prefix_limit > 0 && !text.is_char_boundary(prefix_limit) {
        prefix_limit -= 1;
    }
    let mut out = String::with_capacity(prefix_limit + TRUNCATION_MARKER.len());
    out.push_str(&text[..prefix_limit]);
    out.push_str(TRUNCATION_MARKER);
    out
}

/// As `finish_request`, also capturing bounded stage snapshots via `finish_body`'s
/// observer for an opted-in caller-audio diagnostic. Returned text is identical.
pub(crate) fn finish_request_with_trace(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
) -> (String, CleanupTrace) {
    trace_request(Format::default(), raw_text, language, preferred_terms, corrections, joins, request_terms, &[])
}

pub(crate) fn trace_request_with_acoustic(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
    acoustic: &[crate::granite_acoustic::Edit],
) -> (String, CleanupTrace) {
    if acoustic.is_empty() {
        return finish_request_with_trace(raw_text, language, preferred_terms, corrections, joins, request_terms);
    }
    trace_request(Format::default(), raw_text, language, preferred_terms, corrections, joins, request_terms, acoustic)
}

pub(crate) fn trace_request(
    format: Format,
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
    acoustic: &[crate::granite_acoustic::Edit],
) -> (String, CleanupTrace) {
    let mut raw_before_cleanup = String::new();
    let mut after_corrections = String::new();
    let mut after_preferred = String::new();
    let mut after_request = String::new();
    let final_text = finish_body(
        format,
        raw_text,
        language,
        preferred_terms,
        corrections,
        joins,
        request_terms,
        acoustic,
        |stage, text| {
            let bounded = bound_trace_text(text, MAX_TRACE_STAGE_BYTES);
            match stage {
                CleanupStage::RawBeforeCleanup => raw_before_cleanup = bounded,
                CleanupStage::AfterCorrections => after_corrections = bounded,
                CleanupStage::AfterPreferred => after_preferred = bounded,
                CleanupStage::AfterRequest => after_request = bounded,
            }
        },
    );
    let result = bound_trace_text(&final_text, MAX_TRACE_STAGE_BYTES);
    let trace = CleanupTrace {
        raw_before_cleanup,
        after_corrections,
        after_preferred,
        after_request,
        result,
    };
    (final_text, trace)
}

/// The final text plus the text after corrections and after preferred words.
#[cfg(test)]
pub(crate) fn finish_snapshots(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
) -> (String, Vec<String>) {
    let mut snapshots = Vec::new();
    let text = finish_body(Format::default(), raw_text, language, preferred_terms, corrections, joins, &[], &[], |stage, text| {
        if matches!(stage, CleanupStage::AfterCorrections | CleanupStage::AfterPreferred) {
            snapshots.push(text.to_string());
        }
    });
    (text, snapshots)
}

fn has_disfluency(heard: &str) -> bool {
    let heard = heard.to_lowercase();
    let words: Vec<_> = heard.split(|c: char| !c.is_alphanumeric()).filter(|word| !word.is_empty()).collect();
    words.iter().any(|word| matches!(*word, "um" | "uh")) || words.windows(2).any(|pair| pair[0] == pair[1])
}

fn finish_body(
    format: Format,
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
    acoustic: &[crate::granite_acoustic::Edit],
    mut snapshot: impl FnMut(CleanupStage, &str),
) -> String {
    let Format { granite, exact_words } = format;
    snapshot(CleanupStage::RawBeforeCleanup, &raw_text);
    let raw_len = raw_text.len();
    let mut joins = joins.to_vec();
    joins.sort_unstable();
    joins.dedup();
    // Match explicit rules against the raw assembled recognition result.
    // Joins exist only where long audio fell back to concatenation.
    let saved_terms = preferred_terms.unwrap_or_default();
    let active = crate::personal_corrections::ActiveRules::new(corrections, granite);
    // A saved name can sound like a phrase with an "um" or a repeat in it.
    // Writing the name would delete that word, so exact words keeps the phrase.
    let spoken;
    let acoustic = if exact_words {
        spoken = acoustic.iter().filter(|edit| !has_disfluency(&edit.heard)).cloned().collect::<Vec<_>>();
        &spoken
    } else {
        acoustic
    };
    let (text, mut protected) = if acoustic.is_empty() || saved_terms.is_empty() {
        let exact = match corrections {
            Some(_) => active.apply_exact(&raw_text, &mut joins),
            None => (raw_text, Vec::new()),
        };
        snapshot(CleanupStage::AfterCorrections, &exact.0);
        exact
    } else {
        crate::personal_corrections::apply_with_acoustic(raw_text, &active, &mut joins, acoustic, saved_terms, |exact| {
            snapshot(CleanupStage::AfterCorrections, exact)
        })
    };
    let text = if granite {
        let text = granite_initials::repair(text, raw_len, &mut protected, &mut joins, &active);
        // Matching across "um" would delete it, so exact words keeps such phrases as spoken.
        let english = !exact_words && (language == OutputLanguage::English || (language == OutputLanguage::Unknown
            && (active.has_rules() || !saved_terms.is_empty()) && (text.contains("um") || text.contains("uh"))
            && crate::english_fillers::looks_english(&text)));
        active.apply_gaps(text, raw_len, &mut protected, &mut joins, english, saved_terms)
    } else {
        text
    };
    // `looks_english` of the current text, once known.
    let mut english_looking = None;
    let (text, protected) = if let Some(terms) = preferred_terms {
        // A protected write may complete a saved phrase. The normal phrase
        // match cannot cross that write, so protect the other words too.
        // Writes are sorted and disjoint in the corrected text.
        if !protected.is_empty() {
            let count = protected.len();
            for name in crate::preferred_terms::exact_name_ranges(&text, terms) {
                let writes = &protected[..count];
                let index = writes.partition_point(|range| range.end <= name.start);
                if writes.get(index).is_some_and(|range| range.start < name.end) {
                    protected.push(name);
                }
            }
        }
        let gate = sound_alike_gate(language, &text, &mut english_looking);
        let (preferred, protected) =
            crate::preferred_terms::apply_with_sound_alike(&text, terms, &protected, gate, &joins, &active);
        if preferred != text {
            english_looking = None;
        }
        (preferred, protected)
    } else {
        (text, protected)
    };
    snapshot(CleanupStage::AfterPreferred, &text);
    // The request's own words last: corrections and the user's matches are protected
    // by now, so a caller's word can only change text the user's rules left alone.
    let (text, protected) = if request_terms.is_empty() {
        (text, protected)
    } else {
        let (requested, protected) = crate::preferred_terms::apply_request(&text, request_terms, &protected, &active);
        if requested != text {
            english_looking = None;
        }
        (requested, protected)
    };
    snapshot(CleanupStage::AfterRequest, &text);
    // Guess only when language evidence is absent; a known non-English language always wins.
    if language == OutputLanguage::English
        || (language == OutputLanguage::Unknown
            && *english_looking.get_or_insert_with(|| crate::english_fillers::looks_english(&text))) {
        let (text, protected) = crate::dictation_artifacts::repair(text, &protected);
        if exact_words {
            text
        } else {
            crate::english_fillers::remove_with_protected_owned(text, &protected)
        }
    } else {
        text
    }
}

#[cfg(test)]
mod transcript_diagnostic_tests {
    use super::*;

    #[test]
    fn exact_words_keeps_a_filler_inside_a_correction_or_preferred_word() {
        let rules = crate::personal_corrections::parse("my kit => MyKit").unwrap();
        let terms = ["Offline Speech".into()];
        for granite in [false, true] {
            for language in [OutputLanguage::English, OutputLanguage::Unknown] {
                let finish = |exact_words, text: &str| finish_job(Format { granite, exact_words },
                    text.into(), language, Some(&terms), Some(&rules), &[], &[], &[]);
                let spoken = "I got my uh kit today and we use offline um speech with it.";
                assert_eq!(finish(true, spoken), spoken);
                assert_eq!(finish(true, "I got my kit today."), "I got MyKit today.");
                if granite {
                    assert_eq!(finish(false, spoken), "I got MyKit today and we use Offline Speech with it.");
                }
            }
        }
    }

    #[test]
    fn exact_words_rejects_a_sound_match_that_would_delete_a_spoken_word() {
        let finish = |exact_words, text: &str, heard: &str, term: &str| {
            let start = text.find(heard).unwrap();
            let edit = crate::granite_acoustic::Edit {
                span: start..start + heard.len(), heard: heard.into(), term: term.into(),
            };
            finish_job(Format { granite: true, exact_words }, text.into(), OutputLanguage::English,
                Some(&[term.into()]), None, &[], &[], &[edit])
        };
        for (text, heard, term, clean) in [
            ("Open um note today.", "um note", "UpNote", "Open UpNote today."),
            ("Load data um today.", "data um", "DataUnion", "Load DataUnion today."),
            ("Ask Alex Alex Chan today.", "Alex Alex Chan", "Alexander Chan", "Ask Alexander Chan today."),
        ] {
            assert_eq!(finish(false, text, heard, term), clean);
            assert_eq!(finish(true, text, heard, term), text);
        }
        // Other sound matches still work.
        assert_eq!(finish(true, "Ask Sanpec today.", "Sanpec", "Sinopec"), "Ask Sinopec today.");
    }

    #[test]
    fn exact_direction_wins_over_saved_and_caller_suggestions() {
        let terms = ["Kotlin".into()];
        let rules = crate::personal_corrections::parse("Kotlin => Kotolin").unwrap();
        for (saved, caller) in [(Some(&terms[..]), &[][..]), (None, &terms[..])] {
            let finish = |rules| finish_request_with_acoustic(
                "try kotolin".into(), OutputLanguage::English, saved, rules, &[], caller, &[],
            );
            assert_eq!(finish(Some(&rules)), "try kotolin");
            assert_eq!(finish(None).to_lowercase(), "try kotlin");
            let unrelated = crate::personal_corrections::parse("Kotlin => Language").unwrap();
            assert_eq!(finish(Some(&unrelated)), finish(None));
        }
    }

    #[test]
    fn exact_direction_also_protects_the_changed_words_in_context() {
        let terms = ["Kotlin".into()];
        for (pair, text) in [
            ("open Kotlin => open Kotolin", "Open kotolin today"),
            ("Kotlin now => Kotolin now", "Use kotolin now."),
            ("İ Kotlin => İ Kotolin", "Then İ kotolin."),
            ("écris Kotlin ici => écris Kotolin ici", "Écris kotolin ici."),
        ] {
            let rules = crate::personal_corrections::parse(pair).unwrap();
            for (saved, caller) in [(Some(&terms[..]), &[][..]), (None, &terms[..])] {
                let finish = |input: &str| finish_request_with_acoustic(
                    input.into(), OutputLanguage::English, saved, Some(&rules), &[], caller, &[],
                );
                assert_eq!(finish(text), text);
                assert_eq!(finish("Try kotolin instead.").to_lowercase(), "try kotlin instead.");
                assert_eq!(finish("Reopen kotolin nowish.").to_lowercase(), "reopen kotlin nowish.");
            }
        }
    }

    #[test]
    fn protected_literal_cannot_trigger_a_context_rule() {
        let terms = ["Kotlin".into()];
        let rules = crate::personal_corrections::parse("com Kotlin => com Kotolin").unwrap();
        let finish = |rules| finish_request_with_acoustic(
            "api.example.com kotolin".into(), OutputLanguage::English,
            Some(&terms), rules, &[], &[], &[],
        );
        assert_eq!(finish(Some(&rules)), finish(None));
        assert_eq!(finish(None).to_lowercase(), "api.example.com kotlin");
    }

    #[test]
    fn protected_context_still_counts_when_a_caller_suggests_the_old_spelling() {
        let saved = ["Open".into()];
        let caller = ["Kotlin".into()];
        let rules = crate::personal_corrections::parse("open Kotlin => open Kotolin").unwrap();
        let finish = |rules| finish_request_with_acoustic(
            "Open kotolin.".into(), OutputLanguage::English,
            Some(&saved), rules, &[], &caller, &[],
        );
        assert_eq!(finish(Some(&rules)), "Open kotolin.");
        assert_eq!(finish(None).to_lowercase(), "open kotlin.");
    }

    #[test]
    fn acoustic_suggestion_cannot_reverse_a_rule_after_an_offset_change() {
        let raw = "show resume then Pine Park";
        let terms = ["PinePark".into()];
        let start = raw.find("Pine Park").unwrap();
        let edits = [crate::granite_acoustic::Edit {
            span: start..raw.len(), heard: "Pine Park".into(), term: "PinePark".into(),
        }];
        let rules = crate::personal_corrections::parse("resume => Résumé\nPinePark => Pine Park").unwrap();
        let finish = |rules| finish_request_with_acoustic(
            raw.into(), OutputLanguage::Other, Some(&terms), rules, &[], &[], &edits,
        );
        assert_eq!(finish(Some(&rules)), "show Résumé then Pine Park");
        assert_eq!(finish(None), "show resume then PinePark");
    }

    #[test]
    fn acoustic_proposals_preserve_exact_rule_matches_and_trace() {
        let raw = "Han Jin Man and Sanpec.";
        let rules = crate::personal_corrections::parse("Han Jin Man => Han Jin-Man\nSinopec => Other").unwrap();
        let terms = ["Han Jinman".to_owned(), "Sinopec".to_owned()];
        let acoustic = [
            crate::granite_acoustic::Edit { span: 0..11, heard: "Han Jin Man".into(), term: "Han Jinman".into() },
            crate::granite_acoustic::Edit { span: 16..22, heard: "Sanpec".into(), term: "Sinopec".into() },
        ];
        let (text, trace) = trace_request_with_acoustic(
            raw.into(), OutputLanguage::Other, Some(&terms), Some(&rules), &[], &[], &acoustic,
        );
        assert_eq!(trace.raw_before_cleanup, raw);
        assert_eq!(trace.after_corrections, "Han Jin-Man and Sanpec.");
        assert_eq!(trace.after_preferred, "Han Jin-Man and Sinopec.");
        assert_eq!(text, trace.after_preferred);
    }

    #[test]
    fn exact_rules_across_joins_remap_disjoint_acoustic_spans_and_caller_terms() {
        let raw = "Àctual Han Jin Man and Sanpec.";
        let join = raw.find("Jin").unwrap();
        let rules = crate::personal_corrections::parse("Àctual Han Jin Man => Àctual H. J.").unwrap();
        let terms = ["Han Jinman".to_owned(), "Sinopec".to_owned()];
        let request = ["SINOPec".to_owned()];
        let start = raw.find("Sanpec").unwrap();
        let acoustic = [
            crate::granite_acoustic::Edit { span: start..start + 6, heard: "Sanpec".into(), term: "Sinopec".into() },
            crate::granite_acoustic::Edit { span: 8..19, heard: "Han Jin Man".into(), term: "Han Jinman".into() },
        ];
        assert_eq!(finish_request_with_acoustic(raw.to_owned(), OutputLanguage::Other, Some(&terms), Some(&rules), &[join], &request, &acoustic),
                   "Àctual H. J. and Sinopec.");
    }

    #[test]
    fn leading_case_and_terminal_period_settlement_keep_edit_offsets() {
        // The owned decode was "Sanpec and Lou Lou vuitton.". The edge
        // probes lower its first character and remove its final full stop.
        let settled = "sanpec and Lou Lou vuitton";
        let rules = crate::personal_corrections::parse("Sanpec => Exact Supplier").unwrap();
        let terms = ["Sinopec".to_owned(), "Louis Vuitton".to_owned()];
        let acoustic = [
            crate::granite_acoustic::Edit { span: 0..6, heard: "Sanpec".into(), term: "Sinopec".into() },
            crate::granite_acoustic::Edit { span: 11..26, heard: "Lou Lou vuitton".into(), term: "Louis Vuitton".into() },
        ];
        let finish = |rules| finish_request_with_acoustic(settled.into(), OutputLanguage::Other, Some(&terms), rules, &[], &[], &acoustic);
        assert_eq!(finish(Some(&rules)), "Exact Supplier and Louis Vuitton");
        assert_eq!(finish(None), "Sinopec and Louis Vuitton");
    }

    #[test]
    fn acoustic_proposals_use_the_final_saved_identity_and_raw_case() {
        let acoustic = [crate::granite_acoustic::Edit {
            span: 0..7,
            heard: "Salmpak".into(),
            term: "sinopec".into(),
        }];
        let finish = |raw: &str, terms: &[String]| finish_request_with_acoustic(
            raw.into(), OutputLanguage::Other, Some(terms), None, &[], &[], &acoustic,
        );
        assert_eq!(finish("Salmpak", &[]), "Salmpak");
        assert_eq!(finish("Salmpak", &["Sinopec".into()]), "Salmpak");
        assert_eq!(finish("Salmpak", &["sinopec".into()]), "Sinopec");
        assert_eq!(finish("salmpak", &["sinopec".into()]), "sinopec");
    }

    #[test]
    fn exact_writes_can_protect_a_disjoint_proposal() {
        let raw = "Keep start code Green Park end code then go to Green Park.";
        let rules = crate::personal_corrections::parse("start code => `\nend code => `").unwrap();
        let edits: Vec<_> = raw.match_indices("Green Park").map(|(start, heard)| crate::granite_acoustic::Edit {
            span: start..start + heard.len(), heard: heard.into(), term: "GreenPark".into(),
        }).collect();
        let (text, trace) = trace_request_with_acoustic(
            raw.into(), OutputLanguage::Other, Some(&["GreenPark".into()]), Some(&rules), &[], &[], &edits,
        );
        assert_eq!(trace.after_corrections, "Keep ` Green Park ` then go to Green Park.");
        assert_eq!(text, "Keep ` Green Park ` then go to GreenPark.");
    }

    #[test]
    fn exact_write_protects_the_rest_of_a_saved_phrase_from_text_guesses() {
        let raw = "Climb mountain Bright Hail tomorrow.";
        let rules = crate::personal_corrections::parse("mountain => Mount").unwrap();
        let terms = ["BrightHill".into(), "Mount Bright Hail".into()];
        let start = raw.find("Bright Hail").unwrap();
        let edit = crate::granite_acoustic::Edit {
            span: start..start + "Bright Hail".len(), heard: "Bright Hail".into(), term: "BrightHill".into(),
        };
        for edits in [&[][..], &[edit][..]] {
            let text = finish_request_with_acoustic(
                raw.into(), OutputLanguage::Unknown, Some(&terms), Some(&rules), &[], &[], edits,
            );
            assert_eq!(text, "Climb Mount Bright Hail tomorrow.");
        }
    }

    #[test]
    fn exact_suffix_protects_only_its_phrase_after_earlier_unicode_replacements() {
        let raw = "Use resume Bright Hail peak then Bright Hail.";
        let rules = crate::personal_corrections::parse("resume => Résumé\npeak => Summit").unwrap();
        let terms = ["Bright Hail Summit".into(), "BrightHill".into()];
        let text = finish_request_with_acoustic(
            raw.into(), OutputLanguage::English, Some(&terms), Some(&rules), &[], &["BrightHall".into()], &[],
        );
        assert_eq!(text, "Use Résumé Bright Hail Summit then BrightHill.");
    }

    #[test]
    fn exact_write_can_complete_a_whole_saved_phrase() {
        let raw = "Look at red Green Par now.";
        let rules = crate::personal_corrections::parse("red => Project").unwrap();
        let terms = ["GreenPark".into(), "Project Green Par".into()];
        let start = raw.find("Green Par").unwrap();
        let acoustic = [crate::granite_acoustic::Edit {
            span: start..start + "Green Par".len(), heard: "Green Par".into(), term: "GreenPark".into(),
        }];
        let finish = |rules| finish_request_with_acoustic(
            raw.into(), OutputLanguage::Unknown, Some(&terms), rules, &[], &[], &acoustic,
        );
        assert_eq!(finish(Some(&rules)), "Look at Project Green Par now.");
        assert_eq!(finish(None), "Look at red GreenPark now.");
    }

    #[test]
    fn acoustic_proposals_respect_complete_raw_literals() {
        let raw = "“Keep Salmpak” `Salmpak` https://Salmpak.example @Salmpak /Salmpak then Salmpak.";
        let edits: Vec<_> = raw.match_indices("Salmpak").map(|(start, heard)| crate::granite_acoustic::Edit {
            span: start..start + heard.len(),
            heard: heard.into(),
            term: "Sinopec".into(),
        }).collect();
        let join = raw.find("Salmpak").unwrap();
        assert_eq!(
            finish_request_with_acoustic(raw.into(), OutputLanguage::Other, Some(&["Sinopec".into()]), None, &[join], &[], &edits),
            "“Keep Salmpak” `Salmpak` https://Salmpak.example @Salmpak /Salmpak then Sinopec.",
        );
    }

    #[test]
    fn acoustic_proposals_cannot_overwrite_a_different_exact_saved_spelling() {
        let raw = "Clara Meyer met Clara and Salmpak.";
        let terms = ["Clara Meyer".into(), "Clara".into(), "Klara".into(), "Sinopec".into()];
        let mut edits: Vec<_> = raw.match_indices("Clara").map(|(start, heard)| crate::granite_acoustic::Edit {
            span: start..start + heard.len(),
            heard: heard.into(),
            term: "Klara".into(),
        }).collect();
        let start = raw.find("Salmpak").unwrap();
        edits.push(crate::granite_acoustic::Edit { span: start..start + 7, heard: "Salmpak".into(), term: "Sinopec".into() });
        assert_eq!(
            finish_request_with_acoustic(raw.into(), OutputLanguage::Other, Some(&terms), None, &[], &[], &edits),
            "Clara Meyer met Clara and Sinopec.",
        );
        let terms = ["Clara Meyer".into(), "Klara".into(), "Sinopec".into()];
        let (_, trace) = trace_request_with_acoustic(raw.into(), OutputLanguage::Other, Some(&terms), None, &[], &[], &edits[..1]);
        assert!(trace.after_preferred.starts_with("Clara Meyer"));
    }

    #[test]
    fn output_language_labels_are_stable() {
        assert_eq!(OutputLanguage::English.as_str(), "english");
        assert_eq!(OutputLanguage::Other.as_str(), "other");
        assert_eq!(OutputLanguage::Unknown.as_str(), "unknown");
    }

    #[test]
    fn bound_trace_text_respects_utf8_char_boundaries_and_marks_truncation() {
        assert_eq!(bound_trace_text("", 16), "");
        assert_eq!(bound_trace_text("hello", 5), "hello");

        let ascii = "a".repeat(MAX_TRACE_STAGE_BYTES + 10);
        let bounded = bound_trace_text(&ascii, MAX_TRACE_STAGE_BYTES);
        assert_eq!(bounded.len(), MAX_TRACE_STAGE_BYTES);
        assert!(bounded.ends_with(TRUNCATION_MARKER));

        // 4-byte emoji straddling the prefix boundary (19 - 14 = 5 -> backs up to 4).
        let emojis = "😀😀😀😀😀";
        let bounded_emoji = bound_trace_text(emojis, 19);
        assert_eq!(bounded_emoji, format!("😀{TRUNCATION_MARKER}"));
        assert!(bounded_emoji.len() <= 19);

        // 3-byte CJK straddling the prefix boundary (18 - 14 = 4 -> backs up to 3).
        let cjk = "中文测试文本示例";
        let bounded_cjk = bound_trace_text(cjk, 18);
        assert_eq!(bounded_cjk, format!("中{TRUNCATION_MARKER}"));
        assert!(bounded_cjk.len() <= 18);

        assert_eq!(bound_trace_text("abcdef", 0), "");
        assert_eq!(bound_trace_text("abcdef", 5).len(), 5);
    }

    #[test]
    fn finish_snapshots_preserves_two_stage_contract() {
        let preferred = vec!["GitHub".to_string()];
        let (final_text, snapshots) = finish_snapshots(
            "github".to_string(),
            OutputLanguage::Other,
            Some(&preferred),
            None,
            &[],
        );
        assert_eq!(snapshots.len(), 2);
        assert_eq!(
            final_text,
            finish_request("github".to_string(), OutputLanguage::Other, Some(&preferred), None, &[], &[])
        );
    }

    #[test]
    fn finish_request_with_trace_matches_untraced_output_and_bounds_stages() {
        let preferred = vec!["OpenAI".to_string()];
        let request_terms = vec!["CallerTerm".to_string()];
        let raw = format!("{} openai callerterm", "word ".repeat(900));
        assert!(raw.len() > MAX_TRACE_STAGE_BYTES);

        let untraced = finish_request(
            raw.clone(),
            OutputLanguage::Other,
            Some(&preferred),
            None,
            &[],
            &request_terms,
        );
        let (traced, trace) = finish_request_with_trace(
            raw.clone(),
            OutputLanguage::Other,
            Some(&preferred),
            None,
            &[],
            &request_terms,
        );

        assert_eq!(traced, untraced);
        assert!(traced.len() > MAX_TRACE_STAGE_BYTES);
        assert!(trace.raw_before_cleanup.len() <= MAX_TRACE_STAGE_BYTES);
        assert!(trace.after_corrections.len() <= MAX_TRACE_STAGE_BYTES);
        assert!(trace.after_preferred.len() <= MAX_TRACE_STAGE_BYTES);
        assert!(trace.after_request.len() <= MAX_TRACE_STAGE_BYTES);
        assert!(trace.result.len() <= MAX_TRACE_STAGE_BYTES);
        assert!(trace.raw_before_cleanup.ends_with(TRUNCATION_MARKER));
        assert!(trace.result.ends_with(TRUNCATION_MARKER));
        assert_eq!(trace.raw_before_cleanup, bound_trace_text(&raw, MAX_TRACE_STAGE_BYTES));
        assert_eq!(trace.result, bound_trace_text(&traced, MAX_TRACE_STAGE_BYTES));
    }

    #[test]
    fn finish_request_with_trace_records_stage_progression() {
        let preferred = vec!["GitHub".to_string()];
        let request_terms = vec!["BazQux".to_string()];
        let raw = "hello github bazqux".to_string();

        let after_preferred_expected = finish_request(
            raw.clone(),
            OutputLanguage::Other,
            Some(&preferred),
            None,
            &[],
            &[],
        );
        let (final_text, trace) = finish_request_with_trace(
            raw.clone(),
            OutputLanguage::Other,
            Some(&preferred),
            None,
            &[],
            &request_terms,
        );

        assert_eq!(trace.raw_before_cleanup, raw);
        assert_eq!(trace.after_corrections, raw);
        assert_eq!(trace.after_preferred, after_preferred_expected);
        assert_eq!(trace.after_request, final_text);
        assert_eq!(trace.result, final_text);
    }
}

/// Sound-alike keys are English. Without language evidence a single word is
/// matched only in English-looking text, and words are joined only when the
/// whole text is ASCII and each joined word is an English word.
/// `english_looking` caches `looks_english(text)`.
fn sound_alike_gate(
    language: OutputLanguage,
    text: &str,
    english_looking: &mut Option<bool>,
) -> crate::preferred_terms::sound_alike::Gate {
    use crate::preferred_terms::sound_alike::Gate;
    match language {
        OutputLanguage::English => Gate { single: true, multi: true, multi_common_only: false },
        OutputLanguage::Other => Gate { single: false, multi: false, multi_common_only: false },
        OutputLanguage::Unknown => Gate {
            single: *english_looking.get_or_insert_with(|| crate::english_fillers::looks_english(text)),
            multi: text.is_ascii(),
            multi_common_only: true,
        },
    }
}
