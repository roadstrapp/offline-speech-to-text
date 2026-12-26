# Android integration

Offline Speech to Text exposes six Android contracts: four for live speech and two for existing audio files. Choose the contract before recording; each has a separate owner and lifecycle.

## Choose a surface

| Contract | UI owner | Microphone owner | Result |
|---|---|---|---|
| `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` | Provider activity | Provider | Activity result in `RecognizerIntent.EXTRA_RESULTS` |
| `SpeechRecognizer` bound to an eligible `RecognitionService` | Calling app | Normally the provider | `RecognitionListener` callbacks |
| `SpeechRecognizer` with `RecognizerIntent.EXTRA_AUDIO_SOURCE` | Calling app | Calling app | `RecognitionListener` callbacks |
| Voice IME | Offline Speech to Text keyboard | Offline Speech to Text | Text committed through Android's input-method contract |
| `SpeechRecognizer` with `app.offlinespeechtotext.extra.AUDIO_URI` | Calling app (or none) | No microphone; a caller-granted audio file | `onResults`, optionally also a caller-granted text file |
| `app.offlinespeechtotext.action.TRANSCRIBE_AUDIO` | Provider activity | No microphone; a caller-granted audio file | Activity result in `RecognizerIntent.EXTRA_RESULTS` |

Use the provider activity when compatibility matters more than a custom interface. To transcribe audio that already exists as a file, use the [file contracts](#existing-audio-files): they run without user interaction and have no duration cap. Use `SpeechRecognizer` only after resolving a service that is eligible on the current device. Use caller-supplied audio for app-owned controls on Android 13+ only after establishing that the exact provider build consumes it. Android enables and selects the Offline Speech to Text IME through user-mediated system UI.

All `SpeechRecognizer` construction and control calls must run on the main thread.

The experimental **Prepare long dictation while recording** setting affects only
OSTT's own voice keyboard. It prepares
existing overlapping windows while keeping results private and retaining continuous
speech across ordinary pauses. You can enable **Performance details** for one hour, 24 hours or until you turn it off. For details,
see [Power and performance diagnostics](power-diagnostics.md). It preserves
provider eligibility and the caller's ownership and retry obligations.

## Provider-owned recognition UI

Launch the standard intent with the Activity Result API:

```kotlin
private val recognize = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult(),
) { result ->
    val text = result.data
        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        ?.firstOrNull()
    if (result.resultCode == Activity.RESULT_OK && !text.isNullOrBlank()) {
        acceptTranscript(text)
    }
}

fun openVoicePanel() {
    recognize.launch(
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
    )
}
```

The resolved provider activity owns permission prompts, recording, stopping, and cancellation. Treat a missing handler as an ordinary outcome. Cancelled or empty results are also ordinary outcomes. Stopping another app's provider activity requires its own controls; retain one stable request owner until the result returns.

## App UI with provider microphone capture

Discover recognition services dynamically. Android 11+ callers that query services need package visibility:

```xml
<queries>
    <intent>
        <action android:name="android.speech.RecognitionService" />
    </intent>
</queries>
```

Resolve `Intent(RecognitionService.SERVICE_INTERFACE)` with `PackageManager.queryIntentServices`, reject disabled, unexported, or permission-mismatched entries, and choose only an explicit provider selected by the user or one unambiguous eligible entry. Pin the resulting `ComponentName` for the entire session:

```kotlin
val recognizer = SpeechRecognizer.createSpeechRecognizer(context, component)
recognizer.setRecognitionListener(listener)
recognizer.startListening(
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
)
```

Grant `RECORD_AUDIO` to the component that opens the microphone. Android may prevent an unselected, non-preinstalled recognition service from inheriting the caller's while-in-use microphone capability; that commonly ends as `SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS`. Choose a supported capture path before retrying. Either use verified caller-supplied audio or fall back to the provider activity before recording.

## Check the speech model before recording

On Android 13 and later, call `SpeechRecognizer.checkRecognitionSupport` on the same
verified component before taking the microphone or opening the audio pipe. Use the
recognition intent's language and offline options. The response describes the model
configuration for that request at the time of the check:

| Response | Meaning |
|---|---|
| Installed on-device language | The selected model can handle the request. |
| Pending on-device language | A user-started transfer can make the request available. |
| Supported on-device language | The user needs to finish model setup in the provider. |
| `ERROR_LANGUAGE_NOT_SUPPORTED` | The selected model cannot honor that language. |
| `ERROR_CANNOT_CHECK_SUPPORT` | The provider cannot verify readiness, for example for an imported model. |

Omit `EXTRA_LANGUAGE` or send the BCP 47 tag `und` to use the provider's existing
language settings. The support result also uses `und` for that default. An explicit
tag is matched by its primary language and applies only to this transcription.
When a request starts, the provider uses an explicit language if the active model
can honor it and otherwise uses its configured language settings. Starting with
0.38.0, pass the Boolean extra `app.offlinespeechtotext.extra.REQUIRE_LANGUAGE`
with `EXTRA_LANGUAGE` to require the requested language. The request then reports
a language error if the model changed or its support cannot be verified.
Models that choose the language themselves can be used with the default request.
Single-language models accept their own language. Downloads remain user-initiated.

Allow for older providers and a bounded response time. Check errors from
`startListening` even after a successful probe because a model can change before
the actual start. Check microphone permissions independently. The custom audio-file
route validates file grants at start.

## Custom UI with caller-supplied audio

`RecognizerIntent.EXTRA_AUDIO_SOURCE` is public from Android 13 (API 33). The caller places a `ParcelFileDescriptor` read end in the recognition intent and streams raw audio into the write end. Offline Speech to Text currently accepts the format extras and is exercised with:

- 16,000 Hz sample rate
- one channel
- signed PCM 16-bit little-endian samples
- an unsegmented session, so the final transcript arrives through `onResults`

The caller owns the microphone and endpoint. Closing the pipe or calling `stopListening()` ends the utterance; supplied audio uses caller-owned endpointing. Android 12+ attribution remains caller-owned: Offline Speech to Text creates a caller-attributed context from `RecognitionService.Callback.getCallingAttributionSource()` before consuming the descriptor.

### Preflight and fallback

Establish caller-audio support through a runtime check before the first real capture:

1. Resolve and pin one eligible provider component.
2. Require API 33+ and the caller's microphone permission/AppOps access.
3. Cache capability by provider component and installed version, never by package alone.
4. For an unknown build, run a bounded probe with `EXTRA_AUDIO_SOURCE` pointing to a pipe whose write end is already closed. The probe uses an empty descriptor with the microphone closed.
5. A final result confirms that the provider read the descriptor. `ERROR_NO_MATCH` or `ERROR_SPEECH_TIMEOUT` also confirms the read. `ERROR_INSUFFICIENT_PERMISSIONS` or `ERROR_CLIENT` means this route is unsupported; other errors and timeout leave support unknown.
6. Re-resolve the provider after the probe. Discard the answer if the component or version changed.
7. Choose caller audio or provider activity before starting `AudioRecord`. Keep the microphone closed until this decision is complete.
8. Read the provider's [session bound](#session-length-and-its-bound) before recording anything longer than 60 seconds.

Offline Speech to Text currently reports ready, beginning-of-speech, RMS, end-of-speech, final-result, and error callbacks. It does not emit partial-result callbacks. Set `EXTRA_PARTIAL_RESULTS` to `false` and design the UI around a final transcript.

Capable Whisper backends receive a bounded prompt. Parakeet transducers and Granite speech LLM builds that advertise vocabulary accept recognition hints. The catalog's Granite Speech 4.1 2B file uses the dictionary during final text cleanup. Exact corrections run first, followed by saved preferred words, then any terms sent with the request. Exact replacements and matched spellings stay protected through later passes. An active correction also blocks a suggestion that would turn its complete replacement back into the original error. Quotes, code, paths, URLs, email addresses, and dotted identifiers stay literal. Results from the activity, recognition service, file and subtitle tools, long recordings, and keyboard all use this cleanup.

In Auto or English, Granite Speech 5 TurboCTC checks saved phrases and mixed-case compounds against scores from the same recognition pass. The spelling must also match parts of the original words. Only words retained after stitching can change. For two similar names with different spellings, users can save an exact correction. Exact personal rules match the original assembled text before any proposal runs. The caller's vocabulary participates in text cleanup.

For English output, preferred-word cleanup can join up to three words that sound like a saved term. Auto mode uses transcript language evidence for single-word matches. Its general sound matching joins only common English words. Phonetic matches do not cross a fallback join between independently decoded windows. English filler removal runs after dictionary processing. Without a model or language-setting signal, it requires at least two English markers making up a fifth of the words, with few conflicting language markers. Standalone “uh” and “um” can be removed, while all-capital and preferred spellings stay protected. Granite can also match a saved phrase of up to four words across extra spaces or an English hesitation such as “um”. An explicit match on the original words wins.

Granite can restore missing spaces in a preferred name. When multiple corrections share the same two-word preferred spelling, it can also recognize nearby spellings in English and Auto. It checks the original words and looks for context such as “install” or “app” before changing a familiar word. These checks use the local dictionary. They do not train the speech model or save new corrections.

Exact corrections still apply wherever the source matches. If a phrase has a literal meaning too, include context on both sides of the rule. For example, “open river chart → open River Chat” leaves “read the river chart” alone.

Dictionary lists stay private. The separately consented [sensitive transcript diagnostics](power-diagnostics.md#sensitive-transcript-diagnostics) can record recognized and corrected text, which may contain matched words.

In Dictionary → Corrections, users can enter multiple mishearings on separate lines under one spelling. Saved rules apply by default. Turning off **Apply exact corrections** pauses all rules and keeps them saved. Each mishearing uses one slot. The dictionary holds up to 32,768 phrases within 384 KiB of stored UTF-8.

### Session length and its bound

A caller-audio session is one ordinary recognition request for as long as audio keeps arriving. The caller streams PCM while the user speaks, OSTT transcribes it into private state as it arrives, and the standard final `onResults` carries the whole text once, after the input ends. The input ends in exactly these ways:

| End of input | Result |
|---|---|
| The writer closes the pipe | Everything written is transcribed |
| `stopListening()` | PCM already readable is drained (up to 500 ms), then transcribed |
| `cancel()` | Nothing is delivered |
| No byte for 10 seconds after audio started, or no first byte for 60 seconds | The audio received is transcribed |
| 60 minutes after `startListening` | OSTT stops reading; the audio received is transcribed |

Silence is PCM like any other audio. A pause of any length inside a stream that keeps delivering buffers ends neither the session nor the utterance; no silence-based endpoint and no **Stop after silence** applies to caller audio. Do not enable `EXTRA_SEGMENTED_SESSION` or concatenate partial callbacks. The two no-data limits exist so that a caller that died or forgot the descriptor cannot hold the recognizer. A running recorder delivers a buffer every few tens of milliseconds, so ten seconds without one is a stalled writer, not a pause. A caller that suspends capture but wants to keep the session writes zeros meanwhile. Bytes already waiting in the pipe are never counted as a stall. Before the first byte the limit is longer because a caller may buffer its own recording first.

The 60-minute bound is absolute and counts from `startListening`, however fast the PCM arrives. It only stops a writer that never ends from holding the request slot; memory does not grow with the session. OSTT versions without the declaration below stop reading 60 seconds after `startListening` and silently transcribe only that first minute, so read the bound before recording. The recognition service declares it in seconds:

```xml
<meta-data
    android:name="app.offlinespeechtotext.capability.CALLER_AUDIO_MAX_SECONDS"
    android:value="3600" />
```

```kotlin
const val CALLER_AUDIO_MAX_SECONDS =
    "app.offlinespeechtotext.capability.CALLER_AUDIO_MAX_SECONDS"

/** Longest caller-audio session the pinned OSTT service reads, in seconds. */
fun callerAudioMaxSeconds(context: Context, component: ComponentName): Int {
    val service = try {
        context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
    } catch (missing: PackageManager.NameNotFoundException) {
        return 0
    }
    // OSTT builds without the entry stop reading after 60 seconds.
    return service.metaData?.getInt(CALLER_AUDIO_MAX_SECONDS, 60) ?: 60
}
```

The value needs no request and no running service; the `<queries>` entry above already makes the service visible. Read it for the pinned component whenever the provider's version changes. Keep each session shorter than the value. For a longer recording, close the writer at a pause before the bound and start the next request for the audio that follows. The value does not replace the probe: it says how long a session may be, not that this device lets the caller use the route.

Caller audio is decoded like a shared file while it arrives: in the model's bounded windows (one minute for Whisper), split at quiet points with overlapping text reconciliation, so a short recording is one model run. Each complete window is decoded as soon as the audio after it has arrived, and when the input ends only the last, incomplete window is left to decode. The models OSTT runs here decode a finished stretch of audio in one pass; none of them is fed frame by frame with its state kept, so "the transcript so far" is the joined text of the windows decoded so far.

A stream that arrives at the speed of speech is treated as live dictation and its windows may end earlier, so that most of the audio is already transcribed when the writer closes. Once twelve seconds are buffered, a window ends 200 ms into the latest pause of at least half a second, provided the three seconds before it are mostly speech. A pause counts only when it is clearly quieter than the speech around it (within 8 dB of the quietest tenth of the buffered audio and 15 dB below its loudest frames); in a loud room, or while someone talks without a pause, nothing is cut early and the model's bound applies as before. Windows are taken when the decoder is free, so a slow model gets longer windows, not a backlog. The rest left at the end is usually between 3 and 20 seconds of audio. A stream is live while its audio is at most 1.25 times the time it took to arrive (plus two seconds); a recording written at once keeps the model's full windows, because earlier windows would only add repeated work.

A cut is not a sentence end and must not read like one. The next window always repeats the three seconds before the cut. Because an early cut lies just after the last word before a pause, the next window holds those words, the whole pause, however long, and the words after it, so the model punctuates the pause with both sides in view. The repeated words are then aligned, and the end of the earlier text, including a full stop or an ellipsis the model wrote only because its audio ended there, is replaced by the later text; a capital the later window gave its first word is matched to the earlier text. An ordinary hesitation never ends the session or the utterance. What remains: when the two texts cannot be aligned on the repeated words (the model heard them differently, or a cut forced by the model's bound fell inside a silence of more than about ten seconds), both texts are kept and joined with a space, no word is dropped, and the earlier text keeps the punctuation the model gave its end. Earlier windows mean more joins than full windows, and each window sees less context; with several languages selected, the language is also chosen per window. `cancel()` discards the captured utterance.

Pending PCM is bounded to two minutes (about 7.7 MB), with backpressure when decoding falls behind; consumed windows are discarded apart from their reconciliation overlap. A fast writer cannot grow the queue without bound; it waits. A live writer cannot wait: with a model slower than real time the queue eventually fills, OSTT stops reading until a window is decoded, and the pipe fills. The caller's capture side must then drop or buffer audio, as the sample below does, and should count what it dropped. `stopListening()` still works in that state: its drain may queue up to 30 more seconds of audio. To transcribe a saved recording, pass it as a file through `EXTRA_AUDIO_URI` instead; that path decodes with bounded memory and has no duration or wall-clock cap.

OSTT shows no notification and holds no wake lock for a recognition request; it works while the caller's `SpeechRecognizer` is connected. The caller owns the capture, so the caller runs the microphone foreground service described under [Lifecycle and result safety](#lifecycle-and-result-safety) when a session continues with the screen off. Hold a partial wake lock from `startListening` until `onResults` or `onError`, not only until the writer closes, or the device can suspend before the last window is decoded.

### Requests that are parts of one recording

A caller that splits one recording into several requests can supply audio from both sides of each cut. OSTT uses it to check whether a sentence continues across the cut. Declare the context in milliseconds with `app.offlinespeechtotext.extra.LEADING_CONTEXT_MS` (at most 5000) and `app.offlinespeechtotext.extra.TRAILING_CONTEXT_MS` (at most 8000), then write exactly that much audio before and after the request's own audio and close the descriptor. Fill a side with zeros when no neighbouring audio exists. Context words stay out of the result. OSTT removes a final full stop or lowers the first word's capital when two windows across the cut agree and the neighbouring audio confirms where the continuation begins. A longer pause across the cut preserves the original boundary. With 3000 ms leading and 2000 ms trailing context, the two requests at a cut can use the same windows. Close the descriptor only after writing the complete frame. A context request that ends without EOF or declares a length outside the supported range returns an audio error. Callers must also discard any result for a short write, since an early EOF cannot identify how much of the final context was transmitted.

Send the extras only to a build whose service declares the capability; an older build transcribes the context as speech:

```xml
<meta-data
    android:name="app.offlinespeechtotext.capability.CALLER_AUDIO_CONTEXT_EDGES"
    android:value="1" />
```

### Caller-audio completion and errors

#### Why a request failed

`onError` carries one framework code. When it is `ERROR_SERVER`, `ERROR_LANGUAGE_UNAVAILABLE`,
`ERROR_AUDIO` or `ERROR_RECOGNIZER_BUSY`, the app that made the request can ask for the cause by
querying `content://<applicationId>.failure/last` (no permission; needs a `<queries>` entry for
the OSTT package on Android 11+). A caller sees only its own latest failure, for 60 seconds, and
no row means none. Columns: `reason`, `fixable_in_app` (1 when opening OSTT can resolve it),
`model_installed` (1 or 0), `age_ms`. The reason is never text or audio.

A new request from an app clears its earlier row. Android itself refuses a second simultaneous
session before OSTT sees it, so that `ERROR_RECOGNIZER_BUSY` has no row and the code alone says
it is busy. The row is the latest failure OSTT recorded for the app, not a per-request answer:
read it right after `onError` and check `age_ms`.

| `reason` | Meaning | Code sent |
| --- | --- | --- |
| `no_model` | No speech model is installed or selected | `ERROR_LANGUAGE_UNAVAILABLE` |
| `model_load_failed`, `language_not_supported` | Reserved; model or language cannot be used | `ERROR_LANGUAGE_UNAVAILABLE` / `ERROR_LANGUAGE_NOT_SUPPORTED` |
| `engine_failed` | Recognition failed to start or run | `ERROR_SERVER` |
| `job_lost` | The background job ended without a result | `ERROR_SERVER` |
| `service_stopped` | OSTT's service was destroyed | `ERROR_SERVER_DISCONNECTED` (`ERROR_SERVER` before Android 12) |
| `busy` | Another request holds the slot | `ERROR_RECOGNIZER_BUSY` |
| `mic_unavailable`, `input_failed` | Capture never became ready, or the supplied audio failed | `ERROR_AUDIO` |
| `invalid_request`, `permission_denied` | Malformed request, or `RECORD_AUDIO` missing | `ERROR_CLIENT`, `ERROR_INSUFFICIENT_PERMISSIONS` |

Microphone and caller-audio requests now fail with `ERROR_LANGUAGE_UNAVAILABLE` (earlier
versions: `ERROR_SERVER` or a 15 s `ERROR_AUDIO`) when no model is installed, as file requests
already did.

#### Concurrency and busy answers

Caller audio opens no microphone, so it does not take OSTT's single microphone
and capture slot. While a caller-audio request is being transcribed, the OSTT
voice keyboard, the popup and a microphone request from another app keep
working: the transcription runs as background work, window by window, and an
interactive final decode runs before its next window on the same loaded model.
The caller request's own last window, once its writer closes or it stops
listening, is admitted like an interactive final decode. Interactive final
decodes run in the order they arrive, ahead of background windows.
A microphone request never cancels a caller-audio request.

Only one background recognition-service request (caller audio or file URI) runs at a time. A second one while the first is
running is refused with `ERROR_RECOGNIZER_BUSY`; the running one is not
affected. Retry after the first one finishes. A live caller-audio session holds
that slot until its result, which can be many minutes. A microphone request made while
OSTT's own keyboard, popup or long recording holds the microphone also gets
`ERROR_RECOGNIZER_BUSY` (earlier versions answered `ERROR_AUDIO`).

Every request ends with exactly one `onResults` or one `onError`, unless the
caller itself cancels it:

- When Android admits a newer microphone request, it replaces the earlier one,
  which receives `ERROR_RECOGNIZER_BUSY`. With both service slots already occupied
  on Android 13+, the platform can refuse the new request before OSTT receives it;
  callers should cancel their old request before starting a replacement.
- If the service is destroyed while a request is live, the caller receives
  `ERROR_SERVER_DISCONNECTED` (Android 12+) or `ERROR_SERVER`.
- An input failure on the caller's descriptor ends with `ERROR_AUDIO`, as below.
- After `cancel()`, no further callback arrives.

Closing the writer after its final PCM frame is the clearest completion signal. On OSTT
0.12.2+, `stopListening()` also drains PCM already readable by the service before
finalizing. An unclosed idle writer does not hold Stop open. Total drain time after Stop
is bounded to 500 ms; exceeding that limit returns `ERROR_AUDIO`. Cancellation discards the request. Descriptor read/poll errors and incomplete
PCM frames return `ERROR_AUDIO` and discard the truncated recording.
Finish writing each whole PCM frame before requesting Stop (one frame is
`channel_count × bytes_per_sample` bytes). Stop does not wait for a future writer to
complete a partial frame; that request returns `ERROR_AUDIO`. Close the writer
only after its final complete frame when using EOF instead.

`ERROR_NO_MATCH` means no recognized text, not proof that the supplied audio was silent.
OSTT never turns an empty decode into a successful empty result. Clients should preserve
previously recognized chunks and bound retries. Let the user choose what to do with an
unrecognized remainder. Opt-in content-free diagnostics distinguish insufficient audio,
empty decoding, input failure and recognized text using fixed outcome labels and audio
duration; they never include audio or transcript content.

### Scoped Kotlin session

The following core is intentionally scoped to an API 33+ activity that is visible, already has `RECORD_AUDIO`, already resolved an eligible component, and already passed the capability preflight above. It uses only public Android APIs. The caller supplies `isOriginCurrent` so a late result cannot enter a different account, conversation, editor, or draft revision.

A production app must also provide permission UI, provider/version cache invalidation, bounded start/result timeouts, configuration/process restoration, audio-focus policy, and user-facing error mapping.

```kotlin
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.max

class CallerAudioSpeechSession(
    context: Context,
    component: ComponentName,
    private val isOriginCurrent: () -> Boolean,
    private val onState: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onFailure: (Int) -> Unit,
) : RecognitionListener {
    private enum class SessionState {
        NEW, STREAMING, WAITING_RESULT, FAILURE_PENDING, COMPLETED, CANCELLED, DESTROYED,
    }

    private val main = Handler(Looper.getMainLooper())
    private val recognizer = SpeechRecognizer.createSpeechRecognizer(context, component)
    private val state = AtomicReference(SessionState.NEW)
    private val captureLock = Any()
    private var recorder: AudioRecord? = null
    private var providerEnd: ParcelFileDescriptor? = null
    private var writeEnd: ParcelFileDescriptor? = null

    init {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(android.os.Build.VERSION.SDK_INT >= 33)
        recognizer.setRecognitionListener(this)
    }

    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(state.compareAndSet(SessionState.NEW, SessionState.STREAMING))

        try {
            val pipe = ParcelFileDescriptor.createPipe()
            synchronized(captureLock) {
                providerEnd = pipe[0]
                writeEnd = pipe[1]
            }
            makeNonBlocking(pipe[1])

            val minBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(0)
            val openedRecorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBytes, FRAMES_PER_READ * BYTES_PER_SAMPLE * 4),
            )
            synchronized(captureLock) { recorder = openedRecorder }
            check(openedRecorder.state == AudioRecord.STATE_INITIALIZED)
            openedRecorder.startRecording()
            check(openedRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)

            recognizer.startListening(intent)
            thread(name = "caller-audio", isDaemon = true) { streamPcm16(openedRecorder, pipe[1]) }
        } catch (error: Throwable) {
            state.set(SessionState.CANCELLED)
            releaseCapture()
            runCatching { recognizer.cancel() }
            throw error
        }
    }

    fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!state.compareAndSet(SessionState.STREAMING, SessionState.WAITING_RESULT)) return
        releaseCapture()
        main.post {
            if (state.get() == SessionState.WAITING_RESULT) {
                runCatching { recognizer.stopListening() }
                    .onFailure { reportFailure(SpeechRecognizer.ERROR_CLIENT) }
            }
        }
    }

    fun cancel() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val previous = state.getAndSet(SessionState.CANCELLED)
        if (previous == SessionState.DESTROYED || previous == SessionState.CANCELLED) return
        releaseCapture()
        recognizer.cancel()
    }

    fun destroy() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (state.getAndSet(SessionState.DESTROYED) == SessionState.DESTROYED) return
        releaseCapture()
        runCatching { recognizer.cancel() }
        runCatching { recognizer.destroy() }
    }

    private fun releaseCapture() {
        val resources = synchronized(captureLock) {
            Triple(recorder, writeEnd, providerEnd).also {
                recorder = null
                writeEnd = null
                providerEnd = null
            }
        }
        runCatching { resources.first?.stop() }
        runCatching { resources.first?.release() }
        runCatching { resources.second?.close() } // EOF ends caller audio.
        runCatching { resources.third?.close() }
    }

    private fun streamPcm16(input: AudioRecord, output: ParcelFileDescriptor) {
        val samples = ShortArray(FRAMES_PER_READ)
        val bytes = ByteArray(FRAMES_PER_READ * BYTES_PER_SAMPLE)
        try {
            while (state.get() == SessionState.STREAMING) {
                val count = input.read(samples, 0, samples.size)
                if (count <= 0) break
                for (i in 0 until count) {
                    val value = samples[i].toInt()
                    bytes[i * 2] = (value and 0xff).toByte()
                    bytes[i * 2 + 1] = ((value ushr 8) and 0xff).toByte()
                }
                writeWithoutBlocking(output, bytes, count * BYTES_PER_SAMPLE)
            }
        } finally {
            failCaptureFromWorker(SpeechRecognizer.ERROR_AUDIO)
            releaseCapture()
        }
    }

    private fun writeWithoutBlocking(
        output: ParcelFileDescriptor,
        bytes: ByteArray,
        length: Int,
    ) {
        var offset = 0
        while (offset < length && state.get() == SessionState.STREAMING) {
            try {
                val written = Os.write(output.fileDescriptor, bytes, offset, length - offset)
                if (written <= 0) return
                offset += written
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.EAGAIN) return // Drop; never strand the mic.
                failCaptureFromWorker(SpeechRecognizer.ERROR_AUDIO)
                return
            }
        }
    }

    private fun reportFailure(error: Int) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!completeActive()) return
        releaseCapture()
        onFailure(error)
    }

    private fun failCaptureFromWorker(error: Int) {
        if (!state.compareAndSet(SessionState.STREAMING, SessionState.FAILURE_PENDING)) return
        releaseCapture()
        main.post {
            if (state.compareAndSet(SessionState.FAILURE_PENDING, SessionState.COMPLETED)) {
                onFailure(error)
            }
        }
    }

    private fun completeActive(): Boolean {
        while (true) {
            val current = state.get()
            if (current != SessionState.STREAMING && current != SessionState.WAITING_RESULT) {
                return false
            }
            if (state.compareAndSet(current, SessionState.COMPLETED)) return true
        }
    }

    private fun makeNonBlocking(descriptor: ParcelFileDescriptor) {
        val flags = Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0)
        Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
    }

    override fun onReadyForSpeech(params: Bundle?) = onState("ready")
    override fun onBeginningOfSpeech() = onState("speech")
    override fun onRmsChanged(rmsdB: Float) = onState("level:$rmsdB")
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = onState("processing")

    override fun onResults(results: Bundle?) {
        val text = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
        val shouldAccept = completeActive()
        releaseCapture()
        if (shouldAccept && isOriginCurrent() && !text.isNullOrBlank()) {
            onFinal(text)
        }
    }

    override fun onError(error: Int) {
        reportFailure(error)
    }
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAMES_PER_READ = 1_600 // 100 ms
        const val BYTES_PER_SAMPLE = 2
    }
}
```

`start()` either starts the complete pipe/recorder/recognizer session or discards every resource it opened before rethrowing. Terminal paths share an idempotent `releaseCapture()`: Stop closes audio and requests one final result, while Cancel, Error, Destroy, and capture failure close audio and invalidate the result. Atomic state transitions make a worker-thread failure win before its callback is queued, and make queued Stop, Error, and Result work a no-op after another terminal path wins.

The platform-neutral [caller-audio lifecycle core](examples/CallerAudioSessionCore.java) isolates that state machine behind fakeable recorder, descriptor, recognizer, and main-queue interfaces. `tests/CallerAudioLifecycleTest.java` executes synchronous start failure, asynchronous read/write failure, Stop, Cancel, Results, Error, Destroy, and queued-callback races; keep it aligned when adapting the Android wrapper.

A blocked provider reader can fill a pipe. The capture side must therefore be nonblocking or use a bounded queue with a drop/fail policy; an unbounded blocking write can leave the microphone open after Stop or Cancel. Do not log PCM, transcript text, target identifiers, message drafts, or content-derived filenames. Content-free state, duration, byte counts, dropped-byte counts, and error codes are sufficient for diagnosis.

## Preferred words from the caller

A `SpeechRecognizer` caller may send words for one request in the standard `RecognizerIntent.EXTRA_BIASING_STRINGS` extra (an `ArrayList<String>`): names and terms the recognizer is unlikely to know, such as contact names or the words a user added to a keyboard's dictionary. OSTT reads the extra on microphone, caller-audio and file requests alike, and on every Android version: the constant is public from API 33, but its value `"android.speech.extra.BIASING_STRINGS"` is an ordinary extra name. The provider activity and `TRANSCRIBE_AUDIO` do not read it.

The words are merged with the user's own preferred-word list for that one request. The supplied list is never stored, shown in OSTT, written to logs or diagnostics, or returned to any caller; the next request starts without them. The user's own list stays private. A caller cannot read it, and a caller's words cannot remove, reorder or override one of its entries: the user's corrections and preferred words are applied first and their matches are protected.

| Limit | Value |
|---|---|
| Words per request | The first 1,000 usable entries, in the caller's order |
| One word or phrase | 80 characters |
| All accepted words together | 16 KiB of UTF-8 |

Each entry is trimmed and its inner whitespace collapsed. An entry that is empty, longer than 80 characters, or contains a control character or a model control token (`<|`, `|>`) is dropped alone. Entries that repeat an earlier one, ignoring case, count once. Entries past a limit are ignored; OSTT examines at most 4,000 entries. The extra never fails a request.

Order is priority, so send the most important words first:

- A Whisper model receives one prompt of at most 200 bytes per request. The user's own words fill it first, exactly as without the extra; the caller's words follow in the caller's order while they fit, which is usually the first 15 to 25 words when the user's list is short and none when it already fills the prompt.
- A Parakeet transducer model (v3, primeLine, Ultra) can use accepted terms for phrase boosting. A Granite speech LLM that advertises vocabulary receives a bounded keyword list with the user's words first. Request terms for the catalog's Granite Speech 4.1 and 5 models participate in text cleanup.
- After decoding, with every model, the first 128 words can repair close misspellings when the recognized word is not a known common English word. If the request contains more than 128 distinct ordinary single words, only distinctive identifiers can trigger close-spelling repairs. Later entries can only match exactly. This limits accidental changes to correctly recognized words in large vocabulary lists.
- A caller's word is never matched by sound. The English sound-alike matching can join ordinary words into a listed name and stays reserved for the list the user wrote.
- Ordinary lowercase, titlecase, uppercase and mixed ordinary phrases leave recognition casing unchanged. Distinctive spellings such as `GitHub`, `iPhone` and `GPT-4o` can restore casing without rewriting an existing all-uppercase token. Explicitly configured personal words and corrections still take priority, including ordinary names and acronyms.

Request hints last for one transcription. The user's own words and exact rules retain priority.

The recognition service declares how many words a request may carry, so a caller knows before it builds the list whether sending one is worth it:

```xml
<meta-data
    android:name="app.offlinespeechtotext.capability.BIASING_STRINGS_MAX_COUNT"
    android:value="1000" />
```

```kotlin
const val BIASING_STRINGS_MAX_COUNT =
    "app.offlinespeechtotext.capability.BIASING_STRINGS_MAX_COUNT"

/** Words the pinned OSTT service reads per request; 0 when it ignores the extra. */
fun biasingStringsMaxCount(context: Context, component: ComponentName): Int {
    val service = try {
        context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
    } catch (missing: PackageManager.NameNotFoundException) {
        return 0
    }
    return service.metaData?.getInt(BIASING_STRINGS_MAX_COUNT, 0) ?: 0
}

/** `words` in priority order. The literal is RecognizerIntent.EXTRA_BIASING_STRINGS. */
fun Intent.withBiasingWords(words: List<String>, maxCount: Int): Intent =
    if (maxCount <= 0 || words.isEmpty()) this
    else putStringArrayListExtra(
        "android.speech.extra.BIASING_STRINGS", ArrayList(words.take(maxCount)))
```

OSTT builds without the entry ignore the extra, so it is safe but useless to send. The list travels inside the recognition intent, one Binder transaction of at most about 1 MB for everything in it; a thousand words are a few tens of kilobytes.

## Existing audio files

OSTT can transcribe an audio file another app already holds, with the same model and final transcript processing as every other path. It opens no microphone and does not record. The caller passes a `content:` Uri and grants read access; OSTT never accepts `file:` Uris. Supported inputs are whatever the device's `MediaExtractor` and `MediaCodec` decode: WAV, AAC/M4A, Ogg/Opus, MP3, AMR, FLAC, and the audio track of MP4, 3GP or WebM video. Decoding streams ten-second blocks through overlapping model windows, so memory stays bounded for any duration. No interactive limit applies: no initial-silence timeout, no **Stop after silence**, and no ten-minute cap. A 25-minute recording is one ordinary request.

| Name | Type | Meaning |
|---|---|---|
| `app.offlinespeechtotext.extra.AUDIO_URI` | `Uri` | Audio to transcribe, in the `SpeechRecognizer` recognition intent |
| `app.offlinespeechtotext.action.TRANSCRIBE_AUDIO` | Activity action | Audio to transcribe is the intent data |
| `app.offlinespeechtotext.extra.OUTPUT_URI` | `Uri`, optional | Also write the UTF-8 transcript to this caller-granted, writable document |

Both contracts refuse Uris served by OSTT's own providers when the caller is another app, and a request that combines `AUDIO_URI` with `EXTRA_AUDIO_SOURCE`. With `OUTPUT_URI`, OSTT opens the destination before decoding, truncates it, and writes the transcript only after recognition succeeds; a failed request can leave it empty. These contracts leave the clipboard unchanged. Logs and notifications contain status only; the transcript goes to the caller and optional output document.

### Headless recognition

Resolve and pin the eligible OSTT `RecognitionService` component as described [above](#app-ui-with-provider-microphone-capture). Grant read access to that component's package, then start an ordinary recognition request on the main thread. This works without an activity, so a foreground service can run it with the screen locked. Hold a partial wake lock for the duration if the device may otherwise sleep; OSTT does not hold one.

```kotlin
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

const val EXTRA_AUDIO_URI = "app.offlinespeechtotext.extra.AUDIO_URI"

/** One file request. Construct, start and cancel on the main thread. */
class FileTranscriptionRequest(
    private val context: Context,
    private val component: ComponentName, // pinned, eligible OSTT recognition service
    private val audio: Uri,                // content:// Uri, e.g. from your FileProvider
    private val onFinal: (String) -> Unit,
    private val onFailure: (Int) -> Unit,
) : RecognitionListener {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var done = false
    private val timeout = Runnable { fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }

    fun start(timeoutMs: Long) {
        check(Looper.myLooper() == Looper.getMainLooper())
        context.grantUriPermission(
            component.packageName, audio, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        recognizer = SpeechRecognizer.createSpeechRecognizer(context, component).also {
            it.setRecognitionListener(this)
            it.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    .putExtra(EXTRA_AUDIO_URI, audio),
            )
        }
        main.postDelayed(timeout, timeoutMs)
    }

    fun cancel() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (done) return
        recognizer?.cancel()
        release()
    }

    private fun release() {
        done = true
        main.removeCallbacks(timeout)
        runCatching { recognizer?.destroy() }
        recognizer = null
        context.revokeUriPermission(
            component.packageName, audio, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun fail(error: Int) {
        if (done) return
        recognizer?.cancel()
        release()
        onFailure(error)
    }

    override fun onResults(results: Bundle?) {
        if (done) return
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        release()
        if (text.isNullOrBlank()) onFailure(SpeechRecognizer.ERROR_NO_MATCH) else onFinal(text)
    }

    override fun onError(error: Int) = fail(error)
    override fun onReadyForSpeech(params: Bundle?) = Unit // model loaded; decoding started
    override fun onEndOfSpeech() = Unit                   // file read; final window running
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}
```

To also receive a text file, add `.putExtra("app.offlinespeechtotext.extra.OUTPUT_URI", output)` and grant `FLAG_GRANT_WRITE_URI_PERMISSION` for `output` the same way. Size the caller's own timeout to the recording: inference speed depends on the phone and model, so allow several minutes beyond the audio's duration for a long file. OSTT itself fails a request with `ERROR_SERVER` only when neither decoding nor inference has advanced for 15 minutes.

Callbacks: `onReadyForSpeech` when the model is loaded and decoding starts, `onEndOfSpeech` when the whole file has been read, then exactly one of `onResults` or `onError`. There are no partial results and no level callbacks. `stopListening()` does not shorten a file request. `cancel()` stops decoding at the next ten-second block and skips every remaining model window; a window already running finishes in the background, and nothing is delivered.

| Outcome | Callback |
|---|---|
| Transcript | `onResults` with one hypothesis in `RESULTS_RECOGNITION` |
| Missing, non-`content:` or unreadable Uri, missing grant, own-provider Uri, `AUDIO_URI` with `EXTRA_AUDIO_SOURCE`, unwritable `OUTPUT_URI` or failed transcript write | `ERROR_CLIENT` |
| No decodable audio track or decoder failure | `ERROR_AUDIO` |
| Audio decoded, no recognized text | `ERROR_NO_MATCH` |
| No speech model installed, or it failed to load | `ERROR_LANGUAGE_UNAVAILABLE` (13) |
| Inference failure, or no progress for 15 minutes | `ERROR_SERVER` |
| Another client's request is active, or both file-job slots are occupied | `ERROR_RECOGNIZER_BUSY` (8) |

Android checks the caller's own permissions before OSTT sees any request without `EXTRA_AUDIO_SOURCE`: the caller must hold `RECORD_AUDIO`, or the platform answers `ERROR_INSUFFICIENT_PERMISSIONS`. On Android 12 and later OSTT attributes the file session to the caller and the platform notes no microphone access, because none is opened. On Android 11 and earlier the platform still checks `RECORD_AUDIO` access when the session starts, so a background caller there needs a microphone-typed foreground service. Callers that do not hold `RECORD_AUDIO` use the activity contract below.

### Activity result

`TRANSCRIBE_AUDIO` opens OSTT's file screen, which shows progress and returns the transcript. It needs no permissions in the calling app.

```kotlin
private val transcribe = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult(),
) { result ->
    val text = result.data
        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        ?.firstOrNull()
    if (result.resultCode == Activity.RESULT_OK && !text.isNullOrBlank()) acceptTranscript(text)
}

fun transcribeFile(audio: Uri) {
    transcribe.launch(
        Intent("app.offlinespeechtotext.action.TRANSCRIBE_AUDIO")
            .setPackage("app.offlinespeechtotext")
            .setDataAndType(audio, "audio/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
    )
}
```

To also write a text file, add `OUTPUT_URI` and carry it in the intent's `ClipData` so the write grant covers it: `clipData = ClipData.newRawUri("", audio).apply { addItem(ClipData.Item(output)) }` with `FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION`. Failures return `RecognizerIntent.RESULT_CLIENT_ERROR`, `RESULT_AUDIO_ERROR`, `RESULT_NO_MATCH` or `RESULT_SERVER_ERROR` (also for a missing model or a full file-job queue) and leave a short message on screen until the user closes it; closing before completion returns `RESULT_CANCELED`. The screen does not copy this transcript to the clipboard.

### Sharing a file to OSTT

Users can also share audio to OSTT, or open it with OSTT. The share target accepts `audio/*`, `application/ogg`, and `video/mp4`, `video/3gpp` or `video/webm` for video and voice notes. It also accepts `application/octet-stream` when the file name has an audio extension such as `.opus` or `.m4a`. Every file must still contain a decodable audio track. That result screen auto-copies the transcript, and offers **Copy**, **Share** (plain text through the Android share sheet) and **Save** (a `.txt` document named after the audio file) as explicit actions.

## Lifecycle and result safety

Treat one recognition attempt as one generation with one immutable destination snapshot.

- `onReadyForSpeech`: show ready/listening state.
- `onBeginningOfSpeech`: show that speech was detected.
- `onRmsChanged`: update a level meter; do not infer or store content.
- `onEndOfSpeech`: stop showing capture but keep the destination reserved while inference finishes.
- `onResults`: accept only the first nonblank final result after exact-origin validation.
- `onError`: release capture and present a recoverable, content-free error.
- `stopListening`: close caller audio and request a final result.
- `cancel`: close caller audio and discard the generation; ignore late callbacks.
- `destroy`: call on the main thread when the owning lifecycle ends.

Before inserting text, revalidate every origin dimension that matters: session generation, account, conversation or document, editor identity, draft revision, and whether the field has become sensitive. Atomically stage each non-cancelled final result in app-private no-backup storage before attempting delivery. Clear it only after the destination confirms insertion or the user explicitly copies or deletes it. A result for a stale origin must be presented in an explicit recovery UI; it must never be inserted into whichever field happens to be active or silently discarded. Keep result content out of logs, notifications, Intent extras, saved-instance state, and analytics.

If capture can continue after the activity is no longer visible, the caller—not the recognition provider—must run a microphone-typed foreground service. Declare `android:foregroundServiceType="microphone"` and `FOREGROUND_SERVICE`; Android 14+ also requires `FOREGROUND_SERVICE_MICROPHONE`. Start it while the app still has while-in-use microphone eligibility. Show an honest ongoing notification throughout capture, then stop the service as soon as capture closes. Handle notification permission and start restrictions explicitly. Never hide active capture or continue it after process/lifecycle recovery without fresh user intent.

## Long recording lifecycle

Long recording is an explicit app-owned foreground-service flow for speech that must continue after you leave the launch screen. Open **Long recording** from the app or voice IME, wait for the launch activity to be visibly resumed, then make the second user gesture with **Start recording**. Recording does not start if microphone permission or notification permission is denied, notifications are disabled, the Active recording channel is blocked, or no usable model is selected.

The private foreground notification is the control surface:

- **Preparing recording** / **Microphone off • cancel to stop setup** exposes only **Cancel start**.
- **Recording speech** / **Microphone on • tap an action to finish** exposes **Stop and discard** and **Stop and transcribe**.
- `Transcribing — microphone off` exposes only **Discard** and reads **Processing on device**. Audio focus is abandoned before inference starts.

A successful transcript opens a private review surface. The review surface does not automatically insert text into the current or former editor and holds the transcript in process memory. Exposure outside that memory requires **Share and clear result**. **Delete result** and the notification's Delete action both discard it. Expiry also discards it. A pending result remains only in process memory for up to ten minutes; it does not survive process death, force-stop, reboot, or TTL expiry. Starting another recording while a result is pending opens the retained result.

Android shows its normal microphone privacy indicator during capture. Microphone privacy, capture errors, audio focus loss, denied permissions, a missing notification, or a platform foreground-service timeout fail closed: capture stops and buffered audio is discarded; result publication is suppressed. Removing the app from Recents does not stop an independently visible recording; An Android Task Manager stop or force-stop ends capture. Process or device lifecycle recovery also ends it. Starting capture again requires a fresh visible activity and second user gesture.

## Voice IME contract

Offline Speech to Text also declares an `InputMethodService` with a voice subtype. Users enable it in Android keyboard settings and select it with the system keyboard switcher. HeliBoard and several other keyboards route their microphone button directly to the configured voice IME.

The IME uses the current focused, non-sensitive `InputConnection` for final delivery because Compose and other reactive toolkits may recreate their editor lifecycle while keeping the same visible composer. If Android is between connections, OSTT briefly retries connection acquisition while preserving the destination. Every non-cancelled final transcript is first written atomically to one checksummed, app-private, no-backup recovery slot. Confirmed `commitText` clears it; if a writable safe composer remains unavailable or insertion is rejected, the keyboard exposes copy/keep/delete recovery within the keyboard. New IME recordings are blocked until that result is recovered, to preserve the pending result. Explicit **Cancel** remains the only path that intentionally discards the current recording.

Keyboard dictation can continue after its window hides, including screen-off. OSTT starts `ImeDictationService` while the keyboard has microphone access and waits for Android to confirm foreground promotion. The service holds a partial wake lock and shows a "Dictation in progress" notification with **Stop**. Recording retains its interactive limits, with a twelve-minute service safety deadline. Stopping capture releases the microphone service even while inference continues.

If the editor moves during capture, the result goes to app-private recovery, including a different conversation in the same app. Same-composer replacement after capture still uses the bounded delivery retry. A missing origin package also requires recovery. Background continuation requires enabled notifications and an enabled dictation channel; Android refusal or pending promotion uses stop-for-recovery on input hide/finish. The existing **Record in background** opt-out remains effective. Notification Stop actions belong to one recording, so an older action cannot stop a later one. Log tag `OSTT-IME`.

Public Android APIs require user-mediated selection and activation of another app's IME. If your product needs controls inside its own UI, use one of the three recognition contracts above. If a keyboard switch is acceptable, direct the user to Android's standard input-method settings or picker.

## Optional interactive auto-stop

The voice keyboard and provider-owned popup share **Stop after silence**, off by default. When enabled, **Pause before stopping** offers two seconds (default), three seconds, or five seconds. Longer choices allow hesitation but delay the final result. The preference is snapshotted at the start of each recording; pause/resume and microphone-unblock handling retain their existing timing rules. The eight-second initial-silence timeout and ten-minute interactive safety cap are independent of this choice. Custom callers retain control over termination: close the pipe or call `stopListening()` to finish, and use `cancel()` to discard. Their audio is never ended by this preference.

## Optional Bluetooth microphone

**Use Bluetooth microphone when connected** is off by default and available on Android 12 (API 31) and later. When enabled, every OSTT-owned microphone capture (the voice keyboard, the provider-owned popup, `SpeechRecognizer` provider capture, and long recording) asks Android to use a connected Bluetooth hands-free headset or LE Audio headset or hearing aid through `AudioManager.setCommunicationDevice()`. The device must expose a matching input. On Android 13 and later, a headset matching the anticipated media-output route is preferred; otherwise selection keeps the LE Audio, then SCO order. Empty or unavailable media-route information uses that fallback order. OSTT does not change the audio mode, requests no Bluetooth permission, and does not route while another app's call or communication session owns the audio mode.

The request is held only while OSTT's input stream is open. However the capture ends (Stop, Cancel, auto-stop, a capture error, or destruction of the owning activity or service), OSTT closes the stream first and then calls `clearCommunicationDevice()`; if the process dies, Android discards the request. OSTT waits up to 3 seconds for the headset to become the communication device and then 500 ms for the link to settle (LE Audio reports the device before its call stream is up), and only then opens the microphone: an `AudioRecord` with the `VOICE_COMMUNICATION` source, 16-bit PCM and the headset input as preferred device (LE Audio microphones open only for communication use; AAudio with the voice-communication preset is the second try). After starting the recorder, OSTT waits up to five seconds for Android to identify its actual input; a reported route returns immediately and cancellation ends the wait. It then checks the device the stream opened on; when no Bluetooth microphone is available, the route does not come up in time, or the stream lands anywhere but a Bluetooth input, the route is released and capture uses the phone microphone without an error. Each decision is logged under the `OSTT-BT` logcat tag (device types only). Starting a Bluetooth recording takes a moment: LE Audio sets up the conversational stream with the headset's microphone only when recording starts, which took 1.7 to 3.4 seconds on hearing aids. Until the first sound arrives the recording screen says it is waiting for the Bluetooth microphone; words spoken before that are not captured. A Bluetooth stream that delivers no sound within 8 seconds, stops delivering for a second after it did, delivers only exact digital zeros for three seconds, or reports an AAudio error is treated as dead. An error is retried once on Bluetooth with the route re-asserted; otherwise the recording continues on the phone microphone without losing what was already captured (a reopen would release the route and restart the LE Audio setup). A short falling two-tone cue plays (assistance sonification, so it reaches the aids or headset), the recording screen says so, and the switch shows **Phone mic**. After a fallback for zeros, new recordings start on the phone microphone for three minutes (the switch can still try Bluetooth). The log records the first-frame and first-sound latency, frames per second for the first three seconds, error callbacks, Android's silencing of the recording and each recovery step.

While recording, the voice keyboard and popup show a **Bluetooth mic** / **Phone mic** switch whenever a Bluetooth microphone is usable. It names the microphone that carries the recording, not the setting. Tapping it asks for confirmation, because switching discards the recording so far and starts again on the other microphone: **Switch for this recording** leaves the setting alone, **Switch and keep Bluetooth/phone** also changes it.

While the headset microphone is open, the headset runs its call profile, so other audio plays at call quality until capture ends. Callers that pass `EXTRA_AUDIO_SOURCE` own their microphone and its routing; this setting does not affect them. Live Subtitles capture device audio; this setting leaves them unchanged.

Caller-audio diagnostics report content-free total audio/compute timings and terminal outcomes. Per-window plans and preparation pipeline timings remain specific to microphone dictation; they are not emitted for the caller-audio queue.

File requests must use granted `content:` URIs. Headless file requests require Android9/API28 or later so OSTT can verify the caller uid. The caller must own the provider or itself hold the requested URI read/write grant; OSTT does not lend unrelated grants it holds. File-provider URIs owned by OSTT are refused for external callers. Share/Open-with accepts only external content URIs. Two native file jobs may exist concurrently across activities and the service; additional file-job creation returns recognizer busy (8), or an activity server error, while existing jobs continue. Screen rotations/fold size changes preserve the active result screen.

Output-document requests open the caller-granted URI in truncate mode before decoding. A later failure or cancellation can therefore leave that document empty; callers should provide a new destination to preserve existing documents. The two-job file admission cap counts registered jobs; an already executing model window may finish internally after cancellation, without delivering a result.
