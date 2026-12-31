package dev.notune.transcribe;

/**
 * Process-retained owner for one explicit user-started model download.
 *
 * <p>The owner keeps task state and the cancellation handle but never keeps an Activity. A recreated
 * Activity attaches a fresh observer and immediately receives the latest snapshot.</p>
 */
final class ModelDownloadLifecycle {
    enum State { IDLE, RUNNING, COMPLETE, FAILED }

    static final class Snapshot {
        final State state;
        final long downloaded;
        final long total;
        final String modelId;
        final String origin;
        final String installedName;
        final String failure;
        final long request;

        Snapshot(State state, long downloaded, long total, String modelId, String origin,
                 String installedName, String failure, long request) {
            this.state = state;
            this.downloaded = downloaded;
            this.total = total;
            this.modelId = modelId;
            this.origin = origin;
            this.installedName = installedName;
            this.failure = failure;
            this.request = request;
        }
    }

    interface Observer {
        void onDownloadState(Snapshot snapshot);
    }

    interface Starter {
        ModelDownloadTask.Handle start(ModelDownloadTask.Listener listener);
    }

    private Observer observer;
    private ModelDownloadTask.Handle handle;
    private long generation;
    private boolean failureAnnouncementPending;
    private Snapshot snapshot = new Snapshot(State.IDLE, 0L, 0L,
            null, null, null, null, 0L);

    synchronized void attach(Observer nextObserver) {
        observer = nextObserver;
        nextObserver.onDownloadState(snapshot);
    }

    synchronized void detach(Observer currentObserver) {
        if (observer == currentObserver) observer = null;
    }

    synchronized boolean start(String modelId, String origin, Starter starter) {
        if (snapshot.state == State.RUNNING) return false;
        long request = ++generation;
        failureAnnouncementPending = false;
        snapshot = new Snapshot(State.RUNNING, 0L, 0L, modelId, origin, null, null, request);
        notifyObserver();
        try {
            ModelDownloadTask.Handle started = starter.start(new ModelDownloadTask.Listener() {
                @Override public void onStarted(ModelDownloadTask.Handle startedHandle) {
                    synchronized (ModelDownloadLifecycle.this) {
                        if (!owns(request)) return;
                        handle = startedHandle;
                    }
                }

                @Override public void onProgress(long downloaded, long total) {
                    synchronized (ModelDownloadLifecycle.this) {
                        if (!owns(request)) return;
                        snapshot = new Snapshot(
                                State.RUNNING, downloaded, total, modelId, origin, null, null, request);
                        notifyObserver();
                    }
                }

                @Override public void onComplete(String installedName) {
                    synchronized (ModelDownloadLifecycle.this) {
                        if (!owns(request)) return;
                        handle = null;
                        snapshot = new Snapshot(
                                State.COMPLETE, 0L, 0L, modelId, origin, installedName, null, request);
                        notifyObserver();
                    }
                }

                @Override public void onFailure(String reason) {
                    synchronized (ModelDownloadLifecycle.this) {
                        if (!owns(request)) return;
                        handle = null;
                        failureAnnouncementPending = true;
                        snapshot = new Snapshot(
                                State.FAILED, 0L, 0L, modelId, origin, null, reason, request);
                        notifyObserver();
                    }
                }
            });
            if (owns(request)) handle = started;
            return true;
        } catch (RuntimeException error) {
            if (!owns(request)) return false;
            handle = null;
            failureAnnouncementPending = true;
            snapshot = new Snapshot(
                    State.FAILED, 0L, 0L, modelId, origin, null,
                    "Unable to start the model download.", request);
            notifyObserver();
            return false;
        }
    }

    private boolean owns(long request) {
        return request == generation && snapshot.state == State.RUNNING;
    }

    synchronized boolean isRunning() {
        return snapshot.state == State.RUNNING;
    }

    synchronized boolean cancel(Snapshot shown) {
        if (handle == null || shown.state != State.RUNNING || !owns(shown.request)) return false;
        handle.cancel();
        return true;
    }

    synchronized void clearTerminal() {
        if (snapshot.state == State.COMPLETE || snapshot.state == State.FAILED) {
            failureAnnouncementPending = false;
            snapshot = new Snapshot(State.IDLE, 0L, 0L,
                    null, null, null, null, generation);
        }
    }

    synchronized boolean consumeFailureAnnouncement() {
        if (!failureAnnouncementPending) return false;
        failureAnnouncementPending = false;
        return true;
    }

    synchronized Snapshot snapshot() {
        return snapshot;
    }

    synchronized void restoreInterrupted(String modelId, String origin) {
        if (snapshot.state != State.IDLE) return;
        failureAnnouncementPending = false;
        snapshot = new Snapshot(State.FAILED, 0L, 0L, modelId, origin, null,
                "Download interrupted. Tap Download to resume.", generation);
        notifyObserver();
    }

    private void notifyObserver() {
        if (observer != null) observer.onDownloadState(snapshot);
    }
}
