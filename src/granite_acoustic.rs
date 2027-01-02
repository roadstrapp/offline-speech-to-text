//! Preferred-word substitutions proposed by a single Granite TurboCTC pass.
//! The native transcript always remains the source for stitching and exact rules.

use std::ops::Range;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Edit {
    pub(crate) span: Range<usize>,
    pub(crate) heard: String,
    pub(crate) term: String,
}

/// Move proposals from the current raw window into the part retained by the
/// stock stitcher. An altered first letter can leave a shorter exact suffix.
pub(crate) fn retained_edits<'a>(
    next: &'a str,
    kept: &str,
    output_start: usize,
    edits: Vec<Edit>,
) -> impl Iterator<Item = Edit> + 'a {
    let common = if edits.is_empty() {
        0
    } else {
        next.bytes()
            .rev()
            .zip(kept.bytes().rev())
            .take_while(|(a, b)| a == b)
            .count()
    };
    let input_edge = next.len() - common;
    let output_edge = output_start + kept.len() - common;
    edits.into_iter().filter_map(move |mut edit| {
        if edit.span.start < input_edge || next.get(edit.span.clone()).is_none() {
            return None;
        }
        edit.span =
            edit.span.start - input_edge + output_edge..edit.span.end - input_edge + output_edge;
        Some(edit)
    })
}

#[cfg(any(feature = "granite-ctc-emissions", test))]
#[path = "granite_acoustic/tokenizer.rs"]
mod tokenizer;

#[cfg(any(feature = "granite-ctc-emissions", test))]
mod scoring {
    use super::{
        tokenizer::{Tokenizer, MARKER, MAX_TOKENS},
        Edit,
    };
    use std::collections::HashMap;
    use std::ops::Range;

    const MAX_WORDS: usize = 5;
    const MAX_FRAMES: usize = 64;
    const CONTEXT_FRAMES: usize = 2;
    const MIN_SCORE_PER_TOKEN: f64 = -2.0;
    const MIN_TOKEN_GAP: f64 = -6.0;
    const MIN_BLANK_MARGIN: f64 = 3.0;

    struct Emission {
        id: usize,
        start: usize,
        end: usize,
    }

