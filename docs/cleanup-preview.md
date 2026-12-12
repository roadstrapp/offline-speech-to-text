# Experimental local cleanup preview

The opt-in bundled cleanup feature adds Settings > Advanced > AI cleanup preview. Enter English text or record using the existing local recognizer, select whether the input is unpunctuated (Parakeet) or already punctuated (Granite or Whisper), and explicitly request a suggestion. The original is editable and remains unchanged. Saved preferred words from your Dictionary are protected against deletion. Complete matches also retain their original capitalization and internal punctuation. You can jump straight to adding an exact correction from any selected mishearing. The result can be copied manually. No recognition service, keyboard insertion, audio chunk or dictionary path applies cleanup automatically. Shipping suggestions keep the model’s original confidence gate, reject whole deletion spans unless every token is a model-tagged explicit hesitation, and disable number/text normalization. Preview is not a word-substitution or grammar model and may still make unwanted punctuation or capitalization edits. Review before copying.

## Exact model and source

The model is [Hex CleanupTaggerV3.1](https://github.com/anomalyco/hex/releases/tag/model-cleanup-tagger-3), an INT8 ONNX export of a 32M Ettin encoder with structured decoding, described as Apache-2.0 on the release. Verify redistribution terms and include applicable license/notice in a distributable build. The upstream Hex Rust implementation is MIT-licensed; see `cleanup-tagger/LICENSE-HEX` and that crate's README for the exact adapted code revision and scope. Normal speech model assets and native backends are independent.

Build the shipping APK or isolated debug validation APK with pinned weights (the published ONNX zip must hash to `e8e468e3e36b45a0c62f6aab136a49ecb0de451e43690f02bffe5303140c42ce`; extract to a scratch directory containing `cleanup-v3/`):

```sh
./gradlew -PincludeCleanupPreview=true \
  -PcleanupPreviewAssets=/path/to/extracted/bundle :app:assembleRelease
# Side-by-side qualification build:
./gradlew -PisolatedDebugPackage=true -PincludeCleanupPreview=true \
  -PcleanupPreviewAssets=/path/to/extracted/bundle :app:assembleDebug :app:assembleDebugAndroidTest
```

The build pins the three extracted files by digest, and the app checks their exact size and digest before installation in its private cache. The model library is separate and only built when explicitly enabled. Builds without the explicit cleanup flag omit the model and library and do not show the preview. The shipping build includes the flag. The prototype keeps a single worker, never logs transcripts, and frees warm model state after leaving the screen. A failed inference returns no suggestion and leaves the input available. A 15-second budget bounds accepted results, but an active native kernel cannot necessarily be interrupted immediately.

The preview adds no language inference: the experiment is for English, with a manual ASR-family switch (Parakeet or conservative punctuated input). It does not implement full application post-processing or authorize general-purpose rewrites. Qualification compares real ASR output and held-out synthetic examples, unchanged-input restraint, exact edits, material content changes, warm/cold delay and repeated device operation. Do not enable automatic edits based on preview measurements alone.
