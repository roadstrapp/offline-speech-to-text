# Cleanup preview screening corpus

This is a **local preview qualification**, not a release gate for automatic
dictation rewriting. It exercises real schema-3 inference independently of ASR.

- 300 distinct unchanged synthetic controls (30 sentence forms × 10 contexts).
  They are correlated templates, not 300 independent user utterances.
- 65 deliberately hand-authored examples, including cases where no edit is
  desirable and lexical substitutions the tagger is not designed to solve.
  Reference strings are the intended result, not a model's output.
- 30 previously observed ASR results: 27 synthetic eSpeak PCM transcriptions
  from the December 2 pause-punctuation experiment, and 3 result rows from one
  LibriSpeech human-read sentence. Prior source filenames/fixture IDs, model,
  original spoken reference and known language metadata are preserved.
  Repeated identical hypothesis/reference pairs within each source JSONL are
  deduplicated, and incomplete windows with no reference are omitted.
  Filler references have the spoken `um` removed manually; lexical mishearings
  keep the intended spoken words as truth. This is observed ASR output, not a
  representative corpus of live dictation.

The corpus uses explicit English for the proposed tagger even for older ASR
files with unknown detected language; mixed-language cases are stress tests,
not evidence that the user-facing language gate is supported. Granite uses
the conservative qwen3 policy; Parakeet uses its own policy. Dictionary tests
pass already-correct protected terms into the CLI, which the Android preview
API does not currently do. Keep those limitations when interpreting results.

## Host commands

From repository root, use disposable scratch for generated NDJSON/results
(the model bundle and CLI must already be available):

```bash
export PYTHONDONTWRITEBYTECODE=1
python3 tests/cleanup_preview/cases.py > "$SCRATCH/corpus.ndjson"
python3 tests/cleanup_preview/score.py "$SCRATCH/corpus.ndjson" > "$SCRATCH/noop.json"
python3 tests/cleanup_preview/baseline.py "$SCRATCH/corpus.ndjson" > "$SCRATCH/rules.ndjson"
python3 tests/cleanup_preview/score.py "$SCRATCH/corpus.ndjson" "$SCRATCH/rules.ndjson" > "$SCRATCH/rules.json"
"$CLEANUP_TAGGER_BIN" "$HEX_CLEANUP_MODEL_DIR" < "$SCRATCH/corpus.ndjson" > "$SCRATCH/tagger.ndjson"
python3 tests/cleanup_preview/score.py "$SCRATCH/corpus.ndjson" "$SCRATCH/tagger.ndjson" \
  --details "$SCRATCH/detail.ndjson" > "$SCRATCH/tagger.json"
(cd tests/cleanup_preview && python3 -m unittest -v test_score.py)
```

The rule baseline compiles and calls the actual current English filler code
without selecting or using speech assets. Explicit synthetic English rows use
the English gate; unknown-language TTS rows use the source heuristic; mixed
language is bypassed. Protected fixture literals are supplied as ranges.
No dictionary substitutions are run because fixture inputs already contain
desired custom spellings.

Score joins all corpus IDs exactly and verifies every raw input before
counting character-level edit boundaries, edit precision/recall, exact
correction, unchanged restraint, inference errors/restoration, reference-absent
word counts, critical literal/number/negation mismatches, and introduced
critical mismatches separately. Breakdowns cover class, source and ASR policy.
An unchanged ASR mishearing is a reference error but not an introduced
hallucination. Exact reference disagreement may still be acceptable grammar;
inspect detail rows manually. Literal/number/negation checks cannot establish
semantic equivalence, and edit boundary alignment can differ for similar
strings. `--strict` rejects any introduced critical mismatch, inference error
or restraint below 99%, but **passing does not establish readiness**.
Small synthetic screens cannot establish zero risk.

## Android instrumentation

`CleanupPreviewDeviceTest.run(Instrumentation)` requires the isolated validation
package and experimental bundled weights. Runner dispatch (owned elsewhere)
should call this method and return. The result Bundle's `cleanup_preview` key
contains JSON: device and Android version, native-cold call (cache provenance
flag), 20 warmed calls over five lengths/surfaces, both ASR policies, output
for the short synthetic fixtures, aggregate and per-fixture nearest-rank
p50/p95, and process PSS snapshots (not peak PSS) at four stages. It checks
an exact filler canary, exact structured no-op, negation and decimal preservation,
and all numbered items in long-window content. Quality mismatches accumulate
without interrupting the timing run; null/empty outputs and exceptions abort. Run on a physical validation handset
with the established isolated debug APK/test APK workflow. The screen check opens the actual preview, runs the synthetic canary and checks
that the original is unchanged, the secure-window flag is set, and editing the
original clears the suggestion. It does not exercise ASR, microphone, real user
data, thermal behaviour or battery; per-fixture timings are four samples each
and should be interpreted with the individual records. No device operations,
builds or publication are initiated by this source.

Before claiming safe automatic use: expand to a held-out, representative
human dictation corpus; measure actual end-to-end ASR contention, PSS, thermal
behaviour, cancellation, language and dictionary boundaries on the target
handset; manually review all introduced semantic changes.
