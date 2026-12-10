//! One final cleanup pass after raw recognition windows have been assembled.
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
    finish_body(raw_text, language, preferred_terms, corrections, joins, &[], |_, _| {})
}

/// The cleanup of every job. `joins` are byte offsets in `raw_text` where two
/// recognition results were concatenated without alignment; no sound-alike window
/// spans one. `request_terms` are the words the caller of a recognition-service
/// request sent for it (`RecognizerIntent.EXTRA_BIASING_STRINGS`), empty otherwise;
/// they apply after the user's list.
pub(crate) fn finish_request(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
) -> String {
    finish_body(raw_text, language, preferred_terms, corrections, joins, request_terms, |_, _| {})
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
    let mut raw_before_cleanup = String::new();
    let mut after_corrections = String::new();
    let mut after_preferred = String::new();
    let mut after_request = String::new();
    let final_text = finish_body(
        raw_text,
        language,
        preferred_terms,
        corrections,
        joins,
        request_terms,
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
    let text = finish_body(raw_text, language, preferred_terms, corrections, joins, &[], |stage, text| {
        if matches!(stage, CleanupStage::AfterCorrections | CleanupStage::AfterPreferred) {
            snapshots.push(text.to_string());
        }
    });
    (text, snapshots)
}

fn finish_body(
    raw_text: String,
    language: OutputLanguage,
    preferred_terms: Option<&[String]>,
    corrections: Option<&[crate::personal_corrections::Rule]>,
    joins: &[usize],
    request_terms: &[String],
    mut snapshot: impl FnMut(CleanupStage, &str),
) -> String {
    snapshot(CleanupStage::RawBeforeCleanup, &raw_text);
    let mut joins = joins.to_vec();
    joins.sort_unstable();
    joins.dedup();
    // Match explicit rules against the raw assembled recognition result.
    // Joins exist only where long audio fell back to concatenation.
    let (text, protected) = match corrections {
        Some(rules) if joins.is_empty() => {
            crate::personal_corrections::apply_with_ranges(&raw_text, rules)
        }
        Some(rules) => crate::personal_corrections::apply_with_joins(&raw_text, rules, &mut joins),
        None => (raw_text, Vec::new()),
    };
    snapshot(CleanupStage::AfterCorrections, &text);
    // `looks_english` of the current text, once known.
    let mut english_looking = None;
    let (text, protected) = if let Some(terms) = preferred_terms {
        let gate = sound_alike_gate(language, &text, &mut english_looking);
        let (preferred, protected) = if gate.is_open() {
            crate::preferred_terms::apply_with_sound_alike(&text, terms, &protected, gate, &joins)
        } else {
            crate::preferred_terms::apply_with_ranges(&text, terms, &protected)
        };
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
        let (requested, protected) = crate::preferred_terms::apply_request(&text, request_terms, &protected);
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
        crate::english_fillers::remove_with_protected_owned(text, &protected)
    } else {
        text
    }
}

#[cfg(test)]
mod transcript_diagnostic_tests {
    use super::*;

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
