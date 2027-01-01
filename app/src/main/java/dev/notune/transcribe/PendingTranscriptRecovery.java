package dev.notune.transcribe;

import java.io.File;

/** Recovery owns the exact copy it presented, including its storage location. */
final class PendingTranscriptRecovery {
    final String text;
    private final PendingTranscriptFiles.Snapshot disk;
    private final EmergencyTranscriptBuffer.Record emergency;

    private PendingTranscriptRecovery(
            PendingTranscriptFiles.Snapshot disk, EmergencyTranscriptBuffer.Record emergency) {
        this.disk = disk;
        this.emergency = emergency;
        text = emergency == null ? disk.text : emergency.text;
    }

    static PendingTranscriptRecovery read(File directory) {
        PendingTranscriptFiles.Snapshot disk = PendingTranscriptFiles.read(directory);
        if (disk == null || disk.text == null) {
            EmergencyTranscriptBuffer.Record emergency = EmergencyTranscriptBuffer.peek();
            if (emergency != null) return new PendingTranscriptRecovery(null, emergency);
        }
        return disk == null ? null : new PendingTranscriptRecovery(disk, null);
    }

    PendingTranscriptFiles.ClearResult clear(File directory) {
        return emergency == null ? PendingTranscriptFiles.clear(directory, disk)
                : EmergencyTranscriptBuffer.clear(emergency);
    }
}
