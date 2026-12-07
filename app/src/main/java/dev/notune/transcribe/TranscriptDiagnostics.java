package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Separate, opt-in, one-hour-bounded transcript stage diagnostics store.
 * Independent of {@code DiagnosticLog}; Java 8-compatible with no external deps.
 */
public final class TranscriptDiagnostics {
    public static final long LEASE_DURATION_MS = 60L * 60L * 1000L;
    public static final long MAX_BYTES = 256L * 1024L;
    public static final int MAX_FIELD_UTF8_BYTES = 4096;

    static final long COMPACT_TO_BYTES = 192L * 1024L;
    static final int MAX_MODEL_UTF8_BYTES = 128;
    static final int MAX_LANG_UTF8_BYTES = 32;
    static final int QUEUE_CAPACITY = 16;
    static final String LEASE_FILE = "transcript_diagnostics_lease";
    static final String LOG_FILE = "transcript_diagnostics.jsonl";
    static final String LOCK_FILE = ".transcript_diagnostics.lock";

    private static final byte[] LEASE_MAGIC = {'T', 'D', 'L', '2'};
    private static final int TOKEN_BYTES = 16;
    private static final int LEASE_BYTES = LEASE_MAGIC.length + Integer.BYTES + Long.BYTES + Long.BYTES + TOKEN_BYTES;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ReentrantLock PROCESS_LOCK = new ReentrantLock();
    private static final Object QUEUE_MONITOR = new Object();
    private static final ArrayDeque<PendingRecord> QUEUE = new ArrayDeque<>(QUEUE_CAPACITY);
    private static final ThreadPoolExecutor WORKER = createWorker();
    private static boolean drainScheduled;

    private static volatile BootClock clock;

    // Android supplies the elapsed realtime clock and boot count in every process.
    // Missing boot identity must fail closed, never fall back to wall-clock time.
    static void configureClock(int bootCount, java.util.function.LongSupplier elapsed) {
        clock = bootCount < 0 ? null : new BootClock(bootCount, elapsed);
    }

    private static final class BootClock {
        final int bootCount;
        final java.util.function.LongSupplier elapsed;

        BootClock(int bootCount, java.util.function.LongSupplier elapsed) {
            this.bootCount = bootCount;
            this.elapsed = elapsed;
        }
    }

    private TranscriptDiagnostics() {}