    struct Term<'a> {
        text: &'a str,
        words: Vec<String>,
        compound: Option<(String, String)>,
    }

    impl<'a> Term<'a> {
        fn new(text: &'a str) -> Option<Self> {
            // Audio alone cannot distinguish the intended spelling of a name.
            // Only rescore phrases and compounds with a second written part.
            if !text.chars().all(|c| c.is_alphabetic() || c == ' ') {
                return None;
            }
            let words: Vec<_> = text.split_whitespace().map(str::to_lowercase).collect();
            if !(1..=MAX_WORDS).contains(&words.len()) {
                return None;
            }
            let compound = if words.len() == 1 {
                let (index, _) = text.char_indices().skip(1).find(|&(i, ch)| {
                    ch.is_uppercase() && text[..i].ends_with(char::is_lowercase)
                })?;
                let (left, right) = text.split_at(index);
                Some((left.to_lowercase(), right.to_lowercase()))
            } else {
                None
            };
            Some(Self {
                text,
                words,
                compound,
            })
        }

        // Every accepted compound contains one complete component. Both
        // exact and stuttered phrases contain the complete final word.
        // Look in all lexical bytes joined together so word splits are
        // harmless. A false positive only runs the normal scorer.
        fn possible_in(&self, joined: &str) -> bool {
            if let Some((left, right)) = &self.compound {
                return [left, right]
                    .into_iter()
                    .any(|part| part.chars().count() >= 3 && joined.contains(part));
            }
            self.words.last().is_some_and(|last| joined.contains(last))
        }

        fn anchored(&self, heard: &[String], joined: &str) -> bool {
            if let Some((left, right)) = &self.compound {
                // Require a whole component and evidence on the other side.
                // Never expand a bare component into the complete product.
                let matches_left = left.chars().count() >= 3
                    && joined.strip_prefix(left).is_some_and(|tail| {
                        tail.chars().next() == right.chars().next()
                            || tail.chars().next_back() == right.chars().next_back()
                    });
                let matches_right = right.chars().count() >= 3
                    && joined
                        .strip_suffix(right)
                        .is_some_and(|head| head.chars().next() == left.chars().next());
                return matches_left || matches_right;
            }
            if self.words.iter().flat_map(|w| w.chars()).eq(joined.chars()) {
                return true;
            }
            // A repeated, truncated first word followed by the exact rest
            // of a phrase can be one stuttered name. A shared surname alone
            // is insufficient to replace a different given name.
            heard.len() == self.words.len() + 1
                && heard[0] == heard[1]
                && heard[0].chars().count() >= 3
                && self.words[0].starts_with(&heard[0])
                && heard[2..] == self.words[1..]
        }
    }

    #[test]
    fn rescoring_requires_more_than_a_similar_sounding_name() {
        let eligible = |heard: &str, term: &str| {
            let heard: Vec<_> = heard.split_whitespace().map(str::to_lowercase).collect();
            Term::new(term).is_some_and(|term| term.anchored(&heard, &heard.concat()))
        };
        assert!(!eligible("Clara", "Klara"));
        assert!(!eligible("Dan", "Dylan"));
        assert!(!eligible("Marie Hall", "Maria Hall"));
        assert!(!eligible("Park", "GreenPark"));
        assert!(!eligible("Green", "GreenPark"));
        assert!(!eligible("Green Bay", "GreenPark"));
        assert!(!eligible("is", "iSeries"));
        assert!(!eligible("Card five", "Card6"));
        assert!(eligible("River bank", "RiverBank"));
        assert!(eligible("Green Par", "GreenPark"));
        assert!(eligible("Ann Abel Lee", "Annabel Lee"));
        assert!(eligible("Alex Alex Chan", "Alexander Chan"));
    }

    #[test]
    fn prefilter_keeps_splits_repetitions_and_either_compound_anchor() {
        for (text, term) in [
            ("Han Jin Man", "Han Jinman"),
            ("lou Lou vuitton", "Louis Vuitton"),
            ("Spliceet", "SpliceKit"),
            ("Slice Kit", "SpliceKit"),
            ("Grün Par", "GrünPark"),
            ("Éva Mar tin", "Éva Martin"),
        ] {
            let terms = [term.to_owned()];
            let prepared = prepare(text, &terms).expect(text);
            let lexical = &prepared.lexical;
            assert!(
                prepared.terms[0].anchored(lexical, &lexical.concat()),
                "{text}"
            );
        }
        let mut terms = vec!["Single".to_owned(); 128];
        terms.push("SpliceKit".into());
        assert!(prepare("Spliceet", &terms).is_none());
        terms[127] = "SpliceKit".into();
        assert!(prepare("Spliceet", &terms).is_some());
        assert!(prepare("An ordinary unrelated sentence.", &terms).is_none());
    }

    struct Prepared<'a> {
        terms: Vec<Term<'a>>,
        words: Vec<Range<usize>>,
        lexical: Vec<String>,
    }

    /// Skip the second scan of the frame-by-vocabulary matrix when the
    /// transcript lacks any anchor for a preferred term.
    fn prepare<'a>(baseline: &str, terms: &'a [String]) -> Option<Prepared<'a>> {
        let mut terms: Vec<_> = terms
            .iter()
            .take(128)
            .filter_map(|text| Term::new(text))
            .collect();
        if terms.is_empty() {
            return None;
        }
        let words = words(baseline);
        let lexical: Vec<_> = words
            .iter()
            .map(|word| baseline[word.clone()].to_lowercase())
            .collect();
        let joined = lexical.concat();
        terms.retain(|term| term.possible_in(&joined));
        (!terms.is_empty()).then_some(Prepared {
            terms,
            words,
            lexical,
        })
    }

    pub(super) fn proposals(
        logits: &[f32],
        vocab: usize,
        baseline: &str,
        tokenizer: &Tokenizer,
        terms: &[String],
    ) -> Vec<Edit> {
        let blank = tokenizer.blank();
        if vocab != tokenizer.pieces().len() || logits.is_empty() || logits.len() % vocab != 0 {
            return Vec::new();
        }
        let Some(prepared) = prepare(baseline, terms) else {
            return Vec::new();
        };
        let (labels, maxima) = greedy(logits, vocab, blank);
        let Some(owners) = exact_owners(&labels, tokenizer, baseline) else {
            return Vec::new();
        };
        let Prepared {
            terms,
            words,
            lexical,
        } = prepared;
        let mut encodings = HashMap::<(usize, &str), Vec<Vec<usize>>>::new();
        let mut candidates = Vec::new();
        for (i, start_word) in words.iter().enumerate() {
            let start = start_word.start;
            if start != 0 && baseline.as_bytes()[start - 1] != b' ' {
                continue;
            }
            let owner = owners[start];
            if owners[..start].iter().any(|&left| left == owner) {
                continue;
            }
            for j in i..words.len().min(i + MAX_WORDS) {
                if j > i
                    && !baseline[words[j - 1].end..words[j].start]
                        .chars()
                        .all(char::is_whitespace)
                {
                    break;
                }
                let end = words[j].end;
                let last = owners[end - 1];
                let suffix_end = end + owners[end..].iter().take_while(|&&id| id == last).count();
                let suffix = &baseline[end..suffix_end];
                if suffix
                    .chars()
                    .any(|ch| ch.is_alphanumeric() || ch.is_whitespace())
                {
                    continue;
                }
                let left = labels[owner]
                    .start
                    .saturating_sub(CONTEXT_FRAMES)
                    .max(owner.checked_sub(1).map_or(0, |p| labels[p].end));
                let right = (labels[last].end + CONTEXT_FRAMES).min(
                    labels
                        .get(last + 1)
                        .map_or(maxima.len(), |label| label.start),
                );
                if right - left > MAX_FRAMES {
                    continue;
                }
                let frames = left..right;
                let blank_score: f64 = frames
                    .clone()
                    .map(|t| f64::from(logits[t * vocab + blank]) - maxima[t])
                    .sum();
                if blank_score > -MIN_BLANK_MARGIN {
                    continue;
                }
                // The raw labels are greedy on these exact frames. Their score
                // relative to the per-frame maxima is exactly zero.
                let window = Window {
                    logits,
                    vocab,
                    blank,
                    maxima: &maxima,
                    frames,
                };
                let joined = lexical[i..=j].concat();
                if !joined.chars().all(char::is_alphabetic) {
                    break;
                }
                let mut possible_gaps = HashMap::new();
                for (term_index, term) in terms.iter().enumerate() {
                    let count = term.words.len();
                    if count.abs_diff(j + 1 - i) > 1
                        || lexical[i..=j].windows(count).any(|run| run == term.words)
                        || !term.anchored(&lexical[i..=j], &joined)
                    {
                        continue;
                    }
                    let variants = encodings.entry((term_index, suffix)).or_insert_with(|| {
                        let mut encodings = Vec::new();
                        for form in [term.text, &term.text.to_lowercase(), &title_case(term.text)] {
                            if let Some(ids) = tokenizer.encode(&format!("{form}{suffix}")) {
                                if !encodings.contains(&ids) {
                                    encodings.push(ids);
                                }
                            }
                        }
                        encodings
                    });
                    for ids in variants.iter() {
                        if ids.iter().any(|&id| {
                            *possible_gaps
                                .entry(id)
                                .or_insert_with(|| window.best_token_gap(id))
                                < MIN_TOKEN_GAP
                        }) {
                            continue;
                        }
                        let limit = (MIN_SCORE_PER_TOKEN * ids.len() as f64)
                            .max(blank_score + MIN_BLANK_MARGIN);
                        let outcome = window.align(ids, limit);
                        let per_token = outcome.score / ids.len() as f64;
                        if per_token >= MIN_SCORE_PER_TOKEN
                            && outcome.worst_gap() >= MIN_TOKEN_GAP
                            && outcome.score - blank_score >= MIN_BLANK_MARGIN
                        {
                            candidates.push((
                                per_token,
                                outcome.worst_gap(),
                                term_index,
                                start..end,
                            ));
                        }
                    }
                }
            }
        }
        candidates.sort_by(|a, b| b.0.total_cmp(&a.0).then_with(|| b.1.total_cmp(&a.1)));
        let mut accepted: Vec<Edit> = Vec::new();
        for (_, _, term, span) in candidates {
            if accepted
                .iter()
                .any(|edit| edit.span.start < span.end && span.start < edit.span.end)
            {
                continue;
            }
            let heard = baseline[span.clone()].to_owned();
            let term = terms[term].text.to_owned();
            accepted.push(Edit { span, heard, term });
        }
        accepted
    }

    /// Test blocks with independent comparisons so the compiler can use
    /// SIMD. Only blocks that beat the running maximum need a sequential
    /// search. Strict comparison preserves the first tied ID and the
    /// original behavior for signed zero and NaNs, including a NaN at ID 0.
    fn row_peak(row: &[f32]) -> (usize, f32) {
        const WIDTH: usize = 32;
        let mut peak = row[0];
        let mut id = 0;
        for (block, values) in row.chunks(WIDTH).enumerate() {
            if values.len() == WIDTH && !values.iter().fold(false, |any, &v| any | (v > peak)) {
                continue;
            }
            for (index, &value) in values.iter().enumerate() {
                if value > peak {
                    peak = value;
                    id = block * WIDTH + index;
                }
            }
        }
        (id, peak)
    }

    #[test]
    fn block_peaks_match_sequential_ids_and_bits() {
        let compare = |row: &[f32]| {
            let mut first = 0;
            for i in 1..row.len() {
                if row[i] > row[first] {
                    first = i;
                }
            }
            let (id, value) = row_peak(row);
            assert_eq!((id, value.to_bits()), (first, row[first].to_bits()));
        };
        let mut seed = 41_u32;
        for len in [1, 2, 31, 32, 33, 63, 64, 65, 1024, 16384] {
            let mut row = vec![-0.0; len];
            row[len - 1] = 0.0;
            compare(&row);
            for _ in 0..8 {
                for value in &mut row {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    *value = f32::from_bits(seed);
                }
                compare(&row);
            }
            row.fill(f32::NEG_INFINITY);
            row[len / 2] = f32::INFINITY;
            row[len - 1] = f32::INFINITY;
            compare(&row);
            row[0] = f32::NAN;
            compare(&row);
        }
    }

    fn greedy(logits: &[f32], vocab: usize, blank: usize) -> (Vec<Emission>, Vec<f64>) {
        let mut labels: Vec<Emission> = Vec::new();
        let mut maxima = Vec::with_capacity(logits.len() / vocab);
        let mut previous = blank;
        for (time, row) in logits.chunks_exact(vocab).enumerate() {
            let (id, peak) = row_peak(row);
            maxima.push(f64::from(peak));
            if id != blank {
                if id == previous {
                    if let Some(label) = labels.last_mut() {
                        label.end = time + 1;
                    }
                } else {
                    labels.push(Emission {
                        id,
                        start: time,
                        end: time + 1,
                    });
                }
            }
            previous = id;
        }
        (labels, maxima)
    }

    fn exact_owners(
        labels: &[Emission],
        tokenizer: &Tokenizer,
        baseline: &str,
    ) -> Option<Vec<usize>> {
        let mut text = String::new();
        let mut owners = Vec::new();
        let mut space = false;
        for (index, label) in labels.iter().enumerate() {
            let piece = &tokenizer.pieces()[label.id];
            if piece.starts_with("<0x") || piece.contains("<|") {
                return None;
            }
            for ch in piece.chars() {
                if matches!(ch, MARKER | ' ' | '\n' | '\t' | '\r') {
                    space = !text.is_empty();
                } else {
                    if space {
                        text.push(' ');
                        owners.push(usize::MAX);
                        space = false;
                    }
                    text.push(ch);
                    owners.resize(text.len(), index);
                }
            }
        }
        (text == baseline).then_some(owners)
    }

    fn words(text: &str) -> Vec<Range<usize>> {
        let mut words = Vec::new();
        let mut chars = text.char_indices().peekable();
        while let Some((start, ch)) = chars.next() {
            if !ch.is_alphanumeric() {
                continue;
            }
            let mut end = start + ch.len_utf8();
            while let Some(&(i, next)) = chars.peek() {
                if next.is_alphanumeric() {
                    chars.next();
                    end = i + next.len_utf8();
                } else if matches!(next, '’' | '\'' | '_' | '-') {
                    chars.next();
                    if !chars
                        .peek()
                        .is_some_and(|&(_, following)| following.is_alphanumeric())
                    {
                        break;
                    }
                } else {
                    break;
                }
            }
            words.push(start..end);
        }
        words
    }

    fn title_case(text: &str) -> String {
        let mut title = String::new();
        let mut previous_cased = false;
        for ch in text.chars() {
            if previous_cased {
                title.extend(ch.to_lowercase());
            } else {
                title.extend(ch.to_uppercase());
            }
            previous_cased = ch.is_lowercase() || ch.is_uppercase();
        }
        title
    }

    #[derive(Copy, Clone)]
    struct State {
        score: f64,
        completed: f64,
        active: f64,
    }

    impl State {
        const UNREACHABLE: Self = Self {
            score: f64::NEG_INFINITY,
            completed: f64::NEG_INFINITY,
            active: f64::NEG_INFINITY,
        };

        fn worst_gap(self) -> f64 {
            self.completed.min(self.active)
        }

        fn advance(self) -> Self {
            Self {
                completed: self.worst_gap(),
                active: f64::NEG_INFINITY,
                ..self
            }
        }
    }

    struct Window<'a> {
        logits: &'a [f32],
        vocab: usize,
        blank: usize,
        maxima: &'a [f64],
        frames: Range<usize>,
    }

    impl Window<'_> {
        fn best_token_gap(&self, token: usize) -> f64 {
            self.frames
                .clone()
                .map(|time| f64::from(self.logits[time * self.vocab + token]) - self.maxima[time])
                .fold(f64::NEG_INFINITY, f64::max)
        }

        /// Viterbi over blank-expanded CTC states. Mandatory repeated labels
        /// may never skip their intervening blank. Later frames can only make
        /// a score worse than its current value relative to their maxima.
        fn align(&self, tokens: &[usize], limit: f64) -> State {
            if self.frames.len() < tokens.len() {
                return State::UNREACHABLE;
            }
            let size = tokens.len() * 2 + 1;
            let mut previous = [State::UNREACHABLE; MAX_TOKENS * 2 + 1];
            let mut current = previous;
            previous[0] = State {
                score: 0.0,
                completed: f64::INFINITY,
                active: f64::INFINITY,
            };
            for (elapsed, t) in self.frames.clone().enumerate() {
                let row = &self.logits[t * self.vocab..(t + 1) * self.vocab];
                let count = size.min(elapsed * 2 + 2);
                let mut best = f64::NEG_INFINITY;
                for state in 0..count {
                    let is_blank = state % 2 == 0;
                    let token = if is_blank {
                        self.blank
                    } else {
                        tokens[state / 2]
                    };
                    let mut path = previous[state];
                    if state > 0 && previous[state - 1].score > path.score {
                        path = previous[state - 1].advance();
                    }
                    if state > 2
                        && !is_blank
                        && token != tokens[state / 2 - 1]
                        && previous[state - 2].score > path.score
                    {
                        path = previous[state - 2].advance();
                    }
                    let emission = f64::from(row[token]) - self.maxima[t];
                    path.score += emission;
                    path.active = if is_blank {
                        f64::INFINITY
                    } else {
                        path.active.max(emission)
                    };
                    current[state] = path;
                    best = best.max(path.score);
                }
                if best < limit {
                    return State::UNREACHABLE;
                }
                std::mem::swap(&mut previous, &mut current);
            }
            let blank = previous[size - 1];
            let token = previous[size - 2];
            if token.score > blank.score {
                token
            } else {
                blank
            }
        }
    }

    #[cfg(test)]
    #[test]
    fn constrained_alignment_matches_exhaustive_ctc_paths() {
        let rows = [
            0.0, 2.0, -2.0, 2.0, -4.0, 0.0, 0.0, 3.0, 1.0, 1.0, -2.0, 0.0,
        ];
        let maxima = [2.0, 2.0, 3.0, 1.0];
        let window = Window {
            logits: &rows,
            vocab: 3,
            blank: 0,
            maxima: &maxima,
            frames: 0..4,
        };
        for expected in [vec![1], vec![1, 1], vec![1, 2], vec![2, 1, 2]] {
            let mut best = f64::NEG_INFINITY;
            for mut encoded in 0..81 {
                let mut path = Vec::new();
                let mut score = 0.0;
                let mut previous = 0;
                for (t, &high) in maxima.iter().enumerate() {
                    let token = encoded % 3;
                    encoded /= 3;
                    score += f64::from(rows[t * 3 + token]) - high;
                    if token != 0 && token != previous {
                        path.push(token);
                    }
                    previous = token;
                }
                if path == expected {
                    best = best.max(score);
                }
            }
            assert_eq!(window.align(&expected, f64::NEG_INFINITY).score, best);
            assert_eq!(window.align(&expected, best).score, best);
            assert_eq!(window.align(&expected, best + 0.5).score.max(best), best);
        }
    }
}

