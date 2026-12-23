//! Preferred-word substitutions for Cohere Transcribe 2.0 Nano. Spelling and
//! rough sound propose where a listed term may have been misheard; the model's
//! own decoder then says how plausible the audio makes the edited sentence.

use crate::granite_acoustic::{Edit, Observed};
use std::ops::Range;

const MAX_WORDS: usize = 5;
const MAX_CANDIDATES: usize = 8;
/// Mean of the spelling and rough-sound similarity.
const MIN_SIMILARITY: f32 = 0.6;
/// Lowest accepted log P(edited) - log P(heard). Tuned on development speech.
const MIN_GAIN: f32 = -8.0;

struct Candidate<'a> {
    span: Range<usize>,
    term: &'a str,
    similarity: f32,
}

/// Lowercase letters and digits, words separated by one space.
fn plain(text: &str) -> Vec<char> {
    let mut out = Vec::new();
    for word in text.split_whitespace() {
        let start = out.len();
        out.extend(word.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase));
        if start > 0 && out.len() > start {
            out.insert(start, ' ');
        }
    }
    out
}

/// Letters folded by rough sound: every vowel alike, common spellings merged.
fn sound(plain: &[char]) -> Vec<char> {
    let mut out: Vec<char> = Vec::new();
    let mut chars = plain.iter().copied().filter(|&c| c != ' ').peekable();
    while let Some(c) = chars.next() {
        let next = chars.peek().copied();
        let (folded, pair) = match (c, next) {
            ('p', Some('h')) => ('f', true),
            ('s', Some('c')) => ('s', true),
            ('t', Some('h')) => ('t', true),
            ('h', _) => continue,
            ('c' | 'q' | 'g', _) => ('k', false),
            ('z' | 'x', _) => ('s', false),
            ('w' | 'b', _) => ('v', false),
            ('d', _) => ('t', false),
            ('a' | 'e' | 'i' | 'j' | 'o' | 'u' | 'y', _) => ('a', false),
            (c, _) if !c.is_ascii() => ('a', false),
            (c, _) => (c, false),
        };
        if pair {
            chars.next();
        }
        if out.last() != Some(&folded) {
            out.push(folded);
        }
    }
    out
}

/// 1 - edit distance / longer length.
fn similarity(a: &[char], b: &[char]) -> f32 {
    let longer = a.len().max(b.len()).max(1);
    let mut row: Vec<usize> = (0..=b.len()).collect();
    for (i, x) in a.iter().enumerate() {
        let mut diagonal = std::mem::replace(&mut row[0], i + 1);
        for (j, y) in b.iter().enumerate() {
            let cost = (diagonal + usize::from(x != y)).min(row[j] + 1).min(row[j + 1] + 1);
            diagonal = std::mem::replace(&mut row[j + 1], cost);
        }
    }
    1.0 - row[b.len()] as f32 / longer as f32
}

/// Byte spans of the words without outer punctuation or a possessive.
fn words(text: &str) -> Vec<Range<usize>> {
    text.split_whitespace()
        .filter_map(|word| {
            let offset = word.as_ptr() as usize - text.as_ptr() as usize;
            let core = word.trim_matches(|c: char| !c.is_alphanumeric());
            let start = offset + (core.as_ptr() as usize - word.as_ptr() as usize);
            let core = core.strip_suffix("'s").unwrap_or(core);
            (!core.is_empty()).then(|| start..start + core.len())
        })
        .collect()
}

/// "Trump" and "Trumps", or "Gingrich" and "Newt Gingrich": another form, not a mishearing.
fn differs_at_one_end(a: &[char], b: &[char]) -> bool {
    let (short, long) = if a.len() < b.len() { (a, b) } else { (b, a) };
    long.starts_with(short) || long.ends_with(short)
}

