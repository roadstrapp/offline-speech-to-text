package dev.notune.transcribe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.format.Formatter;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** A single explicit, user-visible transfer independent of the model picker. */
public final class ModelDownloadService extends Service {
    private static final String CHANNEL = "model_download";
    private static final int NOTIFICATION_ID = 207;
    private static final String START = "download.start";
    private static final String CANCEL = "download.cancel";
    private static final String EXTRA_TOKEN = "request_token";
    private static final String PREFS = "model_download_request";
    private static final String KEY_MODEL = "model";
    private static final String KEY_ORIGIN = "origin";
    private static final long MAX_DURATION_MS = 6 * 60 * 60 * 1000L;

    // Main-thread ownership serializes activity taps, service commands and worker callbacks.
    static final ModelDownloadLifecycle OWNER = new ModelDownloadLifecycle();
    private static Request active;
    private static Activation activation;
    private static Consumer<String> activationObserver;
    private static TinyAsrServiceTransfer.Update batchUpdate;
    private static Consumer<TinyAsrServiceTransfer.Update> batchObserver;

    /** Keeps model load status separate from the completed transfer. */
    static final class Activation extends ContextWrapper {
        final String name;
        final long revision;
        String status = "Loading model...";
        Activation(Context context, String name, long revision) {
            super(context.getApplicationContext());
            this.name = name;
            this.revision = revision;
        }

        // Rust calls this on the exact activation target; obsolete callbacks
        // cannot overwrite a subsequent model selection's status.
        public void onStatusUpdate(String status) {
            new Handler(Looper.getMainLooper()).post(() -> {
                if (activation != this) return;
                this.status = revision > 0 && "Ready".equals(status)
                        && !NativeSelectionBridge.isLoaded(getFilesDir(), revision)
                        ? "Error: Model selection changed while loading"
                        : status;
                if (activationObserver != null) activationObserver.accept(this.status);
            });
        }
    }

    static void observeActivation(Consumer<String> observer) {
        activationObserver = observer;
        if (activation != null) observer.accept(activation.status);
    }

    static void detachActivation(Consumer<String> observer) {
        if (activationObserver == observer) activationObserver = null;
    }

    static boolean hasActivation(String name) {
        return activation != null && activation.name.equals(name);
    }

    static Activation beginActivation(Context context, String name) {
        return beginActivation(context, name, 0L);
    }

    private static Activation beginActivation(Context context, String name, long revision) {
        activation = new Activation(context, name, revision);
        if (activationObserver != null) activationObserver.accept(activation.status);
        return activation;
    }

    static Activation currentActivation() { return activation; }
    static boolean hasCurrentActivation() { return activation != null; }
    static void clearActivation() { activation = null; }

    private static final class Request {
        final String token = UUID.randomUUID().toString();
        final ModelDescriptor model;
        final ModelDownloadTask.Listener listener;
        final TinyAsrServiceTransfer batch;
        final ModelDownloadTask.Handle handle;
        boolean started;
        IOException cancelFailure;

        Request(ModelDescriptor model, ModelDownloadTask.Listener listener) {
            this.model = model;
            this.listener = listener;
            batch = null;
            handle = new ModelDownloadTask.Handle(new AtomicBoolean());
        }

