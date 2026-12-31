package dev.notune.transcribe;

import android.widget.ProgressBar;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Progress, cancel and retry dialogs for one explicit auxiliary download. */
final class ModelDownloadDialog {
    /** Runs on the download thread after the verified install; throw to report a failure. */
    interface AfterInstall {
        void run(BooleanSupplier cancelled) throws Exception;
    }

    private ModelDownloadDialog() {}

    /**
     * @param afterInstall optional extra step on the download thread, such as unpacking
     * @param onDone runs on the UI thread after a successful download
     */
    static void start(AppCompatActivity activity, File filesDir, ModelDescriptor descriptor,
                      CharSequence progressTitle, CharSequence failureTitle,
                      AfterInstall afterInstall, Runnable onDone) {
        start(activity, filesDir, descriptor, progressTitle, failureTitle, afterInstall, false, onDone);
    }

    static void start(AppCompatActivity activity, File filesDir, ModelDescriptor descriptor,
                      CharSequence progressTitle, CharSequence failureTitle,
                      AfterInstall afterInstall, boolean backCancels, Runnable onDone) {
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(false);
        bar.setMax(1000);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad, pad, 0);
        ModelDownloadTask.Handle[] handle = new ModelDownloadTask.Handle[1];
        AtomicBoolean cancelled = new AtomicBoolean();
        Runnable cancel = () -> {
            cancelled.set(true);
            if (handle[0] != null) handle[0].cancel();
        };
        LifecycleOwner owner = activity;
        DefaultLifecycleObserver observer = new DefaultLifecycleObserver() {
            @Override public void onDestroy(LifecycleOwner ignored) {
                cancel.run();
            }
        };
        owner.getLifecycle().addObserver(observer);
        AlertDialog progress = new MaterialAlertDialogBuilder(activity)
                .setTitle(progressTitle)
                .setView(bar)
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> cancel.run())
                .setCancelable(backCancels)
                .setOnCancelListener(dialog -> cancel.run())
                .show();
        progress.setCanceledOnTouchOutside(false);
        ModelDownloadTask.start(filesDir, descriptor, new ModelDownloadTask.Listener() {
            @Override public void onStarted(ModelDownloadTask.Handle started) {
                handle[0] = started;
                if (cancelled.get()) started.cancel();
            }

            @Override public void onProgress(long downloaded, long total) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed() && !activity.isFinishing() && !cancelled.get()) {
                        bar.setProgress((int) (downloaded * 1000 / Math.max(1, total)));
                    }
                });
            }

            @Override public void onComplete(String installedName) {
                if (afterInstall != null) {
                    try {
                        afterInstall.run(cancelled::get);
                    } catch (Exception error) {
                        onFailure(activity.getString(R.string.model_download_unpack_failed));
                        return;
                    }
                }
                activity.runOnUiThread(() -> {
                    owner.getLifecycle().removeObserver(observer);
                    if (activity.isDestroyed() || activity.isFinishing()) return;
                    // If unpacking committed before Cancel, show the installed pack.
                    // A cancelled language download must not reopen its picker.
                    if (cancelled.get() && afterInstall == null) return;
                    progress.dismiss();
                    onDone.run();
                });
            }

            @Override public void onFailure(String reason) {
                activity.runOnUiThread(() -> {
                    owner.getLifecycle().removeObserver(observer);
                    if (activity.isDestroyed() || activity.isFinishing() || cancelled.get()) return;
                    progress.dismiss();
                    new MaterialAlertDialogBuilder(activity)
                            .setTitle(failureTitle)
                            .setMessage(activity.getString(
                                    R.string.spoken_languages_download_failed, reason))
                            .setPositiveButton(R.string.spoken_languages_retry, (dialog, which) ->
                                    start(activity, filesDir, descriptor, progressTitle,
                                            failureTitle, afterInstall, backCancels, onDone))
                            .setNegativeButton(R.string.spoken_languages_later, (dialog, which) -> { })
                            .show();
                });
            }
        });
    }
}