    public static String captureToken(File filesDir) {
        if (filesDir == null) return null;
        File lease = leaseFile(filesDir);
        if (!lease.isFile()) return null;
        try {
            byte[] bytes = readExactLeaseBytes(lease);
            String token = bytes == null ? null : parseValidToken(bytes);
            if (token != null) return token;
            revokeInvalidLease(filesDir);
        } catch (NoSuchFileException ignored) {
            return null;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        return null;
    }

    public static void enable(File filesDir) throws IOException {
        ensureDirectory(filesDir);
        withLock(filesDir, () -> {
            BootClock activeClock = clock;
            if (activeClock == null) throw new IOException("Boot clock unavailable");
            long now = activeClock.elapsed.getAsLong();
            long expires = now + LEASE_DURATION_MS;
            if (now <= 0L || expires <= now) {
                throw new IOException("Invalid system clock");
            }
            byte[] tokenBytes = generateFreshTokenBytes(leaseFile(filesDir));
            byte[] leaseData = encodeLease(activeClock.bootCount, now, expires, tokenBytes);
            File temp = new File(filesDir, LEASE_FILE + ".tmp");
            try {
                Files.write(temp.toPath(), leaseData);
                Files.deleteIfExists(logFile(filesDir).toPath());
                Files.deleteIfExists(new File(filesDir, LOG_FILE + ".tmp").toPath());
                replaceAtomic(temp, leaseFile(filesDir));
            } catch (IOException e) {
                Files.deleteIfExists(leaseFile(filesDir).toPath());
                throw e;
            } finally {
                Files.deleteIfExists(temp.toPath());
            }
        });
    }

    public static void stop(File filesDir) throws IOException {
        Objects.requireNonNull(filesDir, "filesDir");
        if (!filesDir.isDirectory()) return;
        withLock(filesDir, () -> {
            Files.deleteIfExists(leaseFile(filesDir).toPath());
            Files.deleteIfExists(new File(filesDir, LOG_FILE + ".tmp").toPath());
            Files.deleteIfExists(new File(filesDir, LEASE_FILE + ".tmp").toPath());
        });
    }

    public static void clear(File filesDir) throws IOException {
        Objects.requireNonNull(filesDir, "filesDir");
        if (!filesDir.isDirectory()) return;
        withLock(filesDir, () -> {
            Files.deleteIfExists(leaseFile(filesDir).toPath());
            Files.deleteIfExists(logFile(filesDir).toPath());
            Files.deleteIfExists(new File(filesDir, LEASE_FILE + ".tmp").toPath());
            Files.deleteIfExists(new File(filesDir, LOG_FILE + ".tmp").toPath());
        });
    }

    public static byte[] snapshot(File filesDir) throws IOException {
        Objects.requireNonNull(filesDir, "filesDir");
        if (!filesDir.isDirectory()) return new byte[0];
        byte[][] out = new byte[][] {new byte[0]};
        withLock(filesDir, () -> {
            // Only the canonical file is committed. Discard a crashed rotation sidecar.
            Files.deleteIfExists(new File(filesDir, LOG_FILE + ".tmp").toPath());
            File target = logFile(filesDir);
            if (!target.isFile()) return;
            try (FileChannel ch = FileChannel.open(target.toPath(), StandardOpenOption.READ)) {
                long size = ch.size();
                if (size <= 0L) return;
                int toRead = (int) Math.min(size, MAX_BYTES);
                long offset = size - toRead;
                if (offset > 0L) ch.position(offset);
                byte[] buf = new byte[toRead];
                int total = readFully(ch, buf);
                if (total < toRead) buf = Arrays.copyOf(buf, total);
                int end = buf.length;
                while (end > 0 && buf[end - 1] != '\n') end--;
                buf = Arrays.copyOf(buf, end);
                if (offset > 0L) {
                    int start = 0;
                    while (start < buf.length && buf[start] != '\n') start++;
                    if (start < buf.length) start++;
                    out[0] = Arrays.copyOfRange(buf, start, buf.length);
                } else {
                    out[0] = buf;
                }
            }
        });
        return out[0];
    }

    public static void enqueue(
            File filesDir,
            String token,
            long sessionId,
            String model,
            String outputLanguage,
            int corrections,
            int preferred,
            int requestTerms,
            int vocabulary,
            String raw,
            String afterCorrections,
            String afterPreferred,
            String afterRequest,
            String result) {
        try {
            if (filesDir == null || !isValidTokenSyntax(token) || !leaseFile(filesDir).isFile()) {
                return;
            }
            byte[] line = formatRecord(
                    System.currentTimeMillis(), sessionId, model, outputLanguage,
                    corrections, preferred, requestTerms, vocabulary,
                    raw, afterCorrections, afterPreferred, afterRequest, result);
            if (line.length == 0 || line.length > MAX_BYTES) return;
            boolean needSchedule = false;
            synchronized (QUEUE_MONITOR) {
                if (QUEUE.size() >= QUEUE_CAPACITY) return;
                QUEUE.addLast(new PendingRecord(filesDir, token, line));
                if (!drainScheduled) {
                    drainScheduled = true;
                    needSchedule = true;
                }
            }
            if (needSchedule) scheduleDrain();
        } catch (RuntimeException ignored) {
            // Never log errors or transcript content, and never affect caller behavior.
        }
    }

    public static boolean awaitIdleForTest(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        synchronized (QUEUE_MONITOR) {
            while (drainScheduled || !QUEUE.isEmpty()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) return false;
                try {
                    QUEUE_MONITOR.wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    static boolean validLease(long started, long expires, long now) {
        return started > 0L
                && expires > started
                && (expires - started) == LEASE_DURATION_MS
                && now >= started
                && now < expires;
    }

    static byte[] encodeLease(int bootCount, long started, long expires, byte[] tokenBytes) {
        ByteBuffer buf = ByteBuffer.allocate(LEASE_BYTES);
        buf.put(LEASE_MAGIC);
        buf.putInt(bootCount);
        buf.putLong(started);
        buf.putLong(expires);
        buf.put(tokenBytes, 0, TOKEN_BYTES);
        return buf.array();
    }

    private static void scheduleDrain() {
        try {
            WORKER.execute(TranscriptDiagnostics::drainQueue);
        } catch (RuntimeException ignored) {
            synchronized (QUEUE_MONITOR) {
                QUEUE.clear();
                drainScheduled = false;
                QUEUE_MONITOR.notifyAll();
            }
        }
    }

    private static void drainQueue() {
        boolean finished = false;
        try {
            while (true) {
                PendingRecord next;
                synchronized (QUEUE_MONITOR) {
                    next = QUEUE.pollFirst();
                    if (next == null) {
                        drainScheduled = false;
                        finished = true;
                        QUEUE_MONITOR.notifyAll();
                        return;
                    }
                }
                commit(next);
            }
        } finally {
            if (!finished) {
                boolean reschedule;
                synchronized (QUEUE_MONITOR) {
                    reschedule = !QUEUE.isEmpty();
                    if (!reschedule) {
                        drainScheduled = false;
                        QUEUE_MONITOR.notifyAll();
                    }
                }
                if (reschedule) scheduleDrain();
            }
        }
    }

    private static void commit(PendingRecord record) {
        try {
            if (!record.filesDir.isDirectory()) return;
            withLock(record.filesDir, () -> {
                String active = readActiveTokenLocked(record.filesDir);
                if (active == null || !MessageDigest.isEqual(
                        active.getBytes(StandardCharsets.UTF_8),
                        record.token.getBytes(StandardCharsets.UTF_8))) {
                    return;
                }
                appendOrRotateLocked(record.filesDir, record.line);
            });
        } catch (IOException | RuntimeException ignored) {
            // Diagnostics must fail silently without logging errors or content.
        }
    }

    private static void appendOrRotateLocked(File filesDir, byte[] line) throws IOException {
        if (line.length == 0 || line.length > MAX_BYTES) return;
        Files.deleteIfExists(new File(filesDir, LOG_FILE + ".tmp").toPath());
        File target = logFile(filesDir);
        long existingSize = target.isFile() ? target.length() : 0L;
        if (existingSize + line.length <= MAX_BYTES) {
            try (FileChannel ch = FileChannel.open(target.toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                if (existingSize > 0) {
                    ByteBuffer last = ByteBuffer.allocate(1);
                    ch.read(last, existingSize - 1);
                    if (last.array()[0] != '\n') {
                        byte[] contents = new byte[(int) existingSize];
                        int end = readFully(ch, contents);
                        while (end > 0 && contents[end - 1] != '\n') end--;
                        ch.truncate(end);
                        existingSize = end;
                    }
                }
                ch.position(existingSize);
                writeFully(ch, ByteBuffer.wrap(line));
            }
            return;
        }
        int maxKeep = (int) Math.max(0L, COMPACT_TO_BYTES - line.length);
        byte[] tail = new byte[0];
        int start = 0;
        int end = 0;
        if (existingSize > 0L && maxKeep > 0) {
            int readLen = (int) Math.min(existingSize, (long) maxKeep + 1L);
            long offset = existingSize - readLen;
            tail = new byte[readLen];
            try (FileChannel ch = FileChannel.open(target.toPath(), StandardOpenOption.READ)) {
                ch.position(offset);
                end = readFully(ch, tail);
            }
            if (offset > 0L) {
                start = 1;
                while (start < end && tail[start - 1] != '\n') start++;
            }
            while (end > start && tail[end - 1] != '\n') end--;
        }
        File temp = new File(filesDir, LOG_FILE + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(temp.toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                if (end > start) writeFully(ch, ByteBuffer.wrap(tail, start, end - start));
                writeFully(ch, ByteBuffer.wrap(line));
            }
            replaceAtomic(temp, target);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private static String readActiveTokenLocked(File filesDir) {
        File lease = leaseFile(filesDir);
        if (!lease.isFile()) return null;
        try {
            byte[] bytes = readExactLeaseBytes(lease);
            String token = bytes == null ? null : parseValidToken(bytes);
            if (token == null) {
                Files.deleteIfExists(lease.toPath());
                return null;
            }
            return token;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static void revokeInvalidLease(File filesDir) {
        try {
            withLock(filesDir, () -> {
                File lease = leaseFile(filesDir);
                if (!lease.isFile()) return;
                byte[] current = readExactLeaseBytes(lease);
                if (current == null || parseValidToken(current) == null) {
                    Files.deleteIfExists(lease.toPath());
                }
            });
        } catch (IOException | RuntimeException ignored) {
            // Fail closed without propagating I/O errors.
        }
    }

    private static String parseValidToken(byte[] data) {
        BootClock activeClock = clock;
        if (activeClock == null || data == null || data.length != LEASE_BYTES) return null;
        for (int i = 0; i < LEASE_MAGIC.length; i++) {
            if (data[i] != LEASE_MAGIC[i]) return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data, LEASE_MAGIC.length, LEASE_BYTES - LEASE_MAGIC.length);
        int bootCount = buf.getInt();
        long started = buf.getLong();
        long expires = buf.getLong();
        if (bootCount != activeClock.bootCount
                || !validLease(started, expires, activeClock.elapsed.getAsLong())) return null;
        byte[] tokenBytes = new byte[TOKEN_BYTES];
        buf.get(tokenBytes);
        return isAllZero(tokenBytes) ? null : toHex(tokenBytes);
    }

    private static byte[] readExactLeaseBytes(File lease) throws IOException {
        try (FileChannel ch = FileChannel.open(lease.toPath(), StandardOpenOption.READ)) {
            if (ch.size() != LEASE_BYTES) return null;
            byte[] buf = new byte[LEASE_BYTES];
            return readFully(ch, buf) == LEASE_BYTES ? buf : null;
        }
    }

    private static byte[] generateFreshTokenBytes(File existingLease) {
        byte[] previous = null;
        if (existingLease.isFile()) {
            try {
                byte[] existing = readExactLeaseBytes(existingLease);
                if (existing != null) {
                    previous = Arrays.copyOfRange(existing, LEASE_BYTES - TOKEN_BYTES, LEASE_BYTES);
                }
            } catch (IOException ignored) {
                // Ignore unreadable prior lease.
            }
        }
        byte[] candidate = new byte[TOKEN_BYTES];
        do {
            RANDOM.nextBytes(candidate);
        } while (isAllZero(candidate) || (previous != null && Arrays.equals(previous, candidate)));
        return candidate;
    }

    private static byte[] formatRecord(
            long occurredAt, long sessionId, String model, String outputLanguage,
            int corrections, int preferred, int requestTerms, int vocabulary,
            String raw, String afterCorrections, String afterPreferred, String afterRequest, String result) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ts\":").append(occurredAt)
                .append(",\"session\":").append(sessionId)
                .append(",\"model\":");
        appendCappedJsonString(sb, modelBasename(model), MAX_MODEL_UTF8_BYTES);
        sb.append(",\"lang\":");
        appendCappedJsonString(sb, outputLanguage, MAX_LANG_UTF8_BYTES);
        sb.append(",\"corrections\":").append(corrections)
                .append(",\"preferred\":").append(preferred)
                .append(",\"request_terms\":").append(requestTerms)
                .append(",\"vocabulary\":").append(vocabulary)
                .append(",\"raw\":");
        appendCappedJsonString(sb, raw, MAX_FIELD_UTF8_BYTES);
        sb.append(",\"after_corrections\":");
        appendCappedJsonString(sb, afterCorrections, MAX_FIELD_UTF8_BYTES);
        sb.append(",\"after_preferred\":");
        appendCappedJsonString(sb, afterPreferred, MAX_FIELD_UTF8_BYTES);
        sb.append(",\"after_request\":");
        appendCappedJsonString(sb, afterRequest, MAX_FIELD_UTF8_BYTES);
        sb.append(",\"result\":");
        appendCappedJsonString(sb, result, MAX_FIELD_UTF8_BYTES);
        sb.append("}\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String modelBasename(String model) {
        if (model == null || model.isEmpty()) return "";
        int end = model.length();
        while (end > 0 && (model.charAt(end - 1) == '/' || model.charAt(end - 1) == '\\')) end--;
        if (end == 0) return "";
        int slash = Math.max(model.lastIndexOf('/', end - 1), model.lastIndexOf('\\', end - 1));
        return model.substring(slash + 1, end);
    }

    private static void appendCappedJsonString(StringBuilder out, String value, int maxUtf8Bytes) {
        out.append('"');
        if (value != null && maxUtf8Bytes > 0) {
            int used = 0;
            for (int i = 0, len = value.length(); i < len; ) {
                int cp = value.codePointAt(i);
                i += Character.charCount(cp);
                if (cp <= 0xFFFF && Character.isSurrogate((char) cp)) {
                    if (used + 3 > maxUtf8Bytes) break;
                    out.append('\uFFFD');
                    used += 3;
                    continue;
                }
                String esc = escapeCodePoint(cp);
                if (esc != null) {
                    if (used + esc.length() > maxUtf8Bytes) break;
                    out.append(esc);
                    used += esc.length();
                } else {
                    int bytes = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
                    if (used + bytes > maxUtf8Bytes) break;
                    out.appendCodePoint(cp);
                    used += bytes;
                }
            }
        }
        out.append('"');
    }

    private static String escapeCodePoint(int cp) {
        switch (cp) {
            case '"': return "\\\"";
            case '\\': return "\\\\";
            case '\b': return "\\b";
            case '\f': return "\\f";
            case '\n': return "\\n";
            case '\r': return "\\r";
            case '\t': return "\\t";
            default:
                if (!shouldEscapeUnicode(cp)) return null;
                if (cp <= 0xFFFF) return unicodeEscape(cp);
                return unicodeEscape(Character.highSurrogate(cp)) + unicodeEscape(Character.lowSurrogate(cp));
        }
    }

    private static boolean shouldEscapeUnicode(int cp) {
        if (cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F) || cp == 0x2028 || cp == 0x2029) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.CONTROL || type == Character.FORMAT;
    }

    private static String unicodeEscape(int unit) {
        return new String(new char[] {
                '\\', 'u',
                HEX[(unit >>> 12) & 0xF], HEX[(unit >>> 8) & 0xF],
                HEX[(unit >>> 4) & 0xF], HEX[unit & 0xF]
        });
    }

    private static boolean isValidTokenSyntax(String token) {
        if (token == null || token.length() != TOKEN_BYTES * 2) return false;
        boolean anyNonZero = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
            if (c != '0') anyNonZero = true;
        }
        return anyNonZero;
    }

    private static boolean isAllZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) return false;
        }
        return true;
    }

    private static String toHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            chars[i * 2] = HEX[v >>> 4];
            chars[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(chars);
    }

    private static void withLock(File filesDir, IoAction action) throws IOException {
        if (PROCESS_LOCK.isHeldByCurrentThread()) {
            throw new IllegalStateException("Nested TranscriptDiagnostics lock");
        }
        PROCESS_LOCK.lock();
        try (FileChannel lockChannel = FileChannel.open(
                new File(filesDir, LOCK_FILE).toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = lockChannel.lock()) {
            action.run();
        } finally {
            PROCESS_LOCK.unlock();
        }
    }

    private static void replaceAtomic(File temp, File target) throws IOException {
        try {
            Files.move(temp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) <= 0) throw new IOException("Short write");
        }
    }

    private static int readFully(FileChannel channel, byte[] dst) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(dst);
        int total = 0;
        while (total < dst.length) {
            int n = channel.read(bb);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static void ensureDirectory(File filesDir) throws IOException {
        Objects.requireNonNull(filesDir, "filesDir");
        if (!filesDir.isDirectory() && !filesDir.mkdirs() && !filesDir.isDirectory()) {
            throw new IOException("Unable to create diagnostics directory");
        }
    }

    private static File leaseFile(File filesDir) {
        return new File(filesDir, LEASE_FILE);
    }

    private static File logFile(File filesDir) {
        return new File(filesDir, LOG_FILE);
    }

    private static ThreadPoolExecutor createWorker() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "transcript-diagnostics");
                    t.setDaemon(true);
                    return t;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final class PendingRecord {
        final File filesDir;
        final String token;
        final byte[] line;

        PendingRecord(File filesDir, String token, byte[] line) {
            this.filesDir = filesDir;
            this.token = token;
            this.line = line;
        }
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }
}