#[derive(Default)]
pub(crate) struct Spotter {
    #[cfg(feature = "granite-ctc-emissions")]
    tokenizer: std::cell::OnceCell<Option<tokenizer::Tokenizer>>,
    #[cfg(feature = "granite-ctc-emissions")]
    source: std::cell::RefCell<Option<ModelFile>>,
}

pub(crate) struct ModelFile {
    #[cfg(feature = "granite-ctc-emissions")]
    file: std::fs::File,
    pub(crate) identity: Identity,
}

#[derive(Clone, PartialEq, Eq)]
pub(crate) struct Identity {
    device: u64,
    inode: u64,
    len: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}

impl Identity {
    pub(crate) fn matches(&self, path: &std::path::Path) -> bool {
        std::fs::metadata(path).is_ok_and(|info| Self::new(info) == *self)
    }

    pub(crate) fn request_key(&self) -> String {
        format!("{}:{}:{}:{}:{}:{}:{}", self.device, self.inode, self.len,
            self.modified.0, self.modified.1, self.changed.0, self.changed.1)
    }

    pub(crate) fn new(info: std::fs::Metadata) -> Self {
        use std::os::unix::fs::MetadataExt;
        Self {
            device: info.dev(),
            inode: info.ino(),
            len: info.len(),
            modified: (info.mtime(), info.mtime_nsec()),
            changed: (info.ctime(), info.ctime_nsec()),
        }
    }
}