fn candidates<'a>(text: &str, terms: &'a [String]) -> Vec<Candidate<'a>> {
    let words = words(text);
    let mut spans = Vec::new();
    for (first, start) in words.iter().enumerate() {
        for (count, end) in words[first..].iter().take(MAX_WORDS).enumerate() {
            let heard = plain(&text[start.start..end.end]);
            let folded = sound(&heard);
            spans.push((start.start..end.end, count + 1, heard, folded));
        }
    }
    let mut all = Vec::new();
    for term in terms {
        let wanted = plain(term);
        if wanted.is_empty() {
            continue;
        }
        let folded = sound(&wanted);
        let longest = wanted.iter().filter(|&&c| c == ' ').count() + 3;
        let mut own: Vec<Candidate> = spans
            .iter()
            .filter(|(_, count, heard, _)| {
                *count <= longest && !heard.windows(wanted.len()).enumerate().any(|(at, part)| {
                    part == wanted
                        && (at == 0 || heard[at - 1] == ' ')
                        && heard.get(at + wanted.len()).is_none_or(|&c| c == ' ')
                }) && !differs_at_one_end(heard, &wanted)
            })
            .filter_map(|(span, _, heard, sounds)| {
                let similarity = (similarity(heard, &wanted) + similarity(sounds, &folded)) / 2.0;
                (similarity >= MIN_SIMILARITY).then(|| Candidate { span: span.clone(), term, similarity })
            })
            .collect();
        own.sort_by(|a, b| b.similarity.total_cmp(&a.similarity));
        all.extend(own.into_iter().take(2));
    }
    all.sort_by(|a, b| b.similarity.total_cmp(&a.similarity));
    all.truncate(MAX_CANDIDATES);
    all
}

/// The accepted, disjoint edits in text order. `score` gives one gain per edited text.
pub(crate) fn edits(text: &str, terms: &[String], score: impl FnOnce(&[String]) -> Vec<f32>) -> Vec<Edit> {
    let candidates = candidates(text, terms);
    if candidates.is_empty() {
        return Vec::new();
    }
    let edited: Vec<String> = candidates
        .iter()
        .map(|c| [&text[..c.span.start], c.term, &text[c.span.end..]].concat())
        .collect();
    let mut accepted: Vec<_> = score(&edited).into_iter().zip(candidates).filter(|(gain, _)| *gain >= MIN_GAIN).collect();
    accepted.sort_by(|a, b| b.0.total_cmp(&a.0));
    let mut edits: Vec<Edit> = Vec::new();
    for (_, c) in accepted {
        if edits.iter().all(|e| e.span.end <= c.span.start || c.span.end <= e.span.start) {
            edits.push(Edit { heard: text[c.span.clone()].to_owned(), span: c.span, term: c.term.to_owned() });
        }
    }
    edits.sort_by_key(|e| e.span.start);
    edits
}

/// Run `decode` with the term check registered around this one synchronous native run.
#[cfg(feature = "granite-ctc-emissions")]
pub(crate) fn run<T>(terms: &[String], decode: impl FnOnce() -> T) -> (T, Observed) {
    if terms.is_empty() {
        return (decode(), Observed::default());
    }
    native::observe(terms, decode)
}

#[cfg(not(feature = "granite-ctc-emissions"))]
pub(crate) fn run<T>(_terms: &[String], decode: impl FnOnce() -> T) -> (T, Observed) {
    (decode(), Observed::default())
}

#[cfg(feature = "granite-ctc-emissions")]
mod native {
    use super::Observed;
    use std::ffi::{c_char, c_void, CString};
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use std::{ptr, slice, str};

    type Score = unsafe extern "C" fn(*mut c_void, *const *const c_char, i32, *mut f32) -> i32;
    type Callback = unsafe extern "C" fn(*mut c_void, *const c_char, usize, Score, *mut c_void);

    extern "C" {
        fn ostt_nano_terms_observe_v1(callback: Option<Callback>, data: *mut c_void) -> i32;
    }

