package dev.notune.transcribe;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/** Versioned, checksummed encoding for the one pending IME recovery result. */
final class PendingTranscriptRecord {
    private static final int MAGIC = 0x4f535452; // OSTR
    private static final int LEGACY_VERSION = 1;
    private static final int VERSION = 2;
    private static final int LEGACY_HEADER_BYTES = 4 + 4 + 8 + 4;
    private static final int RECORD_ID_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final int MAX_TEXT_BYTES = 16 * 1024 * 1024;
    static final int MAX_ENCODED_BYTES =
            LEGACY_HEADER_BYTES + RECORD_ID_BYTES + MAX_TEXT_BYTES + HASH_BYTES;

    static final class Entry {
        final String text;
        final long savedAtMillis;

        Entry(String text, long savedAtMillis) {
            this.text = text;
            this.savedAtMillis = savedAtMillis;
        }
    }

    private PendingTranscriptRecord() { }

    static byte[] encode(String text, long savedAtMillis) throws IOException {
        if (text == null || text.trim().isEmpty()) {
            throw new IOException("empty transcript");
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_TEXT_BYTES) throw new IOException("transcript too large");
        byte[] digest = newDigest().digest(utf8);
        UUID recordId = UUID.randomUUID();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(
                LEGACY_HEADER_BYTES + RECORD_ID_BYTES + utf8.length + HASH_BYTES);
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeLong(savedAtMillis);
            output.writeLong(recordId.getMostSignificantBits());
            output.writeLong(recordId.getLeastSignificantBits());
            output.writeInt(utf8.length);
            output.write(utf8);
            output.write(digest);
        }
        return bytes.toByteArray();
    }

    static Entry decode(byte[] encoded) throws IOException {
        if (encoded == null) throw new IOException("missing record");
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC) {
                throw new IOException("unsupported record");
            }
            int version = input.readInt();
            if (version != LEGACY_VERSION && version != VERSION) {
                throw new IOException("unsupported record version");
            }
            long savedAtMillis = input.readLong();
            if (version == VERSION) {
                input.readLong();
                input.readLong();
            }
            int length = input.readInt();
            int headerBytes = LEGACY_HEADER_BYTES + (version == VERSION ? RECORD_ID_BYTES : 0);
            if (length <= 0 || length > MAX_TEXT_BYTES
                    || encoded.length != headerBytes + length + HASH_BYTES) {
                throw new IOException("invalid record length");
            }
            byte[] utf8 = new byte[length];
            input.readFully(utf8);
            byte[] expected = new byte[HASH_BYTES];
            input.readFully(expected);
            if (!MessageDigest.isEqual(expected, newDigest().digest(utf8))) {
                throw new IOException("record checksum mismatch");
            }
            String text = new String(utf8, StandardCharsets.UTF_8);
            if (text.trim().isEmpty()) throw new IOException("empty record");
            return new Entry(text, savedAtMillis);
        }
    }

    static MessageDigest newDigest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
    }
}