impl ModelFile {
    pub(crate) fn snapshot(path: &std::path::Path) -> Option<Self> {
        let file = std::fs::File::open(path).ok()?;
        let metadata = file.metadata().ok()?;
        if !metadata.is_file() {
            return None;
        }
        Some(Self {
            #[cfg(feature = "granite-ctc-emissions")]
            file,
            identity: Identity::new(metadata),
        })
    }

    #[cfg(feature = "granite-ctc-emissions")]
    fn load_tokenizer(self) -> Option<tokenizer::Tokenizer> {
        if Identity::new(self.file.metadata().ok()?) != self.identity {
            return None;
        }
        let tokenizer = tokenizer::Tokenizer::load(&self.file)?;
        (Identity::new(self.file.metadata().ok()?) == self.identity).then_some(tokenizer)
    }
}

#[derive(Default)]
pub(crate) struct Observed {
    text: String,
    edits: Vec<Edit>,
}

impl Observed {
    #[cfg(feature = "granite-ctc-emissions")]
    pub(crate) fn new(text: String, edits: Vec<Edit>) -> Self {
        Self { text, edits }
    }

    pub(crate) fn for_text(self, baseline: &str) -> Vec<Edit> {
        if self.text == baseline {
            self.edits
        } else {
            Vec::new()
        }
    }
}