        Request(TinyAsrServiceTransfer batch) {
            model = null;
            listener = null;
            this.batch = batch;
            handle = batch.handle;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private Request owned;
    private PowerManager.WakeLock wakeLock;
    private long lastNotification;
    private final Runnable durationLimit = this::interruptOwned;

    static boolean request(Context context, ModelDescriptor model, String origin) {
        if (active != null || !model.isVerifiedDownload() || model.auxiliary) return false;
        Context app = context.getApplicationContext();
        return OWNER.start(model.id, origin, listener -> {
            SharedPreferences preferences = app.getSharedPreferences(PREFS, MODE_PRIVATE);
            // A tiny durable marker restores an interrupted transfer's Retry action
            // after process death. Only another explicit tap may resume the network.
            if (!preferences.edit().putString(KEY_MODEL, model.id)
                    .putString(KEY_ORIGIN, origin).commit()) {
                throw new IllegalStateException("Cannot record download request");
            }
            Request request = new Request(model, listener);
            active = request;
            try {
                Intent command = new Intent(app, ModelDownloadService.class)
                        .setAction(START).putExtra(EXTRA_TOKEN, request.token);
                ContextCompat.startForegroundService(app, command);
                return request.handle;
            } catch (RuntimeException error) {
                active = null;
                preferences.edit().clear().apply();
                throw error;
            }
        });
    }

    // Called after the visible chooser confirms these exact artifacts and their download size.
    static boolean requestTinyAsr(ModelsActivity foreground, TinyAsrBatch batch, PackCoveragePlan plan,
                                  ModelDescriptor cachedDetector, long expectedRevision) throws IOException {
        return canStartTinyAsr(foreground) && startTinyAsr(foreground,
                TinyAsrServiceTransfer.begin(batch, plan, cachedDetector, expectedRevision));
    }

    // Recovery may show a durable request, but only a visible Retry starts another attempt.
    static boolean retryTinyAsr(ModelsActivity foreground, TinyAsrBatch batch, UUID token) throws IOException {
        return canStartTinyAsr(foreground) && startTinyAsr(foreground, TinyAsrServiceTransfer.retry(batch, token));
    }

    private static boolean canStartTinyAsr(ModelsActivity foreground) {
        return Looper.myLooper() == Looper.getMainLooper() && !foreground.isFinishing()
                && foreground.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)
                && !foreground.transferBusy();
    }

    private static boolean startTinyAsr(Context context, TinyAsrServiceTransfer transfer) {
        if (transfer == null) return false;
        Request request = new Request(transfer);
        Context app = context.getApplicationContext();
        active = request;
        Intent command = new Intent(app, ModelDownloadService.class)
                .setAction(START).putExtra(EXTRA_TOKEN, request.token);
        try {
            ContextCompat.startForegroundService(app, command);
        } catch (RuntimeException error) {
            active = null;
            publishBatchUpdate(transfer.finished(0L, 0L, error));
            return false;
        }
        publishBatchUpdate(transfer.running(0L));
        return true;
    }

    static boolean isPreparingTinyAsr() { return active != null && active.batch != null; }

    static void observeTinyAsr(Consumer<TinyAsrServiceTransfer.Update> observer) {
        batchObserver = observer;
        if (batchUpdate != null) observer.accept(batchUpdate);
    }

    static void detachTinyAsr(Consumer<TinyAsrServiceTransfer.Update> observer) {
        if (batchObserver == observer) batchObserver = null;
    }

    static boolean cancelTinyAsr(TinyAsrServiceTransfer.Update displayed) throws IOException {
        return Looper.myLooper() == Looper.getMainLooper() && active != null && displayed != null
                && displayed.state == TinyAsrServiceTransfer.State.RUNNING && displayed.attempt == active.batch
                && active.batch.cancel();
    }

    private static void publishBatchUpdate(TinyAsrServiceTransfer.Update update) {
        batchUpdate = update;
        if (batchObserver != null) batchObserver.accept(update);
    }

    /** The previous process may have been stopped by Android or the user. */
    static void recoverInterrupted(Context context) {
        if (active != null || OWNER.snapshot().state != ModelDownloadLifecycle.State.IDLE) return;
        SharedPreferences preferences = context.getSharedPreferences(PREFS, MODE_PRIVATE);
        ModelDescriptor model = ModelCatalog.findById(preferences.getString(KEY_MODEL, ""));
        if (model == null || model.auxiliary || !model.isVerifiedDownload()) return;
        File files = context.getFilesDir();
        File installed = new File(new File(files, "models"), model.fileName);
        try (SelectionRevision.Gate selection = SelectionRevision.enter(files)) {
            selection.read();
            File marker = new File(files, ImportedModelSelection.ACTIVE_MODEL_FILE);
            byte[] activeModel = PackActivation.readMarker(marker);
            if (activeModel != null && model.fileName.equals(new String(activeModel, StandardCharsets.UTF_8).trim())
                    && VerifiedModelProvenance.isVerified(files, installed, model)) {
                // Installation won the race with process death.
                preferences.edit().clear().apply();
                return;
            }
        } catch (IOException unavailable) {
            // Defer this classification until a coherent selection is readable.
            return;
        }
        String origin = preferences.getString(KEY_ORIGIN, "catalog");
        // No automatic restart following an OS/user stop. Resume bytes are
        // retained by ModelDownloadTask and revalidated on an explicit retry.
        OWNER.restoreInterrupted(model.id, origin);
    }

