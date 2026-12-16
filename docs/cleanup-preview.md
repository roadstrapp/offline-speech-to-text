# Experimental local cleanup preview

Settings > Advanced > AI cleanup preview is an optional download. The APK contains neither the model nor its runtime. On first use the screen offers a one-time download of one archive, pinned by SHA-256 in `CleanupPack.java`, and the overflow menu removes it again. After the download, enter English text or record using the existing local recognizer, select whether the input is unpunctuated (Parakeet) or already punctuated (Granite or Whisper), and explicitly request a suggestion. The original is editable and remains unchanged. Saved preferred words from your Dictionary are protected against deletion. Complete matches also retain their original capitalization and internal punctuation. You can jump straight to adding an exact correction from any selected mishearing. The result can be copied manually. No recognition service, keyboard insertion, audio chunk or dictionary path applies cleanup automatically. Shipping suggestions keep the model’s original confidence gate, reject whole deletion spans unless every token is a model-tagged explicit hesitation, and disable number/text normalization. Preview is not a word-substitution or grammar model and may still make unwanted punctuation or capitalization edits. Review before copying.

## Exact model and source

The model is [Hex CleanupTaggerV3.1](https://github.com/anomalyco/hex/releases/tag/model-cleanup-tagger-3), an INT8 ONNX export of a 32M Ettin encoder with structured decoding, described as Apache-2.0 on the release. Verify redistribution terms and include applicable license/notice in a distributable build. The upstream Hex Rust implementation is MIT-licensed; see `cleanup-tagger/LICENSE-HEX` and that crate's README for the exact adapted code revision and scope. Normal speech model assets and native backends are independent.

## The download

`tools/cleanup-pack/build-pack.sh MODEL_DIR ANDROID_NDK_DIR OUTPUT_DIR` builds the archive. `MODEL_DIR` is the extracted published ONNX zip (the zip must hash to `e8e468e3e36b45a0c62f6aab136a49ecb0de451e43690f02bffe5303140c42ce`). The script compiles `cleanup-preview-native` for arm64-v8a, stripped and with 16 KB pages, and `assemble.py` writes a deterministic `ostt-cleanup-pack-v1.zip` and `pack-manifest.json` with every entry's size and digest. The archive holds the runtime library, the three model files and their license and notice files. It is published on Blossom with the release, and the app downloads it from `https://blossom.primal.net/<sha256>.zip`.

The app checks the archive's size and digest, rejects unexpected entries, unpacks each pinned file with its own size and digest check into private storage, makes the files read-only and deletes the archive. It verifies every file again before it loads the library. A new pack needs new pins in `CleanupPack.java`.

Release builds run `verifyApkContents`, which fails if the APK contains the cleanup library, cleanup assets or model weights, or exceeds the size budget.

For device tests, build the isolated validation APKs with `-PisolatedDebugPackage=true -PcleanupPackForTest=DIR`, where `DIR` holds the archive. Only the test APK carries it; the test installs it through the same verified install and unpack steps.

The prototype keeps a single worker, never logs transcripts, and frees warm model state after leaving the screen. A failed inference returns no suggestion and leaves the input available. A 15-second budget bounds accepted results, but an active native kernel cannot necessarily be interrupted immediately.

The preview adds no language inference: the experiment is for English, with a manual ASR-family switch (Parakeet or conservative punctuated input). It does not implement full application post-processing or authorize general-purpose rewrites. Qualification compares real ASR output and held-out synthetic examples, unchanged-input restraint, exact edits, material content changes, warm/cold delay and repeated device operation. Do not enable automatic edits based on preview measurements alone.
