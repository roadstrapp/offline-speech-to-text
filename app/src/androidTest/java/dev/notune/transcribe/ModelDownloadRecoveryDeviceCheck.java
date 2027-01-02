package dev.notune.transcribe;

import android.content.Context;
import android.os.Process;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the downloader and installer against bounded responses in isolated app storage. */
final class ModelDownloadRecoveryDeviceCheck {
    private static final String VALIDATION_PACKAGE = "app.offlinespeechtotext.validation";
    private static final String ROOT_NAME = "ostt-0430-download-recovery";
    private static final String INITIAL_MODEL = "download-fixture-previous.gguf";
    private static final String MODEL_ID = "download-recovery-fixture";
    private static final String MODEL_NAME = MODEL_ID + ".gguf";
    private static final String URL = "https://huggingface.co/example/fixture.gguf";
    private static final String ETAG = "\"ostt-0430-download-fixture\"";
    private static final int PREFIX_LENGTH = 96 * 1024;
    private static final byte[] MODEL = fixtureBytes();
    private static final byte[] PREVIOUS = "previous fixture model".getBytes(StandardCharsets.UTF_8);

    private ModelDownloadRecoveryDeviceCheck() {}

    static JSONObject run(Context context, String phase) throws Exception {
        require(VALIDATION_PACKAGE.equals(context.getPackageName()), "isolated package required");
        File parent = new File(context.getCacheDir(), ROOT_NAME);
        JSONObject evidence;
        switch (phase) {
            case "download-arm":
                removeFixture(parent);
                evidence = arm(new File(parent, "cold"));
                break;
            case "download-resume":
                try {
                    evidence = resume(new File(parent, "cold"));
                    runAutomaticRetry(new File(parent, "automatic"));
                    evidence.put("automatic_200_to_206", true);
                } finally {
                    removeFixture(parent);
                }
                break;
            default:
                throw new IllegalArgumentException("Unknown download fixture phase " + phase);
        }
        return evidence.put("version", 1).put("phase", phase).put("status", "PASS")
                .put("pid", Process.myPid());
    }

    private static JSONObject arm(File root) throws Exception {
        seedPrevious(root);
        ModelDescriptor descriptor = descriptor();
        String before = active(root);
        ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        Transfer response = new Transfer(HttpURLConnection.HTTP_OK, prefix());
        ScriptedResponses script = new ScriptedResponses(response);
        Outcome outcome = new Outcome(bytes -> {
            if (bytes == PREFIX_LENGTH) handle.interrupt();
        });
        ModelDownloadTask.runForTest(root, descriptor, outcome, handle, script);
        require(outcome.installed == null && outcome.terminalCalls == 1
                        && "Download interrupted. Tap Download to resume.".equals(outcome.failure),
                "the first response did not interrupt at the requested offset");
        require(script.requests == 1 && response.disconnected && response.bytesRead == PREFIX_LENGTH,
                "a stopped response should make one bounded request");
        require(before.equals(active(root)) && !installed(root).exists(), "partial data must not activate");
        verifyPrevious(root);
        byte[] staged = stagedPrefix(root);
        return new JSONObject().put("part_bytes", staged.length).put("total_bytes", MODEL.length)
                .put("prefix_sha256", digest(staged)).put("fixture_sha256", descriptor.sha256)
                .put("terminal", "interrupted").put("response_status", response.getResponseCode())
                .put("active_before", before).put("active_after", active(root))
                .put("staged", true).put("etag", validator(root));
    }