    /** Main-thread action on the displayed failure only. Never cancel a replacement request. */
    static boolean discardInterrupted(Context context, ModelDownloadLifecycle.Snapshot displayed) {
        if (Looper.myLooper() != Looper.getMainLooper() || active != null
                || displayed == null || displayed != OWNER.snapshot()
                || displayed.state != ModelDownloadLifecycle.State.FAILED) return false;
        ModelDescriptor model = ModelCatalog.findById(displayed.modelId);
        if (model == null || model.auxiliary) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, MODE_PRIVATE);
        String remembered = prefs.getString(KEY_MODEL, null);
        if (remembered != null && !remembered.equals(model.id)) return false;
        try {
            ModelDownloadTask.discardStagedDownload(context.getFilesDir(), model);
        } catch (IOException error) {
            return false;
        }
        if (remembered != null) prefs.edit().remove(KEY_MODEL).remove(KEY_ORIGIN).apply();
        OWNER.clearTerminal();
        return true;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Request request = active;
        if (CANCEL.equals(intent == null ? null : intent.getAction())) {
            if (request != null && request.token.equals(intent.getStringExtra(EXTRA_TOKEN))) {
                if (request.batch == null) {
                    request.handle.cancel();
                } else {
                    try {
                        request.batch.cancel();
                    } catch (IOException error) {
                        request.cancelFailure = error;
                    }
                }
            }
            if (request == null) stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (intent == null || !START.equals(intent.getAction()) || request == null
                || !request.token.equals(intent.getStringExtra(EXTRA_TOKEN))) {
            if (request == null) stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (request.started) return START_NOT_STICKY;
        owned = request;
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                    getString(R.string.models_download_notification_channel),
                    NotificationManager.IMPORTANCE_LOW));
            Notification notification = notification(request, 0L,
                    request.batch == null ? 0L : request.batch.request.downloadBytes);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            PowerManager power = getSystemService(PowerManager.class);
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    getPackageName() + ":model-download");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(MAX_DURATION_MS);
            main.postDelayed(durationLimit, MAX_DURATION_MS);
            request.started = true;
            if (request.batch != null) {
                new Thread(() -> runTinyAsr(request), "tinyasr-preparation").start();
                return START_NOT_STICKY;
            }
            ModelDownloadTask.start(getFilesDir(), request.model, new ModelDownloadTask.Listener() {
                @Override public void onStarted(ModelDownloadTask.Handle handle) {
                    // The cancellable handle was reserved before the service start.
                }

                @Override public void onProgress(long downloaded, long total) {
                    request.listener.onProgress(downloaded, total);
                    // Keep the UI snapshot current, but don't flood the system
                    // notification service on high-throughput connections.
                    reportProgress(request, downloaded, total);
                }

                @Override public void onComplete(String installedName) {
                    main.post(() -> finish(request, installedName, null));
                }

                @Override public void onFailure(String reason) {
                    main.post(() -> finish(request, null, reason));
                }
            }, request.handle);
        } catch (RuntimeException error) {
            if (request.batch == null) {
                finish(request, null, getString(R.string.models_download_background_start_failed));
            } else {
                finishTinyAsr(request, 0L, error);
            }
        }
        return START_NOT_STICKY;
    }

    private void runTinyAsr(Request request) {
        try {
            long completedRevision = request.batch.run(
                    (downloaded, total) -> reportProgress(request, downloaded, total));
            main.post(() -> finishTinyAsr(request, completedRevision, null));
        } catch (IOException | RuntimeException error) {
            main.post(() -> finishTinyAsr(request, 0L, error));
        }
    }

    private void reportProgress(Request request, long downloaded, long total) {
        long now = SystemClock.elapsedRealtime();
        if (downloaded != total && now - lastNotification < 750L) return;
        lastNotification = now;
        main.post(() -> {
            if (owned != request || (request.batch != null && request.handle.isStopped())) return;
            getSystemService(NotificationManager.class)
                    .notify(NOTIFICATION_ID, notification(request, downloaded, total));
            if (request.batch != null) publishBatchUpdate(request.batch.running(downloaded));
        });
    }

    private Notification notification(Request request, long downloaded, long total) {
        Intent show = new Intent(this, ModelsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(this, request.token.hashCode(), show,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent cancel = new Intent(this, ModelDownloadService.class)
                .setAction(CANCEL).putExtra(EXTRA_TOKEN, request.token);
        // PendingIntent identity ignores extras. Each batch attempt has a distinct Cancel action.
        if (request.batch != null) cancel.setData(Uri.parse("ostt-download:" + request.token));
        PendingIntent stop = PendingIntent.getService(this, request.token.hashCode(), cancel,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int percent = total > 0L ? (int) Math.min(100L, downloaded * 100L / total) : 0;
        String progress = request.batch != null && (total <= 0L || percent == 100)
                ? getString(R.string.models_verifying_files)
                : total <= 0L ? getString(R.string.models_downloading)
                : percent == 100 ? getString(R.string.models_checking_installing)
                : getString(R.string.models_downloading_progress, percent,
                        Formatter.formatShortFileSize(this, downloaded),
                        Formatter.formatShortFileSize(this, total));
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(request.batch == null ? ModelPresentation.shortName(request.model) : ModelCatalog.TINY_ASR)
                .setContentText(progress)
                .setContentIntent(open)
                .addAction(0, getString(R.string.models_cancel_download), stop)
                .setProgress(100, percent, total <= 0L || percent == 100)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    private void finishTinyAsr(Request request, long completedRevision, Throwable failure) {
        if (active != request) return;
        active = null;
        owned = null;
        finishForeground();
        if (completedRevision > 0 && selectionIsCurrent(completedRevision)) {
            loadInstalled(beginActivation(this, request.batch.request.primary, completedRevision));
        }
        publishBatchUpdate(request.batch.finished(batchUpdate.downloaded, completedRevision,
                request.cancelFailure == null ? failure : request.cancelFailure));
    }

    private boolean selectionIsCurrent(long revision) {
        try {
            return SelectionRevision.read(getFilesDir()).revision == revision;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private void loadInstalled(Activation load) {
        try {
            NativeLibraries.load();
            modelInstalledInBackgroundNative(load);
        } catch (RuntimeException | LinkageError error) {
            load.onStatusUpdate("Error: Unable to load installed model");
        }
    }

    private void finish(Request request, String installed, String failure) {
        if (active != request) return;
        // Release the worker owner before its terminal UI callback permits retry.
        active = null;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().clear().apply();
        owned = null;
        finishForeground();
        if (installed != null) {
            // Loading belongs to the completed transfer even if the picker
            // is stopped or destroyed. A reattached picker sees its status.
            loadInstalled(beginActivation(this, installed));
            request.listener.onComplete(installed);
        } else {
            request.listener.onFailure(failure);
        }
    }

    private void finishForeground() {
        main.removeCallbacks(durationLimit);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void interruptOwned() {
        if (owned != null) {
            owned.handle.interrupt();
            owned = null;
        }
        // The worker may still be unwinding a bounded HTTP read. It retains the
        // lifecycle reservation until callback; never launch another worker now.
        finishForeground();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        interruptOwned();
    }

    @Override public void onDestroy() {
        if (owned != null) owned.handle.interrupt();
        owned = null;
        main.removeCallbacks(durationLimit);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private native void modelInstalledInBackgroundNative(Activation target);
}
