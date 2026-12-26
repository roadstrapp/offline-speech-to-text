# Local cleanup tagger experiment

This standalone Rust crate is a narrow port of Hex's schema-3 ONNX runtime
from [anomalyco/hex](https://github.com/anomalyco/hex/tree/5025c6806f96b4946c20f49b221fd98f2d049853/src/dictation/cleanup),
commit `5025c6806f96b4946c20f49b221fd98f2d049853`. Adapted source is
MIT-licensed; see `LICENSE-HEX` for the original copyright and permission notice.
The `v2` module name keeps the upstream source layout; no schema-2 inference
is included.

The imported schema-3 CRF, safety, case/punctuation renderer, tokenization,
window stitching, closed-grammar inverse text normalization (ITN), clock
normalization and ONNX projection folding use the upstream logic.
Differences: ONNX on all targets (not CoreML); no upstream desktop lifecycle,
downloader, schema-2 compatibility, vocabulary compound joins, email alignment
or developer-token postprocessing. This crate does not claim complete parity
with Hex's end-to-end dictation pipeline. The source of protected terms is the
caller. The upstream safety kernel allows exact repeated prefixes and
structurally paired corrections to remove even normally protected atoms, so
its outputs are candidates, not assured meaning-preserving corrections.

Use the published `HexCleanupTagger-3-onnx.zip` from the
[`model-cleanup-tagger-3` release](https://github.com/anomalyco/hex/releases/tag/model-cleanup-tagger-3).
The expected archive size is 26,975,342 bytes, SHA-256
`e8e468e3e36b45a0c62f6aab136a49ecb0de451e43690f02bffe5303140c42ce`.
Verify it externally and extract it: the folder passed to `Tagger::load`
must contain `runtime.json`, `tokenizer.json`, and
`cleanup_tagger_v3.int8.onnx`. Weights are not vendored and model provenance
and redistribution rights must be considered separately from runtime code.
The loader does not download or verify archive digests. It validates runtime
metadata, model inputs/outputs and projection folding and performs warm-up.

## Host evaluation

```sh
cargo test --release --locked
HEX_CLEANUP_MODEL_DIR=/path/to/cleanup-v3 \
  cargo test --release --locked --test real_export -- --ignored --nocapture
printf '%s\n' '{"id":"example","text":"We can, uh, ship today.","asr":"qwen3"}' |
  cargo run --release --locked -- /path/to/cleanup-v3
```

The NDJSON CLI keeps the original input, renders a candidate and reports the
post-safety structural state IDs per non-blank line, counts of restored atoms
and per-case latency. Model load latency is printed separately on stderr. The
CLI does not impose a deadline so measurements also expose slow cases. An
inference error returns the exact original transcript with an error field.

The library accepts a caller-provided deadline, checked before and after
ONNX windows and after decoding. It is cooperative, not cancellation of a
running ONNX inference. Any failure fails the whole request, never a partial
transcript; callers should preserve raw text and surface the error status.
