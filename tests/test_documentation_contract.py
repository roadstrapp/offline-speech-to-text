import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
README = ROOT / "README.md"
GUIDE = ROOT / "docs/android-integration.md"
SERVICE = ROOT / "app/src/main/java/dev/notune/transcribe/VoiceRecognitionService.java"
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
M4_SERVICE = ROOT / "app/src/main/java/dev/notune/transcribe/ForegroundRecordingService.java"
M4_ACTIVITY = ROOT / "app/src/main/java/dev/notune/transcribe/ForegroundRecordingActivity.java"
M4_RECEIVER = ROOT / "app/src/main/java/dev/notune/transcribe/ForegroundRecordingActionReceiver.java"
M4_NOTIFICATIONS = ROOT / "app/src/main/java/dev/notune/transcribe/NotificationContract.java"


class DocumentationContractTest(unittest.TestCase):
    def test_local_markdown_links_resolve(self):
        for document in (README, GUIDE):
            text = document.read_text()
            self.assertEqual(0, text.count("```") % 2, f"unclosed code fence in {document}")
            for target in re.findall(r"!?\[[^]]*]\(([^)]+)\)", text):
                if target.startswith(("http://", "https://", "mailto:", "#")):
                    continue
                local_target = target.split("#", 1)[0]
                self.assertTrue((document.parent / local_target).exists(),
                                f"broken link {target} in {document}")

    def test_readme_is_user_first_and_complete(self):
        text = README.read_text()
        self.assertLessEqual(len(text.splitlines()), 100)
        for expected in (
                "## Features", "## Screenshots", "## Set up", "## Compatibility and fallback",
                "## Privacy", "## Build and contribute", "## License", "Live Subtitles",
                "voice keyboard", "audio file", "benchmark", "diagnostic", "HeliBoard",
                "ACTION_RECOGNIZE_SPEECH", "EXTRA_AUDIO_SOURCE"):
            self.assertIn(expected.lower(), text.lower())
        self.assertNotIn("Heliboard", text)
        self.assertNotIn("android_transcribe_app", text)
        self.assertNotIn("485,425,504", text)

    def test_guide_separates_all_android_surfaces_and_lifecycle(self):
        text = GUIDE.read_text()
        for expected in (
                "Provider-owned recognition UI", "App UI with provider microphone capture",
                "Custom UI with caller-supplied audio", "Voice IME contract",
                "RecognitionService.SERVICE_INTERFACE", "onReadyForSpeech",
                "onBeginningOfSpeech", "onRmsChanged", "onEndOfSpeech", "onResults",
                "onError", "stopListening", "cancel", "destroy", "exact-origin",
                'foregroundServiceType=\"microphone\"', "FOREGROUND_SERVICE_MICROPHONE",
                "getCallingAttributionSource", "does not emit partial-result callbacks"):
            self.assertIn(expected, text)

    def test_long_recording_docs_define_user_controls_and_limits(self):
        readme = README.read_text()
        guide = GUIDE.read_text()
        for expected in (
                "Long recording", "Start recording", "Stop and discard",
                "Stop and transcribe", "Transcribing — microphone off",
                "Share and clear result", "ten minutes", "notification permission"):
            self.assertIn(expected.lower(), (readme + guide).lower())
        for expected in (
                "does not automatically insert", "does not survive process death",
                "microphone privacy", "audio focus", "force-stop"):
            self.assertIn(expected.lower(), guide.lower())

    def test_long_recording_runtime_matches_fail_closed_contract(self):
        service = M4_SERVICE.read_text()
        activity = M4_ACTIVITY.read_text()
        receiver = M4_RECEIVER.read_text()
        forms = M4_NOTIFICATIONS.read_text()
        manifest = MANIFEST.read_text()

        for exact in (
                '"Preparing recording"', '"Microphone off • cancel to stop setup"',
                '"Recording speech"', '"Microphone on • tap an action to finish"',
                '"Transcribing — microphone off"', '"Processing on device"'):
            self.assertIn(exact, forms)
        self.assertIn('android:foregroundServiceType="microphone|shortService"', manifest)
        self.assertNotIn("mediaProcessing", manifest)
        self.assertNotIn("FOREGROUND_SERVICE_MEDIA_PROCESSING", manifest)

        for expected in (
                "FOREGROUND_SERVICE_IMMEDIATE",
                "NOTIFICATION_POLL_INTERVAL_MS = 500L", "CAPTURE_TIMEOUT_MS = 10 * 60_000L",
                "INFERENCE_TIMEOUT_MS = 150_000L", "ServiceCompat.startForeground",
                "ServiceCompat.stopForeground", "confirmActiveNotificationAbsentThen",
                "Binder.getCallingUid() == Process.myUid()", "setUsesChronometer(true)"):
            self.assertIn(expected, service)
        self.assertIn("ForegroundTypePolicy.captureType", service)
        self.assertIn("ForegroundTypePolicy.inferenceType", service)
        self.assertIn("NotificationContract.labelFor(action)", service)
        self.assertIn("b.setWhen(session.startedAtMillis).setUsesChronometer(true)", service)
        self.assertIn("cancelAndFinish(generation", service)
        self.assertIn("if (!discard(intent)) stopIfNoActiveSession(startId)", service)
        self.assertIn("if (!stopForTranscription(intent)) stopIfNoActiveSession(startId)", service)
        self.assertIn("ResultNotification.canPost(this)",
                      self._method_body(service, "boolean canStartCapture()"))
        notification = (ROOT / "app/src/main/java/dev/notune/transcribe/ResultNotification.java").read_text()
        can_post = self._method_body(notification, "canPost(Context context)")
        for expected in ("PermissionChecker.checkSelfPermission", "POST_NOTIFICATIONS",
                         "areNotificationsEnabled()", "NotificationManager.IMPORTANCE_NONE"):
            self.assertIn(expected, can_post)
        on_start = self._method_body(service, "onStartCommand(Intent intent, int flags, int startId)")
        self.assertNotIn("stopSelfResult(startId)", on_start)
        self.assertGreaterEqual(on_start.count("stopIfNoActiveSession(startId)"), 5)
        cleanup = self._method_body(service, "cancelAndFinish(long generation, String threadName)")
        self.assertLess(cleanup.index("cancelRecording()"), cleanup.index("finishDiscard(generation)"))
        capture_end = self._method_body(
            service, "captureEnded(ForegroundRecordingCoordinator.Session session)")
        self.assertLess(capture_end.index("releaseFocus()"), capture_end.index("beginTranscription()"))
        removal_check = self._method_body(
            service,
            "confirmActiveNotificationAbsentThen(\n            ForegroundRecordingCoordinator.Session session, Runnable confirmed)")
        self.assertIn("ResultNotification.canPost", removal_check)
        self.assertIn("notificationMatches(RESULT_NOTIFICATION_ID", removal_check)
        self.assertNotIn("up to 10 minutes", activity)
        self.assertIn("PermissionChecker.checkSelfPermission", activity)
        self.assertIn("Manifest.permission.POST_NOTIFICATIONS", activity)
        self.assertIn("ForegroundRecordingService.ensureChannel(this)", activity)
        self.assertIn('"Review result"', activity)
        self.assertIn('"Discard result"', activity)
        result_activity = (ROOT / "app/src/main/java/dev/notune/transcribe/ForegroundResultActivity.java").read_text()
        self.assertIn("isStaged(token, generation, nonce)", result_activity)
        self.assertIn("ResultNotification.post(this, pending)", result_activity)
        self.assertIn("ResultNotification.canPost(this)", result_activity)
        self.assertTrue((ROOT / "app/src/main/java/dev/notune/transcribe/ResultExpiryScheduler.java").exists())
        self.assertIn("dispatchActiveAction", receiver)
        self.assertNotIn("startService(", receiver)

        ime = (ROOT / "app/src/main/java/dev/notune/transcribe/RustInputMethodService.java").read_text()
        self.assertIn("IForegroundRecordingObserver.Stub", ime)
        self.assertIn("bindService(", ime)
        self.assertIn("new Intent(this, ForegroundRecordingService.class)", ime)
        for callback in ("public void onWindowHidden()", "public void onFinishInput()",
                         "public void onFinishInputView(boolean finishingInput)",
                         "public void onDestroy()"):
            body = self._method_body(ime, callback)
            self.assertIn("unbindLongRecordingState()", body)

        transaction = service[service.index("private void commitResult"):
                              service.index("public void onAudioLevel")]
        self.assertLess(transaction.index(".stage("), transaction.index("postResult("))
        self.assertLess(transaction.index("postResult("),
                        transaction.index("confirmActiveNotificationAbsentThen"))
        self.assertLess(transaction.index("confirmActiveNotificationAbsentThen"),
                        transaction.index(".commit("))

        task_removed = self._method_body(service, "onTaskRemoved(Intent rootIntent)")
        self.assertNotIn("discard(", task_removed)
        self.assertNotIn("cancelRecording(", task_removed)

    def test_capture_buffers_move_into_inference_without_full_copy(self):
        voice = (ROOT / "src/voice_session.rs").read_text()
        recognizer = (ROOT / "src/recog_service.rs").read_text()
        background = (ROOT / "src/background_chunking.rs").read_text()
        self.assertIn("capture.take_tail()", voice)
        self.assertIn("capture.take_tail()", recognizer)
        self.assertIn("std::mem::take(&mut self.samples)", background)
        self.assertNotIn("split_off", background)
        self.assertNotIn("sentence pause seals", background)
        self.assertNotIn("data.to_vec()", voice + recognizer + background)
        self.assertIn("health_nonzero_count", voice)
        self.assertNotIn("health_nonzero = Arc::new(AtomicBool", voice)
        self.assertNotIn("health_last_nonzero = Arc::new(Mutex", voice)
        for owner in ("OWNER_IME", "OWNER_ACTIVITY", "OWNER_FOREGROUND",
                      "OWNER_RECOGNITION_SERVICE"):
            self.assertIn(owner, voice + recognizer)

    def test_caller_audio_format_and_callbacks_match_service_source(self):
        guide = GUIDE.read_text()
        service = SERVICE.read_text()
        for constant in (
                "EXTRA_AUDIO_SOURCE", "EXTRA_AUDIO_SOURCE_SAMPLING_RATE",
                "EXTRA_AUDIO_SOURCE_CHANNEL_COUNT", "EXTRA_AUDIO_SOURCE_ENCODING"):
            self.assertIn(constant, guide)
            self.assertIn(constant, service)
        for callback in (
                "readyForSpeech", "beginningOfSpeech", "rmsChanged", "endOfSpeech",
                "cb.results", "cb.error"):
            self.assertIn(callback, service)
        self.assertNotIn("partialResults", service)
        self.assertIn("16,000 Hz", guide)
        self.assertIn("PCM 16-bit", guide)
        self.assertIn("OsConstants.O_NONBLOCK", guide)

    def test_caller_audio_session_bound_is_declared_documented_and_enforced(self):
        guide = GUIDE.read_text()
        manifest = MANIFEST.read_text()
        native = (ROOT / "src/recog_service.rs").read_text()
        limits = (ROOT / "src/caller_audio_input.rs").read_text()
        queue = (ROOT / "src/caller_audio_job.rs").read_text()
        name = "app.offlinespeechtotext.capability.CALLER_AUDIO_MAX_SECONDS"
        declared = re.search(
            r'<meta-data\s+android:name="' + re.escape(name) + r'"\s+android:value="(\d+)"\s*/>', manifest)
        self.assertIsNotNone(declared, "the recognition service must declare its caller-audio bound")
        seconds = int(declared.group(1))
        # The declaration belongs to the recognition service, where callers look for it.
        service = manifest[manifest.index('android:name=".VoiceRecognitionService"'):]
        self.assertIn(name, service[:service.index("</service>")])
        # One native constant enforces exactly the declared bound; the microphone keeps its own.
        minutes = re.search(r"pub\(crate\) const MAX_SESSION_MS: u64 = (\d+) \* 60_000;", limits)
        self.assertIsNotNone(minutes)
        self.assertEqual(seconds, int(minutes.group(1)) * 60)
        monitor = native[native.index("fn caller_cap_monitor"):native.index("fn decode_caller_audio")]
        self.assertIn("caller_audio_input::MAX_SESSION_MS", monitor)
        self.assertIn("const MAX_SESSION_MS: u64 = 60000;", native)
        self.assertIn("pub(crate) const IDLE_INPUT_MS: u64 = 10_000;", limits)
        self.assertIn("pub(crate) const FIRST_INPUT_MS: u64 = 60_000;", limits)
        self.assertIn("pub(crate) const MAX_QUEUED: usize = 120 * 16_000;", queue)
        self.assertIn("pub(crate) const STOP_DRAIN_EXTRA: usize = 30 * 16_000;", queue)
        # The guide states the same numbers and shows callers how to read the bound.
        self.assertEqual(2, guide.count(name + '"'))
        self.assertIn(f'android:value="{seconds}"', guide)
        self.assertIn(f"{seconds // 60} minutes after `startListening`", guide)
        self.assertIn("No byte for 10 seconds after audio started, or no first byte for 60 seconds", guide)
        self.assertIn("PackageManager.GET_META_DATA", guide)
        self.assertIn("getInt(CALLER_AUDIO_MAX_SECONDS, 60)", guide)
        # Earlier windows for a live stream: the guide states the rule the queue applies.
        for constant in ("LIVE_MIN_WINDOW: usize = 12 * 16_000;", "LIVE_PAUSE_FRAMES: usize = 25;",
                         "LIVE_CUT_INTO_PAUSE: usize = 3_200;", "LIVE_QUIET_ABOVE_FLOOR_DB: f32 = 8.0;",
                         "LIVE_QUIET_BELOW_SPEECH_DB: f32 = 15.0;", "LIVE_OVERLAP_SPEECH_FRAMES: usize = 75;",
                         "LIVE_RATE_PERCENT: u64 = 125;", "LIVE_HEAD_START_MS: u64 = 2_000;"):
            self.assertIn(constant, queue)
        for expected in ("Once twelve seconds are buffered", "200 ms into the latest pause of at least half a second",
                         "within 8 dB of the quietest tenth", "15 dB below its loudest frames",
                         "at most 1.25 times the time it took to arrive", "A cut is not a sentence end"):
            self.assertIn(expected, guide)
        self.assertIn("bounded to two minutes", guide)
        self.assertIn("up to 30 more seconds", guide)
        self.assertNotIn("bounded to 60 seconds of wall-clock time", guide)

    def test_biasing_words_are_bounded_declared_and_kept_out_of_logs(self):
        guide = GUIDE.read_text()
        manifest = MANIFEST.read_text()
        service = SERVICE.read_text()
        words = (ROOT / "app/src/main/java/dev/notune/transcribe/BiasingWords.java").read_text()
        native = (ROOT / "src/custom_terms.rs").read_text()
        matching = (ROOT / "src/preferred_terms.rs").read_text()
        name = "app.offlinespeechtotext.capability.BIASING_STRINGS_MAX_COUNT"
        declared = re.search(
            r'<meta-data\s+android:name="' + re.escape(name) + r'"\s+android:value="(\d+)"\s*/>', manifest)
        self.assertIsNotNone(declared, "the recognition service must declare its biasing-word bound")
        count = int(declared.group(1))
        recognizer = manifest[manifest.index('android:name=".VoiceRecognitionService"'):]
        self.assertIn(name, recognizer[:recognizer.index("</service>")])
        # Java and native code enforce the declared bounds, and the guide states them.
        self.assertIn(f'CAPABILITY = "{name}"', words)
        self.assertIn('EXTRA = "android.speech.extra.BIASING_STRINGS"', words)
        self.assertIn(f"MAX_WORDS = {count};", words)
        self.assertIn("MAX_TOTAL_BYTES = 16 * 1024;", words)
        self.assertIn("MAX_EXAMINED = 4 * MAX_WORDS;", words)
        self.assertIn(f"MAX_REQUEST_TERMS: usize = {count};", native)
        self.assertIn("MAX_REQUEST_BYTES: usize = 16 * 1024;", native)
        self.assertIn("REQUEST_GUESSED_TERMS: usize = 128;", matching)
        self.assertEqual(2, guide.count(name + '"'))
        self.assertIn(f'android:value="{count}"', guide)
        for expected in ("EXTRA_BIASING_STRINGS", '"android.speech.extra.BIASING_STRINGS"',
                         "The first 1,000 usable entries", "16 KiB of UTF-8", "80 characters",
                         "at most 4,000 entries", "the first 128 words", "at most 200 bytes",
                         "getInt(BIASING_STRINGS_MAX_COUNT, 0)", "never stored",
                         "never matched by sound"):
            self.assertIn(expected, guide)
        # Every recognition-service route hands the words to its own native job.
        self.assertIn("startListening(target, biasingWords,", service)
        self.assertIn("new FileRequest(target, biasingWords,", service)
        caller = self._method_body(service, "private void startListeningFromCallerAudio(")
        self.assertRegex(caller, r"startListeningFromAudioSource\([\s\S]*?\bbiasingWords\s*[,)]")
        # The words reach no log, diagnostic record, file or callback.
        sources = {path: path.read_text() for path in (ROOT / "src").glob("*.rs")}
        sources.update({path: path.read_text() for path in
                        (ROOT / "app/src/main/java/dev/notune/transcribe").glob("*.java")})
        for path, text in sources.items():
            for line in text.splitlines():
                if not re.search(r"biasing|request_terms", line, re.IGNORECASE):
                    continue
                for sink in ("Log.", "log::", "DiagnosticLog", "println", "troubleshooting",
                             "std::fs", "File::", "write(", "call_method", "putExtra", "Bundle"):
                    self.assertNotIn(sink, line, f"{path.name}: caller words must not reach {sink}")

    def test_caller_audio_sample_links_executable_lifecycle_contract(self):
        sample = self._caller_audio_sample()
        guide = GUIDE.read_text()
        core = ROOT / "docs/examples/CallerAudioSessionCore.java"
        lifecycle_test = ROOT / "tests/CallerAudioLifecycleTest.java"
        self.assertIn("examples/CallerAudioSessionCore.java", guide)
        self.assertTrue(core.exists())
        self.assertTrue(lifecycle_test.exists())
        for state in ("STREAMING", "WAITING_RESULT", "FAILURE_PENDING", "CANCELLED", "DESTROYED"):
            self.assertIn(state, sample)

    @staticmethod
    def _caller_audio_sample():
        guide = GUIDE.read_text()
        marker = "class CallerAudioSpeechSession("
        start = guide.index(marker)
        return guide[start:guide.index("```", start)]

    @staticmethod
    def _method_body(sample, signature):
        try:
            start = sample.index(signature)
        except ValueError as error:
            raise AssertionError(f"missing method: {signature}") from error
        brace = sample.index("{", start)
        depth = 0
        for index in range(brace, len(sample)):
            if sample[index] == "{":
                depth += 1
            elif sample[index] == "}":
                depth -= 1
                if depth == 0:
                    return sample[brace + 1:index]
        raise AssertionError(f"unclosed method: {signature}")

    def test_file_contracts_match_source_and_manifest(self):
        guide = GUIDE.read_text()
        service = SERVICE.read_text()
        manifest = MANIFEST.read_text()
        contract = (ROOT / "app/src/main/java/dev/notune/transcribe/FileTranscriptionContract.java").read_text()
        job = (ROOT / "app/src/main/java/dev/notune/transcribe/FileTranscription.java").read_text()
        native = (ROOT / "src/transcribe_file.rs").read_text()
        for name in ("app.offlinespeechtotext.extra.AUDIO_URI",
                     "app.offlinespeechtotext.extra.OUTPUT_URI",
                     "app.offlinespeechtotext.action.TRANSCRIBE_AUDIO"):
            self.assertIn(f'"{name}"', contract)
            self.assertIn(name, guide)
        self.assertIn('android:name="app.offlinespeechtotext.action.TRANSCRIBE_AUDIO"', manifest)
        self.assertIn("grantUriPermission", guide)
        self.assertIn("revokeUriPermission", guide)
        for code in ("ERROR_CLIENT", "ERROR_AUDIO", "ERROR_NO_MATCH", "ERROR_LANGUAGE_UNAVAILABLE",
                     "ERROR_SERVER", "RESULT_AUDIO_ERROR", "RESULT_NO_MATCH"):
            self.assertIn(code, guide)
        # The file session is attributed to the caller before any failure is delivered.
        body = self._method_body(
            service, "private void startListeningFromFile(")
        self.assertLess(body.index("attributeSessionToCaller(callback)"), body.index("safeError(file, rejection)"))
        checks = self._method_body(
            service, "private int fileRequestRejection(")
        self.assertIn("acceptRequest(", checks)
        self.assertIn("outputRequested && output == null", checks)
        # Admission and opening use the same parsed URIs. A rejected file cannot preempt a caller.
        start = self._method_body(service, "protected void onStartListening(")
        validation = start.index("fileRequestRejection(audio, output, outputRequested, callback, ambiguous)")
        preemption = start.index("if (rejection == 0) preemptFinishedCallerJob(")
        busy = start.index('refuseBusy("file",')
        open_file = start.index("startListeningFromFile(audio, output, callback, rejection, target,")
        self.assertLess(validation, preemption)
        self.assertLess(preemption, busy)
        self.assertLess(busy, open_file)
        # Provider calls stay off the recognition service's main thread.
        self.assertIn('new Thread(() -> request.open(audio, output)', body)
        # No interactive limit may end a file job.
        for interactive in ("MAX_INTERACTIVE_SESSION_MS", "MAX_SESSION_MS", "NO_SPEECH_TIMEOUT_MS",
                            "AutoStopDelay", "interactive_endpointing"):
            self.assertNotIn(interactive, job + native)
        self.assertIn("crate::file_audio::Buffer", native)
        # Generic binary shares are claimed by SEND only, never by Open with.
        view = manifest[manifest.index("android.intent.action.VIEW"):]
        view = view[:view.index("</intent-filter>")]
        self.assertNotIn("application/octet-stream", view)
        self.assertIn('android:mimeType="application/octet-stream"', manifest)
        # Result screen must not be singleTask, or results would not reach the caller.
        result_activity = manifest[manifest.index('android:name=".TranscribeAudioActivity"'):]
        result_activity = result_activity[:result_activity.index("</activity>")]
        self.assertNotIn("launchMode", result_activity)

    def test_manifest_supports_documented_entry_points_and_privacy_claim(self):
        readme = README.read_text()
        manifest = MANIFEST.read_text()
        self.assertIn("android.speech.action.RECOGNIZE_SPEECH", manifest)
        self.assertIn("android.speech.RecognitionService", manifest)
        self.assertIn("android.view.InputMethod", manifest)
        self.assertIn("android.permission.INTERNET", manifest)
        self.assertIn("makes no network request on launch", readme)


if __name__ == "__main__":
    unittest.main()
