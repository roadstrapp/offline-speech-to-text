package dev.notune.transcribe;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** Bounded UTF-8 reads and complete atomic publications for private dictionary files. */
final class DictionaryFiles {
    private DictionaryFiles() {}

    static String read(File file, int maximumBytes) throws IOException {
        int limit = maximumBytes + 1;
        byte[] bytes;
        int count = 0;
        try (FileInputStream input = new FileInputStream(file)) {
            long fileBytes = input.getChannel().size();
            if (fileBytes > maximumBytes) throw new IOException("dictionary exceeds limit");
            bytes = new byte[(int) fileBytes + 1];
            while (count < limit) {
                if (count == bytes.length) {
                    bytes = Arrays.copyOf(bytes, Math.min(limit, Math.max(256, count * 2)));
                }
                int next = input.read(bytes, count, bytes.length - count);
                if (next == -1) break;
                count += next;
            }
        }
        if (count > maximumBytes) throw new IOException("dictionary exceeds limit");
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, 0, count)).toString();
    }

    static void write(File filesDir, String name, String text) throws IOException {
        File target = new File(filesDir, name);
        if (text.isEmpty()) {
            Files.deleteIfExists(target.toPath());
            return;
        }
        File staging = File.createTempFile(".dictionary-", ".tmp", filesDir);
        try {
            try (FileOutputStream output = new FileOutputStream(staging)) {
                output.write(text.getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            // Fail without replacing the old file when atomic publication is unavailable.
            Files.move(staging.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging.toPath());
        }
    }
}
