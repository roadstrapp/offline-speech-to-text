package dev.notune.transcribe;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** One foreground attempt at a durable TinyASR request. */
final class TinyAsrServiceTransfer {
    enum State { RUNNING, PREPARED, FAILED, PAUSED, CANCELLED }

    static final class Update {
        final TinyAsrServiceTransfer attempt;
        final State state;
        final long downloaded;
        final TinyAsrBatch.Prepared prepared;
        final Throwable failure;

        private Update(TinyAsrServiceTransfer attempt, State state, long downloaded,
                       TinyAsrBatch.Prepared prepared, Throwable failure) {
            this.attempt = attempt;
            this.state = state;
            this.downloaded = downloaded;
            this.prepared = prepared;
            this.failure = failure;
        }
    }

    private final TinyAsrBatch batch;
    final TinyAsrBatch.Snapshot request;
    final ModelDownloadTask.Handle handle = new ModelDownloadTask.Handle(new AtomicBoolean());

    private TinyAsrServiceTransfer(TinyAsrBatch batch, TinyAsrBatch.Snapshot request) {
        this.batch = batch;
        this.request = request;
    }

    static TinyAsrServiceTransfer begin(TinyAsrBatch batch, PackCoveragePlan plan,
                                        ModelDescriptor cachedDetector, long expectedRevision) throws IOException {
        return new TinyAsrServiceTransfer(batch, batch.begin(plan, cachedDetector, expectedRevision));
    }

    static TinyAsrServiceTransfer retry(TinyAsrBatch batch, UUID token) throws IOException {
        TinyAsrBatch.Snapshot request = batch.recover();
        if (request == null || !request.token.equals(token)
                || (request.state != TinyAsrBatch.State.PENDING
                && request.state != TinyAsrBatch.State.READY)) return null;
        return new TinyAsrServiceTransfer(batch, request);
    }

    TinyAsrBatch.Prepared run(TinyAsrBatch.Progress progress) throws IOException {
        if (handle.isStopped()) throw new InterruptedIOException("TinyASR transfer stopped");
        return batch.run(request.token, handle, progress);
    }

    boolean cancel() throws IOException {
        boolean revoked = false;
        try {
            revoked = batch.cancel(request.token);
            return revoked;
        } finally {
            // Even when the durable request was superseded or cannot be written,
            // the Cancel action must stop this attempt's transfer.
            if (revoked) handle.cancel();
            else handle.interrupt();
        }
    }

    Update running(long downloaded) {
        return new Update(this, State.RUNNING, downloaded, null, null);
    }

    Update finished(long downloaded, TinyAsrBatch.Prepared prepared, Throwable failure) {
        if (handle.isCancelled()) return new Update(this, State.CANCELLED, downloaded, null, null);
        if (handle.isStopped()) return new Update(this, State.PAUSED, downloaded, null, failure);
        if (prepared != null) return new Update(this, State.PREPARED, request.downloadBytes, prepared, null);
        return new Update(this, State.FAILED, downloaded, null, failure);
    }
}
