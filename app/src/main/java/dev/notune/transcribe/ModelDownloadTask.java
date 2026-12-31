package dev.notune.transcribe;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicit-tap-only HTTPS model downloader with safe resume and exact verification. */
final class ModelDownloadTask {
    private static final long STAGING_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000;
    private static final int RANGE_NOT_SATISFIABLE = 416;

    private static final class InterruptedResponse extends IOException {
        InterruptedResponse(IOException cause) { super(cause); }
    }

    interface ConnectionFactory {
        HttpURLConnection open(URL url) throws IOException;
    }

    private static final ConnectionFactory NETWORK = url ->
            (HttpURLConnection) url.openConnection();

    interface Listener {
        void onStarted(Handle handle);
        void onProgress(long downloaded, long total);
        void onComplete(String installedName);
        void onFailure(String reason);
    }

    static final class Handle {
        private final AtomicBoolean cancelled;
        private final AtomicBoolean interrupted = new AtomicBoolean(false);
        Handle(AtomicBoolean cancelled) { this.cancelled = cancelled; }
        void cancel() { cancelled.set(true); }
        void interrupt() { interrupted.set(true); }
        boolean isStopped() { return cancelled.get() || interrupted.get(); }
        boolean isCancelled() { return cancelled.get(); }
    }

    private ModelDownloadTask() {}

    static Handle start(File filesDir, ModelDescriptor descriptor, Listener listener) {
        Handle handle = new Handle(new AtomicBoolean(false));
        start(filesDir, descriptor, listener, handle);
        return handle;
    }

    static void start(File filesDir, ModelDescriptor descriptor, Listener listener, Handle handle) {
        listener.onStarted(handle);
        new Thread(() -> run(filesDir, descriptor, listener, handle, NETWORK),
                "model-download").start();
    }