    private static JSONObject resume(File root) throws Exception {
        ModelDescriptor descriptor = descriptor();
        String before = active(root);
        require(INITIAL_MODEL.equals(before) && !installed(root).exists(), "cold start lost the previous model");
        verifyPrevious(root);
        byte[] staged = stagedPrefix(root);
        Transfer response = new Transfer(HttpURLConnection.HTTP_PARTIAL, suffix());
        ScriptedResponses script = new ScriptedResponses(response);
        Outcome outcome = new Outcome(ignored -> {});
        ModelDownloadTask.runForTest(root, descriptor, outcome, new AtomicBoolean(), script);
        require(script.requests == 1, "cold resume made more than one request");
        verifySuffixRequest(response);
        String installedSha = verifyInstalled(root, descriptor, outcome);
        JSONArray requests = new JSONArray().put(new JSONObject()
                .put("range", response.range).put("if_range", response.ifRange));
        return new JSONObject().put("staged_prefix_sha256", digest(staged)).put("requests", requests)
                .put("response_status", response.getResponseCode()).put("received_bytes", response.bytesRead)
                .put("installed_sha256", installedSha).put("active_before", before)
                .put("active_after", active(root)).put("expected_model", MODEL_NAME)
                .put("activated_verified", true).put("staging_absent", true);
    }

    private static void runAutomaticRetry(File root) throws Exception {
        seedPrevious(root);
        ModelDescriptor descriptor = descriptor();
        Transfer first = new Transfer(HttpURLConnection.HTTP_OK, prefix());
        Transfer resumed = new Transfer(HttpURLConnection.HTTP_PARTIAL, suffix());
        ScriptedResponses script = new ScriptedResponses(first, resumed);
        Outcome outcome = new Outcome(ignored -> {});
        ModelDownloadTask.runForTest(root, descriptor, outcome, new AtomicBoolean(), url -> {
            if (script.requests == 1) {
                require(INITIAL_MODEL.equals(active(root)) && !installed(root).exists(),
                        "the partial model became active before the automatic retry");
                stagedPrefix(root);
            }
            return script.open(url);
        });
        require(script.requests == 2 && first.range == null && first.ifRange == null
                && first.bytesRead == PREFIX_LENGTH && first.disconnected,
                "the automatic retry must follow one short initial response");
        verifySuffixRequest(resumed);
        verifyInstalled(root, descriptor, outcome);
    }

    private static String verifyInstalled(File root, ModelDescriptor descriptor, Outcome outcome) throws Exception {
        require(MODEL_NAME.equals(outcome.installed) && outcome.failure == null && outcome.terminalCalls == 1,
                "the download did not report one successful installation");
        require(MODEL_NAME.equals(active(root)) && VerifiedModelProvenance.isVerified(root, installed(root), descriptor),
                "the newly active model lacks verification provenance");
        String installedSha = digest(Files.readAllBytes(installed(root).toPath()));
        require(descriptor.sha256.equals(installedSha), "installed bytes do not match the pinned digest");
        require(!stage(root, ".part").exists() && !stage(root, ".validator").exists()
                && !stage(root, ".part.replacement.part").exists(), "installation left stale staged data");
        verifyPrevious(root);
        return installedSha;
    }

    private static void verifySuffixRequest(Transfer response) throws IOException {
        require(("bytes=" + PREFIX_LENGTH + "-").equals(response.range) && ETAG.equals(response.ifRange)
                && response.bytesRead == MODEL.length - PREFIX_LENGTH && response.disconnected,
                "the retry did not read exactly the validator-bound suffix");
    }

    private static byte[] stagedPrefix(File root) throws IOException {
        byte[] staged = Files.readAllBytes(stage(root, ".part").toPath());
        require(Arrays.equals(prefix(), staged) && ETAG.equals(validator(root)), "staged prefix or validator changed");
        return staged;
    }

    private static void seedPrevious(File root) throws IOException {
        File models = new File(root, "models");
        Files.createDirectories(models.toPath());
        Files.write(new File(models, INITIAL_MODEL).toPath(), PREVIOUS);
        ImportedModelSelection.activate(root, INITIAL_MODEL);
    }

    private static void verifyPrevious(File root) throws IOException {
        byte[] previous = Files.readAllBytes(new File(root, "models/" + INITIAL_MODEL).toPath());
        require(Arrays.equals(PREVIOUS, previous), "the previous installed model changed");
    }

    private static String active(File root) throws IOException {
        return readText(new File(root, ImportedModelSelection.ACTIVE_MODEL_FILE));
    }

