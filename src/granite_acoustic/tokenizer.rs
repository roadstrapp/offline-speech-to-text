//! Read the Granite TurboCTC SentencePiece BPE metadata. The generic native
//! encoder handles byte-level BPE, so it cannot produce these CTC token IDs.

use std::collections::HashMap;
use std::io::{self, BufReader, Read, Seek, SeekFrom};

pub(super) const MARKER: char = '▁';
pub(super) const MAX_TOKENS: usize = 16;
const MAX_METADATA: u64 = 16 * 1024 * 1024;
const MAX_PIECES: usize = 65_536;
const MAX_MERGES: usize = 65_536;
const MAX_PIECE_BYTES: usize = 512;
const MAX_STRING_BYTES: usize = 4096;

pub(super) struct Tokenizer {
    pieces: Vec<String>,
    blank: usize,
    normal: HashMap<String, usize>,
    merges: HashMap<String, usize>,
}

impl Tokenizer {
    pub(super) fn load(source: impl Read + Seek) -> Option<Self> {
        read_tokenizer(source).ok()
    }

    pub(super) fn pieces(&self) -> &[String] {
        &self.pieces
    }

    pub(super) fn blank(&self) -> usize {
        self.blank
    }

    pub(super) fn encode(&self, text: &str) -> Option<Vec<usize>> {
        let mut symbols = Vec::new();
        for word in text.split_whitespace() {
            symbols.push(MARKER.to_string());
            symbols.extend(word.chars().map(|ch| ch.to_string()));
        }
        // The metadata keys are "left right". Symbols start as individual
        // non-whitespace characters or MARKER and merges only concatenate
        // them, so the separator is unambiguous. Reuse one lookup buffer.
        let mut key = String::new();
        while symbols.len() > 1 {
            let best = symbols
                .windows(2)
                .enumerate()
                .filter_map(|(index, pair)| {
                    key.clear();
                    key.push_str(&pair[0]);
                    key.push(' ');
                    key.push_str(&pair[1]);
                    self.merges.get(&key).map(|&rank| (rank, index))
                })
                .min();
            let Some((_, index)) = best else { break };
            let right = symbols.remove(index + 1);
            symbols[index].push_str(&right);
        }
        if !(1..=MAX_TOKENS).contains(&symbols.len()) {
            return None;
        }
        symbols
            .iter()
            .map(|piece| self.normal.get(piece).copied())
            .collect()
    }
}

fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "unsupported Granite CTC tokenizer metadata",
    )
}

fn read_tokenizer(source: impl Read + Seek) -> io::Result<Tokenizer> {
    let mut reader = BufReader::new(source);
    if u32(&mut reader)? != u32::from_le_bytes(*b"GGUF") || !matches!(u32(&mut reader)?, 2 | 3) {
        return Err(invalid());
    }
    let _tensors = u64(&mut reader)?;
    let count = bounded_count(&mut reader, 65_536)?;
    let mut architecture = None;
    let mut model = None;
    let mut pieces = None;
    let mut types = None;
    let mut merges = None;
    let mut blank = None;
    for _ in 0..count {
        if reader.stream_position()? > MAX_METADATA {
            return Err(invalid());
        }
        let key = string(&mut reader, MAX_STRING_BYTES)?;
        let kind = u32(&mut reader)?;
        match (key.as_str(), kind) {
            ("general.architecture", 8) => {
                architecture = Some(string(&mut reader, MAX_STRING_BYTES)?)
            }
            ("tokenizer.ggml.model", 8) => model = Some(string(&mut reader, MAX_STRING_BYTES)?),
            ("tokenizer.ggml.tokens", 9) => pieces = Some(string_array(&mut reader, MAX_PIECES)?),
            ("tokenizer.ggml.merges", 9) => merges = Some(string_array(&mut reader, MAX_MERGES)?),
            ("tokenizer.ggml.token_type", 9) => {
                if !matches!(u32(&mut reader)?, 4 | 5) {
                    return Err(invalid());
                }
                let size = bounded_count(&mut reader, MAX_PIECES)?;
                types = Some(
                    (0..size)
                        .map(|_| u32(&mut reader))
                        .collect::<io::Result<Vec<_>>>()?,
                );
            }
            ("stt.granite5_ctc.blank_id", 4 | 5) => blank = Some(u32(&mut reader)? as usize),
            _ => skip_value(&mut reader, kind)?,
        }
    }
    if architecture.as_deref() != Some("granite_speech5_ctc") || model.as_deref() != Some("bpe") {
        return Err(invalid());
    }
    let (pieces, types, ranks, blank) = match (pieces, types, merges, blank) {
        (Some(p), Some(t), Some(m), Some(b))
            if p.len() == t.len() && b < p.len() && !m.is_empty() =>
        {
            (p, t, m, b)
        }
        _ => return Err(invalid()),
    };
    let mut normal = HashMap::with_capacity(pieces.len());
    for (index, (piece, kind)) in pieces.iter().zip(types).enumerate() {
        if index != blank && kind == 1 && !piece.starts_with("<|") {
            normal.insert(piece.clone(), index);
        }
    }
    let merges = merge_ranks(ranks)?;
    Ok(Tokenizer {
        pieces,
        blank,
        normal,
        merges,
    })
}