    private static void run(File filesDir, ModelDescriptor descriptor, Listener listener,
                            Handle handle, ConnectionFactory connections) {
        if (!descriptor.isVerifiedDownload()) {
            listener.onFailure("This model is not approved for automatic download.");
            return;
        }
        File downloads = new File(new File(filesDir, "models"), ".downloads");
        if (!downloads.isDirectory() && !downloads.mkdirs()) {
            listener.onFailure("Private model storage is unavailable.");
            return;
        }
        File part = new File(downloads, descriptor.id + ".part");
        File validatorFile = new File(downloads, descriptor.id + ".validator");
        File lockFile = new File(downloads, "download.lock");
        try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
             FileChannel lockChannel = lockAccess.getChannel();
             FileLock downloadLock = tryExclusiveLock(lockChannel)) {
            if (downloadLock == null) {
                throw new IOException("Another model download is already running.");
            }
            try {
                sweepStaleDownloads(filesDir, System.currentTimeMillis());
                checkStopped(handle);
                if (ModelInstaller.hasInstalledPackBytes(filesDir, descriptor)) {
                    listener.onProgress(descriptor.byteSize, descriptor.byteSize);
                    String installed = ModelInstaller.resumeInstalledPack(filesDir, descriptor, handle::isStopped);
                    clearValidator(validatorFile);
                    listener.onComplete(installed);
                    return;
                }
                Files.deleteIfExists(replacementPart(part).toPath());
                if (filesDir.getUsableSpace() < descriptor.minimumFreeBytes - part.length()) {
                    throw new IOException("Not enough free storage for this model.");
                }
                checkStopped(handle);
                try {
                    download(descriptor, part, validatorFile, listener, handle, connections);
                } catch (InterruptedResponse error) {
                    if (descriptor.auxiliary) throw error;
                    checkStopped(handle);
                    download(descriptor, part, validatorFile, listener, handle, connections);
                }
                checkStopped(handle);
                String digest = sha256(part, handle);
                if (!ModelDownloadPolicy.acceptArtifact(part.length(), digest, descriptor)) {
                    Files.deleteIfExists(part.toPath());
                    Files.deleteIfExists(validatorFile.toPath());
                    throw new IOException("Downloaded file failed integrity verification.");
                }
                String installed = ModelInstaller.installVerified(
                        filesDir, part, descriptor, handle::isStopped);
                clearValidator(validatorFile);
                listener.onComplete(installed);
            } catch (IOException | RuntimeException error) {
                Exception reported = error;
                if (handle.isCancelled()) {
                    reported = new IOException("Download cancelled.");
                    try {
                        discardStagedDownload(filesDir, descriptor);
                    } catch (IOException cleanupError) {
                        reported = cleanupError;
                    }
                } else if (handle.isStopped()) {
                    reported = new IOException("Download interrupted. Tap Download to resume.");
                } else if (error.getMessage() != null
                        && error.getMessage().startsWith("Download exceeded")) {
                    try {
                        discardStagedDownload(filesDir, descriptor);
                        reported = new IOException(
                                "Downloaded file failed integrity verification.");
                    } catch (IOException cleanupError) {
                        reported = cleanupError;
                    }
                }
                listener.onFailure(safeReason(reported));
            }
        } catch (IOException | RuntimeException error) {
            // Lock acquisition failed, so this invocation must never touch shared staging.
            Exception reported = handle.isCancelled()
                    ? new IOException("Download cancelled.")
                    : handle.isStopped()
                    ? new IOException("Download interrupted. Tap Download to resume.") : error;
            listener.onFailure(safeReason(reported));
        }
    }

    private static void clearValidator(File validator) {
        try {
            Files.deleteIfExists(validator.toPath());
        } catch (IOException ignoredCleanup) {
            // Activation succeeded. The stale staging sweep can remove this file.
        }
    }

    static void runForTest(File filesDir, ModelDescriptor descriptor, Listener listener,
                           AtomicBoolean cancelled, ConnectionFactory connections) {
        run(filesDir, descriptor, listener, new Handle(cancelled), connections);
    }

    static void runForTest(File filesDir, ModelDescriptor descriptor, Listener listener,
                           Handle handle, ConnectionFactory connections) {
        run(filesDir, descriptor, listener, handle, connections);
    }

    private static void checkStopped(Handle handle) throws IOException {
        if (handle.isStopped()) throw new IOException("Download cancelled.");
    }

    static void discardStagedDownload(File filesDir, ModelDescriptor descriptor)
            throws IOException {
        File downloads = new File(new File(filesDir, "models"), ".downloads");
        File part = new File(downloads, descriptor.id + ".part");
        Files.deleteIfExists(part.toPath());
        Files.deleteIfExists(replacementPart(part).toPath());
        Files.deleteIfExists(new File(downloads, descriptor.id + ".validator").toPath());
        PackSetup.forget(filesDir, descriptor);
    }

    private static File replacementPart(File part) {
        return new File(part.getPath() + ".replacement.part");
    }

    static void sweepStaleDownloads(File filesDir, long nowMillis) throws IOException {
        File downloads = new File(new File(filesDir, "models"), ".downloads");
        File[] staged = downloads.listFiles(file -> file.isFile()
                && (file.getName().endsWith(".part")
                    || file.getName().endsWith(".validator")
                    || file.getName().endsWith(".language")));
        if (staged == null) return;
        for (File file : staged) {
            long modified = file.lastModified();
            if (modified > 0 && nowMillis - modified > STAGING_MAX_AGE_MILLIS) {
                Files.deleteIfExists(file.toPath());
            }
        }
    }

    private static FileLock tryExclusiveLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException alreadyHeld) {
            return null;
        }
    }

    private static void download(ModelDescriptor descriptor, File part, File validatorFile,
                                 Listener listener, Handle handle,
                                 ConnectionFactory connections) throws IOException {
        long existing = part.isFile() ? part.length() : 0;
        if (existing >= descriptor.byteSize) {
            if (existing == descriptor.byteSize) return;
            Files.deleteIfExists(part.toPath());
            Files.deleteIfExists(validatorFile.toPath());
            existing = 0;
        }
        String savedValidator = validatorFile.isFile()
                ? new String(Files.readAllBytes(validatorFile.toPath()),
                    StandardCharsets.UTF_8).trim() : "";
        long offset = savedValidator.isEmpty() ? 0 : existing;
        HttpURLConnection connection = openHttps(
                descriptor.downloadUrl, offset, savedValidator, handle, connections);
        try {
            int response = connection.getResponseCode();
            String responseValidator = validator(connection);
            boolean append = ModelDownloadPolicy.resumeAction(offset, response,
                    connection.getHeaderField("Content-Range"), savedValidator, responseValidator)
                    == ModelDownloadPolicy.ResumeAction.APPEND;
            if (!append && offset > 0 && (response == HttpURLConnection.HTTP_PARTIAL
                    || response == RANGE_NOT_SATISFIABLE)) {
                connection.disconnect();
                connection = null;
                connection = openHttps(descriptor.downloadUrl, 0, "", handle, connections);
                response = connection.getResponseCode();
                responseValidator = validator(connection);
            }
            if (!append && response != HttpURLConnection.HTTP_OK) {
                throw new IOException("Download server returned " + response + ".");
            }
            checkStopped(handle);
            receiveBody(connection, descriptor, part, validatorFile, append ? offset : 0,
                    savedValidator, responseValidator, listener, handle);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void receiveBody(HttpURLConnection connection, ModelDescriptor descriptor,
                                    File part, File validatorFile, long offset, String savedValidator,
                                    String validator, Listener listener, Handle handle) throws IOException {
        BufferedInputStream body;
        try {
            body = new BufferedInputStream(connection.getInputStream());
        } catch (IOException error) {
            throw new InterruptedResponse(error);
        }
        InterruptedResponse readFailure = null;
        try (BufferedInputStream input = body) {
            checkStopped(handle);
            byte[] buffer = new byte[1024 * 1024];
            long downloaded = offset;
            long staged = part.length();
            if (offset == 0 && staged > 0 && !descriptor.auxiliary) {
                boolean replaced = alignReplacementPrefix(input, part, validatorFile, staged,
                        buffer, handle);
                if (replaced || !validator.equals(savedValidator)) saveValidator(validatorFile, validator);
                downloaded = staged;
            }
            checkStopped(handle);
            int read = readBody(input, buffer, buffer.length);
            checkStopped(handle);
            if (read <= 0 && !descriptor.auxiliary) throw new InterruptedResponse(null);

            boolean append = downloaded > 0;
            // A new response validator must never describe bytes from the old prefix.
            if (!append) Files.deleteIfExists(validatorFile.toPath());
            try (FileOutputStream file = new FileOutputStream(part, append);
                 BufferedOutputStream output = new BufferedOutputStream(file, 1024 * 1024)) {
                if (!append) saveValidator(validatorFile, validator);
                while (read != -1) {
                    downloaded += read;
                    if (downloaded > descriptor.byteSize) {
                        throw new IOException("Download exceeded the expected size.");
                    }
                    output.write(buffer, 0, read);
                    listener.onProgress(downloaded, descriptor.byteSize);
                    checkStopped(handle);
                    try {
                        read = readBody(input, buffer, buffer.length);
                    } catch (InterruptedResponse error) {
                        readFailure = error;
                        break;
                    }
                    if (read != -1) checkStopped(handle);
                }
                output.flush();
                file.getChannel().force(true);
            }
            if (readFailure != null) throw readFailure;
            if (!descriptor.auxiliary && downloaded < descriptor.byteSize) throw new InterruptedResponse(null);
        }
    }

    private static int readBody(BufferedInputStream input, byte[] buffer, int length) throws InterruptedResponse {
        try {
            return input.read(buffer, 0, length);
        } catch (IOException error) {
            throw new InterruptedResponse(error);
        }
    }

    private static int readPrefix(BufferedInputStream input, byte[] buffer, long remaining,
                                  Handle handle) throws IOException {
        checkStopped(handle);
        int read = readBody(input, buffer, (int) Math.min(buffer.length, remaining));
        checkStopped(handle);
        if (read <= 0) throw new InterruptedResponse(null);
        return read;
    }

    private static boolean alignReplacementPrefix(BufferedInputStream input, File part,
                                                  File validatorFile, long length, byte[] buffer,
                                                  Handle handle) throws IOException {
        byte[] existing = new byte[64 * 1024];
        long matched = 0;
        int mismatched = 0;
        try (DataInputStream staged = new DataInputStream(new FileInputStream(part))) {
            while (matched < length) {
                int read = readPrefix(input, buffer, Math.min(existing.length, length - matched), handle);
                staged.readFully(existing, 0, read);
                if (!sameBytes(existing, buffer, read)) {
                    mismatched = read;
                    break;
                }
                matched += read;
            }
        }
        if (mismatched == 0) return false;
        replacePrefix(input, part, validatorFile, length, matched, buffer, mismatched, existing, handle);
        return true;
    }

    private static boolean sameBytes(byte[] left, byte[] right, int length) {
        for (int i = 0; i < length; i++) {
            if (left[i] != right[i]) return false;
        }
        return true;
    }

    private static void replacePrefix(BufferedInputStream input, File part, File validatorFile,
                                      long length, long matched, byte[] buffer, int mismatched,
                                      byte[] existing, Handle handle) throws IOException {
        if (part.getUsableSpace() < length) throw new IOException("Not enough free storage for this model.");
        File replacement = replacementPart(part);
        try {
            try (FileOutputStream output = new FileOutputStream(replacement);
                 DataInputStream staged = new DataInputStream(new FileInputStream(part))) {
                for (long copied = 0; copied < matched;) {
                    checkStopped(handle);
                    int count = (int) Math.min(existing.length, matched - copied);
                    staged.readFully(existing, 0, count);
                    output.write(existing, 0, count);
                    copied += count;
                }
                output.write(buffer, 0, mismatched);
                for (long copied = matched + mismatched; copied < length;) {
                    int count = readPrefix(input, buffer, length - copied, handle);
                    output.write(buffer, 0, count);
                    copied += count;
                }
                output.getChannel().force(true);
            }
            checkStopped(handle);
            // A crash between publishing the bytes and their validator must force a full response.
            byte[] previousValidator = validatorFile.isFile() ? Files.readAllBytes(validatorFile.toPath()) : null;
            Files.deleteIfExists(validatorFile.toPath());
            try {
                Files.move(replacement.toPath(), part.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException error) {
                if (previousValidator != null && replacement.isFile()) {
                    try {
                        Files.write(validatorFile.toPath(), previousValidator);
                    } catch (IOException restoreError) {
                        error.addSuppressed(restoreError);
                    }
                }
                throw error;
            }
        } finally {
            Files.deleteIfExists(replacement.toPath());
        }
    }

    private static void saveValidator(File validatorFile, String validator) throws IOException {
        if (validator.isEmpty()) {
            Files.deleteIfExists(validatorFile.toPath());
            return;
        }
        try (FileOutputStream output = new FileOutputStream(validatorFile)) {
            output.write(validator.getBytes(StandardCharsets.UTF_8));
            output.getChannel().force(true);
        }
    }

    private static String safeReason(Exception error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        if (PackSetup.LANGUAGES_CHANGED.equals(message)) return message;
        for (String safePrefix : new String[] {
                "Not enough free storage", "Download cancelled", "Download interrupted", "Another model download",
                "Downloaded file failed integrity", "Download server returned",
                "Download host is not trusted", "Too many download redirects",
                "A different model already uses this filename"
        }) {
            if (message.startsWith(safePrefix)) return message;
        }
        return "Network or storage error. Tap Download to retry.";
    }

    private static HttpURLConnection openHttps(String url, long offset, String validator,
                                               Handle handle, ConnectionFactory connections)
            throws IOException {
        URL current = new URL(url);
        for (int redirects = 0; redirects <= 5; redirects++) {
            checkStopped(handle);
            requireAllowedHttps(current);
            HttpURLConnection connection = connections.open(current);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(20_000);
            connection.setReadTimeout(30_000);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) {
                connection.setRequestProperty("Range", "bytes=" + offset + "-");
                if (!validator.isEmpty()) connection.setRequestProperty("If-Range", validator);
            }
            int code;
            try {
                code = connection.getResponseCode();
            } catch (IOException error) {
                connection.disconnect();
                throw error;
            }
            if (code < 300 || code > 399) return connection;
            String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (location == null) throw new IOException("Download redirect was invalid.");
            current = new URL(current, location);
        }
        throw new IOException("Too many download redirects.");
    }

    static void requireAllowedHttps(URL url) throws IOException {
        String host = url.getHost().toLowerCase(Locale.ROOT);
        // Blossom serves content-addressed files (the AI cleanup pack) through its media hosts.
        boolean allowed = host.equals("huggingface.co") || host.endsWith(".huggingface.co")
                || host.equals("hf.co") || host.endsWith(".hf.co")
                || host.equals("blossom.primal.net") || host.equals("r2a.primal.net")
                || host.equals("media.primal.net");
        if (!"https".equalsIgnoreCase(url.getProtocol()) || !allowed) {
            throw new IOException("Download host is not trusted.");
        }
    }

    private static String validator(HttpURLConnection connection) {
        String etag = connection.getHeaderField("ETag");
        if (etag != null && !etag.trim().isEmpty()) return etag.trim();
        String modified = connection.getHeaderField("Last-Modified");
        return modified == null ? "" : modified.trim();
    }

    private static String sha256(File file, Handle handle) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[1024 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    checkStopped(handle);
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest.digest()) {
                result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 is unavailable.", impossible);
        }
    }
}