impl Spotter {
    pub(crate) fn bound_to_model(source: Option<ModelFile>, path: &std::path::Path) -> Self {
        #[cfg(feature = "granite-ctc-emissions")]
        {
            let source = source.filter(|source| source.identity.matches(path));
            Self {
                source: std::cell::RefCell::new(source),
                ..Default::default()
            }
        }
        #[cfg(not(feature = "granite-ctc-emissions"))]
        {
            let _ = (source, path);
            Self::default()
        }
    }

    /// Register only around the single synchronous native run. The ordinary
    /// compile has no reference to the private symbol; the opt-in compile uses
    /// the ABI-v1 symbol, so an incorrectly linked build fails to link.
    pub(crate) fn run<T>(&self, terms: &[String], decode: impl FnOnce() -> T) -> (T, Observed) {
        #[cfg(feature = "granite-ctc-emissions")]
        if !terms.is_empty() {
            if let Some(tokenizer) = self.tokenizer.get_or_init(|| {
                self.source
                    .borrow_mut()
                    .take()
                    .and_then(ModelFile::load_tokenizer)
            }) {
                return native::observe(decode, tokenizer, terms);
            }
        }
        let _ = terms;
        (decode(), Observed::default())
    }
}

#[cfg(feature = "granite-ctc-emissions")]
mod native {
    use super::{scoring, tokenizer::Tokenizer, Observed};
    use std::ffi::{c_char, c_void};
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use std::{ptr, slice, str};