fn merge_ranks(ranks: Vec<String>) -> io::Result<HashMap<String, usize>> {
    // Move the existing GGUF strings into one index. Repeated pairs keep
    // the last rank, matching the original nested lookup.
    let mut merges = HashMap::with_capacity(ranks.len());
    for (rank, pair) in ranks.into_iter().enumerate() {
        if !pair.contains(' ') {
            return Err(invalid());
        }
        merges.insert(pair, rank);
    }
    Ok(merges)
}

#[test]
fn metadata_pair_keys_preserve_merge_order_duplicates_and_word_boundaries() {
    assert!(merge_ranks(vec!["malformed".into()]).is_err());
    let pairs = ["▁ a", "a b", "▁ a", "▁ é", "a a"];
    let tokenizer = Tokenizer {
        pieces: Vec::new(),
        blank: 0,
        normal: ["▁", "ab", "▁a", "b", "▁é", "aa", "a"]
            .into_iter()
            .enumerate()
            .map(|(i, piece)| (piece.to_string(), i + 1))
            .collect(),
        merges: merge_ranks(pairs.map(str::to_owned).into()).unwrap(),
    };
    // "▁ a" uses the last occurrence, so "a b" merges first.
    assert_eq!(tokenizer.encode("ab"), Some(vec![1, 2]));
    assert_eq!(tokenizer.encode("é\té ab"), Some(vec![5, 5, 1, 2]));
    assert_eq!(tokenizer.encode("aaa"), Some(vec![3, 6]));
    assert_eq!(tokenizer.encode("unknown"), None);
}

fn string_array(r: &mut impl Read, max: usize) -> io::Result<Vec<String>> {
    if u32(r)? != 8 {
        return Err(invalid());
    }
    let len = bounded_count(r, max)?;
    let mut size = 0usize;
    (0..len)
        .map(|_| {
            let value = string(r, MAX_PIECE_BYTES)?;
            size += value.len();
            if size > MAX_METADATA as usize {
                return Err(invalid());
            }
            Ok(value)
        })
        .collect()
}

fn bounded_count(r: &mut impl Read, max: usize) -> io::Result<usize> {
    let count = u64(r)?;
    if count > max as u64 {
        return Err(invalid());
    }
    Ok(count as usize)
}

fn string(r: &mut impl Read, max: usize) -> io::Result<String> {
    let len = bounded_count(r, max)?;
    let mut bytes = vec![0; len];
    r.read_exact(&mut bytes)?;
    String::from_utf8(bytes).map_err(|_| invalid())
}

fn u32(r: &mut impl Read) -> io::Result<u32> {
    let mut bytes = [0; 4];
    r.read_exact(&mut bytes)?;
    Ok(u32::from_le_bytes(bytes))
}

fn u64(r: &mut impl Read) -> io::Result<u64> {
    let mut bytes = [0; 8];
    r.read_exact(&mut bytes)?;
    Ok(u64::from_le_bytes(bytes))
}

fn size(kind: u32) -> Option<u64> {
    match kind {
        0 | 1 | 7 => Some(1),
        2 | 3 => Some(2),
        4..=6 => Some(4),
        10..=12 => Some(8),
        _ => None,
    }
}

fn skip_value(r: &mut (impl Read + Seek), kind: u32) -> io::Result<()> {
    fn seek(r: &mut impl Seek, n: u64) -> io::Result<()> {
        let offset = r.stream_position()?.checked_add(n).ok_or_else(invalid)?;
        if offset > MAX_METADATA {
            return Err(invalid());
        }
        r.seek(SeekFrom::Start(offset))?;
        Ok(())
    }
    match kind {
        8 => {
            let len = u64(r)?;
            seek(r, len)
        }
        9 => {
            let item = u32(r)?;
            let count = u64(r)?;
            if item == 8 {
                if count > 131_072 {
                    return Err(invalid());
                }
                for _ in 0..count {
                    let len = u64(r)?;
                    seek(r, len)?;
                }
                Ok(())
            } else {
                let bytes = size(item)
                    .and_then(|n| n.checked_mul(count))
                    .ok_or_else(invalid)?;
                seek(r, bytes)
            }
        }
        _ => seek(r, size(kind).ok_or_else(invalid)?),
    }
}