    private static String validator(File root) throws IOException {
        return readText(stage(root, ".validator"));
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static File stage(File root, String extension) {
        return new File(root, "models/.downloads/" + MODEL_ID + extension);
    }

    private static File installed(File root) {
        return new File(root, "models/" + MODEL_NAME);
    }

    private static void removeFixture(File root) throws IOException {
        if (!root.exists()) return;
        Path[] paths;
        try (Stream<Path> walk = Files.walk(root.toPath())) {
            paths = walk.sorted(Comparator.reverseOrder()).toArray(Path[]::new);
        }
        for (Path path : paths) Files.delete(path);
    }

    private static ModelDescriptor descriptor() throws Exception {
        return new ModelDescriptor(MODEL_ID, "Download fixture", "test", "test", MODEL_NAME,
                MODEL.length, digest(MODEL), URL,
                "https://huggingface.co/example", "test", "https://example.invalid/license",
                Collections.singleton("arm64-v8a"), false, false, Collections.singleton("en"),
                ModelDescriptor.Capability.SUPPORTED, ModelDescriptor.Capability.UNSUPPORTED,
                ModelDescriptor.Capability.UNKNOWN, ModelDescriptor.Capability.UNKNOWN,
                1, MODEL.length, ModelDescriptor.Provenance.EXACT_PINNED);
    }

    private static byte[] fixtureBytes() {
        byte[] bytes = new byte[256 * 1024];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 31 + (i >>> 8));
        return bytes;
    }

    private static byte[] prefix() { return Arrays.copyOf(MODEL, PREFIX_LENGTH); }

    private static byte[] suffix() { return Arrays.copyOfRange(MODEL, PREFIX_LENGTH, MODEL.length); }

    private static String digest(byte[] bytes) throws Exception {
        StringBuilder value = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            value.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return value.toString();
    }

    private static void require(boolean condition, String reason) throws IOException {
        if (!condition) throw new IOException(reason);
    }

    private static final class Outcome implements ModelDownloadTask.Listener {
        final LongConsumer progress;
        String installed;
        String failure;
        int terminalCalls;

        Outcome(LongConsumer progress) { this.progress = progress; }
        @Override public void onStarted(ModelDownloadTask.Handle handle) {}
        @Override public void onProgress(long downloaded, long total) { progress.accept(downloaded); }
        @Override public void onComplete(String name) { installed = name; terminalCalls++; }
        @Override public void onFailure(String reason) { failure = reason; terminalCalls++; }
    }

    private static final class ScriptedResponses implements ModelDownloadTask.ConnectionFactory {
        final ArrayDeque<Transfer> responses;
        int requests;

        ScriptedResponses(Transfer... responses) { this.responses = new ArrayDeque<>(Arrays.asList(responses)); }

        @Override public HttpURLConnection open(URL url) throws IOException {
            requests++;
            Transfer response = responses.poll();
            require(response != null && URL.equals(url.toExternalForm()), "unexpected fixture request");
            return response;
        }
    }

    private static final class Transfer extends HttpURLConnection {
        final int status;
        final byte[] bytes;
        String range;
        String ifRange;
        int bytesRead;
        boolean disconnected;

        Transfer(int status, byte[] bytes) throws IOException {
            super(new URL(ModelDownloadRecoveryDeviceCheck.URL));
            this.status = status;
            this.bytes = bytes;
        }

        @Override public int getResponseCode() { return status; }
        @Override public String getHeaderField(String name) {
            if ("ETag".equals(name)) return ETAG;
            if ("Content-Range".equals(name) && status == HTTP_PARTIAL) {
                return "bytes " + PREFIX_LENGTH + "-" + (MODEL.length - 1) + "/" + MODEL.length;
            }
            return null;
        }
        @Override public void setRequestProperty(String name, String value) {
            if ("Range".equals(name)) range = value;
            if ("If-Range".equals(name)) ifRange = value;
        }
        @Override public InputStream getInputStream() {
            return new ByteArrayInputStream(bytes) {
                @Override public synchronized int read(byte[] target, int offset, int length) {
                    int count = super.read(target, offset, length);
                    if (count > 0) bytesRead += count;
                    return count;
                }
            };
        }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
    }
}
