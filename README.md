# Offline speech to text for Android

Offline Speech to Text (OSTT) turns speech into text on your Android phone. Recognition runs on the device. Install the app from [Zapstore](https://zapstore.dev/apps/app.offlinespeechtotext); development history lives in the project-owned [source repository](https://gitworkshop.dev/npub1jg2qmt3rxjksq65v3nk7dq6yaz2c4uf3qt9epdhxwms2xwd47j2s38a228/relay.ngit.dev/offline-speech-to-text).

## Features

- On a new installation, setup suggests Granite Speech 5 for compatible phones and languages. Review the size and tap Download, or choose another model. Updates keep your selected model. Tap the microphone on Home to dictate and copy the result. Home also opens audio files and Live Subtitles.
- Dictate into apps through Android voice input or the optional voice keyboard. The popup supports left-handed and right-handed placement. Ordinary dictation keeps a complete model context through hesitations; long recordings use overlapping windows with boundary reconciliation.
- Recover a completed keyboard transcript when the editor closes. OSTT inserts into the current safe composer after temporary UI recreation. Otherwise it preserves an exact pending transcript for later recovery. Password fields stay blocked.
- Use pause/resume while recording, then choose whether to stay in the voice keyboard after inserting. Hold and drag Backspace to preview the selected range before deleting it. The globe returns to another keyboard.
- Caption device audio with Live Subtitles, or share an audio file for transcription, including messenger voice notes. Audio-file decoding keeps a bounded sliding window; it retains overlap while discarding consumed audio. Dictionary cleanup runs on the complete result. Copy, share or save the transcript as a text file.
- Open **Models → Compare** to check download sizes, languages and translation support. The speed estimate shows how many seconds of speech a model processes in one second on a Pixel 6a with two CPU threads. It excludes loading. Clip length and hardware affect the result. Untested versions are marked separately. To check your own phone, use **Settings → Advanced → Run benchmark**.
- Granite Speech 5 recognizes English, French, German, Italian, Japanese, Portuguese and Spanish. Choose **Parakeet TDT v2** in Models for English only. Parakeet TDT 0.6B v3 Q4 detects 25 European languages. Whisper Base supports translation into English. **All families and versions** also lists larger downloads and specialized variants.
- **Cohere Transcribe 2 Nano** is an optional 528 MB download. It detects 14 languages or uses your chosen language. It leaves out filler words, repeated words and false starts. Preferred words are checked against the audio during recognition. Exact corrections apply after transcription. Choose Whisper for translation.
- **Language packs** are optional 31 to 39 MB downloads covering 48 languages, with one language or a few related ones per pack. Each pack transcribes one language at a time, using your saved language or an on-device language detector (about 4 MB, one-time download) when two or more saved languages are covered. Installed packs combine automatically across your **Languages I speak** list (up to four packs at once). Packs write punctuation and use up to about 120 MB of memory per pack. Preferred words from your dictionary get more weight during recognition. Accuracy varies by language, and packs do not translate.
- Turn on **Keep filler words** under **Settings → Recording & pauses** to keep “um”, repeats and false starts in the text. Some models leave them out even then.
- **Languages I speak** lets you save a list of two to eight languages. When you save the list, choose a model or download one, the app asks for a one-time download of the on-device language detector (about 27 MB, or about 4 MB with a language pack) only if the chosen model needs it to tell your saved languages apart. Compatible models such as multilingual Whisper, Cohere Transcribe 2 Nano and Canary 1B v2 use the detector to choose from your list for each recording. When a short recording is unclear, the app keeps the language of the last one. Granite Speech 5 and 4.1 check that they support all your choices, then recognize speech automatically across all their supported languages without using the detector. Parakeet v3 ignores the list. To use Parakeet TDT v2, include English in the list or clear it.
- Add preferred words or phrases in one private dictionary. Exact corrections have separate **What was heard** and **Replace with** fields. Matching protects quoted text and code. URLs and email addresses stay literal. In English, words or phrases of up to three words that sound like a preferred word are fixed after recognition, so “tail scale” can become Tailscale. Whisper also receives the preferred terms that fit its native prompt, and Parakeet TDT v2 and v3 give them more weight during recognition.
- Select **Stop after silence** when you want automatic stopping. Choose a 2-second pause, 3 seconds or 5 seconds. Pause suspends microphone capture until Resume. Every interactive session has a ten-minute safety cap that transcribes the captured audio.
- Turn on **Use Bluetooth microphone when connected** under **Settings → Recording & pauses** to dictate through a Bluetooth headset or LE Audio hearing aid on Android 12 and later. It applies to the voice keyboard, popup, long recording and voice input for other apps. While its microphone is on, the headset switches to call mode, so music sounds worse until recording ends. Without a Bluetooth microphone, or during a call, the phone microphone is used. While recording, the keyboard and popup show which microphone is in use and let you switch (the recording then starts over).
- Speech model downloads continue when you leave the screen or switch apps. Return to Speech models to check progress or cancel, or use the notification when enabled.
- Try **Settings → Advanced → AI cleanup preview** for English hesitation and punctuation suggestions. Compare them with the unchanged original before copying. This experimental feature does not replace arbitrary misspelled words or change other dictation results. The optional model download is 27 MB.
- Run the built-in benchmark to compare thread settings for the active model. Automatic inference uses at most two fast cores, or four with Whisper Medium, Large and Turbo. Optimized Arm64 inference has a baseline fallback for older phones.
- Choose a true-black AMOLED theme, light mode or the system setting. Open Settings → Diagnostics to [export a report](docs/power-diagnostics.md).

## Screenshots

<p float="left"><img src=".screenshots/screenshot_home.png" alt="Home and setup screen" width="30%" /> <img src=".screenshots/screenshot_models.png" alt="Speech model selection" width="30%" />
<img src=".screenshots/screenshot_dictionary.png" width="30%" alt="Preferred words and personal corrections"></p>

## Set up

1. Review the recommended model on Home. Tap **Download** to install it, or compare alternatives in **Models**.
2. Grant microphone access from Home. Android requests permission when you choose this action. Tap a microphone in a compatible keyboard or app and choose OSTT as the voice-input handler.
3. For the dedicated voice keyboard, open **Voice keyboard** from Home and enable OSTT. Switch to it with Android's keyboard picker.

Model downloads resume after interruptions and verify their exact size and SHA-256 before activation. A failed download preserves the active model. Manual GGUF import through the system file picker remains available. Recognition works offline after setup.

For extended capture, open **Settings → Recording & pauses**, choose recording, and select **Start recording**. Its notification offers **Stop and transcribe** or **Stop and discard**. Review the result before explicitly sharing it. The foreground recording flow retains its own lifecycle and notification safeguards.

## Faster dictation and personal spellings

For short messages, try Granite Speech 5 if it supports your language, or Whisper Base. Whisper Large v3 Turbo processes a 30-second window even for a short phrase. Use **Run benchmark** to compare models on the same English recording on your phone.

On supported Arm phones, OSTT rearranges the encoder weights for Granite Speech 5 and Whisper Large v3 Turbo when the model loads. OSTT can reuse those weights when you change settings and the model file is unchanged. Audio stays on the phone.

Granite joins common abbreviations such as “m.d.k.”, “p.r.” and “v.p. n.” into MDK, PR and VPN. Personal corrections take priority. If the letters themselves come out wrong, save the spelling in the transcript in **Dictionary → Corrections**.

In Auto or English, Granite Speech 5 checks likely matches for saved phrases and mixed-case names against the audio scores it already computed. For a recurring error, put the spelling the model produces in **What was heard** and the spelling you want in **Replace with**. Exact corrections take priority over suggestions. Granite 4.1 2B applies the dictionary after transcription.

## Compatibility and fallback

HeliBoard and several other open-source keyboards switch to the configured voice IME. SwiftKey can open the voice-input popup; disable its own multi-modal voice typing when needed. Gboard uses its own voice typing. If the caller fails to accept a result, use OSTT's recovery or copy controls.

Live Subtitles require Android 10 or later and the system screen-audio capture permission. The dedicated voice keyboard supports Android 8 onward. Android's device-wide microphone switch can delay capture; the app waits for real audio before applying the silence policy.

## Android integration

Apps can use OSTT through standard Android APIs. `ACTION_RECOGNIZE_SPEECH` opens the provider-owned popup. `SpeechRecognizer` uses the exported recognition service. A custom app UI can pass caller-captured audio using `EXTRA_AUDIO_SOURCE`. Apps can also transcribe an existing audio file on the device without user interaction, through `SpeechRecognizer` or an activity result. See the [integration guide](docs/android-integration.md) for permissions and executable lifecycle examples.

## Privacy

The app makes no network request on launch. A network connection opens only after the user confirms a model download. Speech recognition and dictionary processing run on the device. Models remain in app-private storage across ordinary updates.

Logging is off by default. Activity logs record errors and timing. You can add performance details for one hour, 24 hours or until you switch them off. Audio is never included. [Text capture](docs/power-diagnostics.md#sensitive-transcript-diagnostics) requires separate consent and lasts up to one hour. Select **Include transcript text** for each report that needs the saved text. The experimental option to prepare long dictations during recording is off by default. Its speed and battery effects depend on the phone and model.

## Build and contribute

Use JDK 17 or later with Android SDK 36 and NDK 29.0.14206865. Install Rust's `aarch64-linux-android` target, `cargo-ndk`, CMake, and GNU `patch`. Configure the SDK path in a local `local.properties` file, then run `./gradlew assembleDebug`. Gradle uses the locked transcribe.cpp 0.6.0 archive and applies the Granite CTC observer patch while building both Android native variants. The dot-product variant also applies the encoder layout patch. The TinyASR source is kept in `third_party/tinyasr` and compiled into the app's Rust library. Run `tests/run_focused_tests.sh` for the focused host regressions.

Normal APKs download models after setup. The optional `-PincludeBundledModel=true` build is intended for controlled offline testing. Release updates retain the established package and signing identity. A side-by-side validation build uses `-PisolatedDebugPackage=true`.

## License

The application is distributed under the [MIT license](LICENSE). Speech-model downloads carry their respective model licenses. The TinyASR engine, by the TinyASR authors, is licensed under the Apache License 2.0; see [its license](third_party/tinyasr/LICENSE). The English word list for sound-alike matching comes from SCOWL (wamerican-large and wbritish-large) and the Faker person names (MIT); see [its notice](src/sound_alike_words_en.LICENSE).
