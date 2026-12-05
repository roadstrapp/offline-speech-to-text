# Experimental local cleanup preview

This isolated validation build adds Settings > Advanced > AI cleanup preview. Enter English text or record using the existing local recognizer, select the recognizer family and explicitly request a suggestion. The original is editable and remains unchanged. The result can be copied manually. No service, keyboard-insertion, audio-chunk, dictionary or ordinary release path uses this feature. Preview is not a word-substitution or grammar model and may make unwanted edits. Do not approve automatic cleanup based on a preview alone.

## Exact model and source

The model is [Hex CleanupTaggerV3.1](https://github.com/anomalyco/hex/releases/tag/model-cleanup-tagger-3), an INT8 ONNX export of a 32M Ettin encoder with structured decoding, described as Apache-2.0 on the release. Verify redistribution terms and include applicable license/notice in a distributable build. The upstream Hex Rust implementation is MIT-licensed; see `cleanup-tagger/LICENSE-HEX` and that crate's README for the exact adapted code revision and scope. Normal speech model assets and native backends are independent.

Build an isolated debug validation APK with pinned weights (the published ONNX zip must hash to `e8e468e3e36b45a0c62f6aab136a49ecb0de451e43690f02bffe5303140c42ce`; extract to a scratch directory containing `cleanup-v3/`):

```sh
./gradlew -PisolatedDebugPackage=true -PincludeCleanupPreview=true \
  -PcleanupPreviewAssets=/path/to/extracted/bundle :app:assembleDebug :app:assembleDebugAndroidTest
```

The build pins the three extracted files by digest, and the app checks their exact size and digest before installation in its private cache. The model library is separate and only built when explicitly enabled. The untouched baseline APK omits the model and library and does not show the preview. The prototype keeps a single worker, never logs transcripts, and frees warm model state after leaving the screen. A failed inference returns no suggestion and leaves the input available. A 15-second budget bounds accepted results, but an active native kernel cannot necessarily be interrupted immediately.

The preview adds no language inference: the experiment is for English, with a manual ASR-family switch (Parakeet or conservative punctuated input). It does not implement full application post-processing or authorize general-purpose rewrites. Qualification compares real ASR output and held-out synthetic examples, unchanged-input restraint, exact edits, material content changes, warm/cold delay and repeated device operation. The owner must approve a shipping mode after test feedback.