    const MAX_FRAMES: usize = 2048;
    const MAX_TEXT_BYTES: usize = 64 * 1024;
    type Callback =
        unsafe extern "C" fn(*mut c_void, *const f32, i32, i32, i32, *const c_char, usize);

    extern "C" {
        fn ostt_granite5_ctc_observe_v1(callback: Option<Callback>, data: *mut c_void) -> i32;
    }

    struct Capture<'a> {
        tokenizer: &'a Tokenizer,
        terms: &'a [String],
        observed: Observed,
    }

    struct Registration;

    impl Drop for Registration {
        fn drop(&mut self) {
            // SAFETY: clear on the same thread that installed the callback.
            unsafe {
                ostt_granite5_ctc_observe_v1(None, ptr::null_mut());
            }
        }
    }

    pub(super) fn observe<T>(
        decode: impl FnOnce() -> T,
        tokenizer: &Tokenizer,
        terms: &[String],
    ) -> (T, Observed) {
        let mut capture = Capture {
            tokenizer,
            terms,
            observed: Observed::default(),
        };
        // SAFETY: the C++ runtime invokes the observer synchronously on this
        // thread. Capture stays live, and Registration clears it before return
        // or unwinding. The callback never invokes the speech runtime.
        let installed = unsafe {
            ostt_granite5_ctc_observe_v1(
                Some(emit),
                (&mut capture as *mut Capture<'_>).cast::<c_void>(),
            )
        } != 0;
        let registration = installed.then(|| Registration);
        let result = decode();
        drop(registration);
        (result, capture.observed)
    }

    unsafe extern "C" fn emit(
        data: *mut c_void,
        logits: *const f32,
        frames: i32,
        vocab: i32,
        blank: i32,
        text: *const c_char,
        text_bytes: usize,
    ) {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: `observe` installed a live Capture for this callback.
            let capture = unsafe { &mut *data.cast::<Capture<'_>>() };
            if frames <= 0
                || frames as usize > MAX_FRAMES
                || vocab <= 0
                || blank < 0
                || vocab as usize != capture.tokenizer.pieces().len()
                || blank as usize != capture.tokenizer.blank()
                || logits.is_null()
                || text.is_null()
                || text_bytes > MAX_TEXT_BYTES
            {
                return;
            }
            // SAFETY: the pinned observer borrows exactly these model-produced
            // F32 and byte slices until this callback returns.
            let logits = unsafe { slice::from_raw_parts(logits, frames as usize * vocab as usize) };
            let bytes = unsafe { slice::from_raw_parts(text.cast::<u8>(), text_bytes) };
            let Ok(text) = str::from_utf8(bytes) else {
                return;
            };
            let edits = scoring::proposals(
                logits,
                vocab as usize,
                text,
                capture.tokenizer,
                capture.terms,
            );
            if !edits.is_empty() {
                capture.observed = Observed {
                    text: text.to_owned(),
                    edits,
                };
            }
        }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stitch_keeps_only_proposals_in_exact_retained_suffix() {
        let next = "Again with Sanpec and Lou Lou vuitton.";
        let lost = Edit {
            span: 0..5,
            heard: "Again".into(),
            term: "Alternate".into(),
        };
        let start = next.find("Sanpec").unwrap();
        let valid = Edit {
            span: start..start + 6,
            heard: "Sanpec".into(),
            term: "Sinopec".into(),
        };
        let result: Vec<_> = retained_edits(
            next,
            "with Sanpec and Lou Lou vuitton.",
            20,
            vec![lost, valid],
        )
        .collect();
        assert_eq!(
            result,
            [Edit {
                span: 25..31,
                heard: "Sanpec".into(),
                term: "Sinopec".into()
            }]
        );
    }
}