    struct Capture<'a> {
        terms: &'a [String],
        observed: Observed,
    }

    struct Registration;

    impl Drop for Registration {
        fn drop(&mut self) {
            // SAFETY: clear on the same thread that installed the callback.
            unsafe {
                ostt_nano_terms_observe_v1(None, ptr::null_mut());
            }
        }
    }

    pub(super) fn observe<T>(terms: &[String], decode: impl FnOnce() -> T) -> (T, Observed) {
        let mut capture = Capture { terms, observed: Observed::default() };
        // SAFETY: the C++ runtime calls back synchronously on this thread.
        // Capture stays live, and Registration clears it before return or unwinding.
        let installed = unsafe {
            ostt_nano_terms_observe_v1(Some(check), (&mut capture as *mut Capture<'_>).cast())
        } != 0;
        let registration = installed.then_some(Registration);
        let result = decode();
        drop(registration);
        (result, capture.observed)
    }

    unsafe extern "C" fn check(data: *mut c_void, text: *const c_char, bytes: usize, score: Score, ctx: *mut c_void) {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: `observe` installed a live Capture, and the runtime lends these bytes for the call.
            let (capture, text) = unsafe {
                (&mut *data.cast::<Capture<'_>>(), slice::from_raw_parts(text.cast::<u8>(), bytes))
            };
            let Ok(text) = str::from_utf8(text) else { return };
            let edits = super::edits(text, capture.terms, |edited| {
                let Ok(edited) = edited.iter().map(|text| CString::new(text.as_str())).collect::<Result<Vec<_>, _>>() else {
                    return Vec::new();
                };
                let pointers: Vec<_> = edited.iter().map(|text| text.as_ptr()).collect();
                let mut gains = vec![f32::NEG_INFINITY; pointers.len()];
                // SAFETY: both arrays hold `pointers.len()` items for the length of the call.
                unsafe { score(ctx, pointers.as_ptr(), pointers.len() as i32, gains.as_mut_ptr()) };
                gains
            });
            capture.observed = Observed::new(text.to_owned(), edits);
        }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn terms(list: &[&str]) -> Vec<String> {
        list.iter().map(|t| (*t).to_owned()).collect()
    }

    #[test]
    fn only_terms_the_decoder_finds_plausible_are_written() {
        let text = "Bush, Jamie Simonoff's friend, met Bryan.";
        let list = terms(&["Jamie Siminoff", "Byron"]);
        let run = |plausible: &str| edits(text, &list, |edited| {
            edited.iter().map(|e| if e == plausible { -3.0 } else { MIN_GAIN - 0.1 }).collect()
        });
        assert_eq!(run("Bush, Jamie Siminoff's friend, met Bryan."), [Edit {
            span: 6..20, heard: "Jamie Simonoff".into(), term: "Jamie Siminoff".into(),
        }]);
        assert_eq!(run("Bush, Jamie Simonoff's friend, met Byron."), [Edit {
            span: 35..40, heard: "Bryan".into(), term: "Byron".into(),
        }]);
        assert!(run("").is_empty());
    }

    #[test]
    fn overlapping_edits_keep_the_likeliest_and_split_words_can_join() {
        let list = terms(&["Scotturb Bus", "Scotturb"]);
        let found = edits("El Scott Turb Bus sale.", &list, |edited| {
            edited.iter().map(|e| if e == "El Scotturb Bus sale." { -1.0 } else { -2.0 }).collect()
        });
        assert_eq!(found.len(), 1);
        assert_eq!((found[0].span.clone(), found[0].term.as_str()), (3..17, "Scotturb Bus"));
    }

    #[test]
    fn terms_already_written_or_unlike_the_text_are_never_scored() {
        let unscored = |text: &str, list: &[&str]| {
            assert!(edits(text, &terms(list), |_| panic!("scored")).is_empty(), "{text}");
        };
        unscored("Sinopec rose.", &["Sinopec", "Zürich", "", "!"]);
        unscored("", &["Sinopec"]);
        unscored("The meeting is over.", &["Kubernetes"]);
        unscored("Gingrich met Trump.", &["Trumps", "Newt Gingrich"]);
    }

    #[test]
    fn offsets_are_bytes_in_non_ascii_text() {
        let text = "Über „Schödinger“ reden wir.";
        let found = edits(text, &terms(&["Schrödinger"]), |edited| vec![0.0; edited.len()]);
        assert_eq!(&text[found[0].span.clone()], "Schödinger");
    }
}
