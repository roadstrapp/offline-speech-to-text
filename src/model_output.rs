//! Model-boundary fixes shared by every speech model: the shortest input a run
//! accepts and control markers that some models write into their text.

/// Shortest input passed to a model run, 70 ms at 16 kHz. Granite Speech 5
/// rejects anything shorter instead of returning an empty transcript.
pub(crate) const MIN_RUN_SAMPLES: usize = 1120;

/// Pads a clip shorter than [`MIN_RUN_SAMPLES`] with trailing silence. Longer
/// clips are returned unchanged without a copy.
pub(crate) fn padded_for_run(samples: &[f32]) -> std::borrow::Cow<'_, [f32]> {
    if samples.len() >= MIN_RUN_SAMPLES {
        return std::borrow::Cow::Borrowed(samples);
    }
    let mut padded = samples.to_vec();
    padded.resize(MIN_RUN_SAMPLES, 0.0);
    std::borrow::Cow::Owned(padded)
}

/// Removes control markers such as `<|nospeech|>` (Granite Speech 5 writes it
/// for silence, sometimes followed by a full stop) and tidies the spaces they
/// leave. Only `<|name|>` with a plain ASCII name counts as a marker; any other
/// text is kept as written. Punctuation left with no word is no speech. Only
/// for models known to write markers: other models may transcribe such text.
pub(crate) fn strip_control_markers(text: &str) -> std::borrow::Cow<'_, str> {
    if !text.contains("<|") {
        return std::borrow::Cow::Borrowed(text);
    }
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    let mut removed = false;
    while let Some(start) = rest.find("<|") {
        let after = &rest[start + 2..];
        match after.find("|>") {
            Some(end) if is_marker_name(&after[..end]) => {
                out.push_str(&rest[..start]);
                rest = &after[end + 2..];
                removed = true;
            }
            _ => {
                out.push_str(&rest[..start + 2]);
                rest = after;
            }
        }
    }
    out.push_str(rest);
    if !removed {
        return std::borrow::Cow::Borrowed(text);
    }
    if !out.chars().any(char::is_alphanumeric) {
        return std::borrow::Cow::Owned(String::new());
    }
    std::borrow::Cow::Owned(out.split_whitespace().collect::<Vec<_>>().join(" "))
}

fn is_marker_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 32
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn short_clips_are_padded_to_the_run_minimum() {
        assert_eq!(padded_for_run(&[0.5; 10]).len(), MIN_RUN_SAMPLES);
        assert_eq!(padded_for_run(&[0.5; 10])[..10], [0.5; 10]);
        assert!(padded_for_run(&[0.5; 10])[10..].iter().all(|s| *s == 0.0));
        let long = vec![0.25; MIN_RUN_SAMPLES];
        assert!(matches!(padded_for_run(&long), std::borrow::Cow::Borrowed(_)));
    }

    #[test]
    fn control_markers_are_removed() {
        assert_eq!(strip_control_markers("<|nospeech|>"), "");
        assert_eq!(strip_control_markers(" <|nospeech|> "), "");
        assert_eq!(strip_control_markers("Hello <|nospeech|> world"), "Hello world");
        assert_eq!(strip_control_markers("<|en|>Hello"), "Hello");
        assert_eq!(strip_control_markers("<|nospeech|>."), "");
        assert_eq!(strip_control_markers(" <|nospeech|> . "), "");
        assert_eq!(strip_control_markers("<|nospeech|> 42."), "42.");
    }

    #[test]
    fn ordinary_text_is_kept_exactly() {
        for text in ["Hello  world ", "a <| b |> c", "x <|é|> y", "<|", "|>", "a<|b"] {
            assert!(matches!(strip_control_markers(text), std::borrow::Cow::Borrowed(t) if t == text));
        }
    }
}
