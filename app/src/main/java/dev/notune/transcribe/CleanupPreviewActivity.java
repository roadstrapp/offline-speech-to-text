package dev.notune.transcribe;

import android.Manifest;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.RecognizerIntent;
import android.speech.RecognitionListener;
import android.speech.SpeechRecognizer;
import android.text.format.Formatter;
import android.view.MenuItem;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Explicit local experiment; never participates in recognition or keyboard insertion.
 * The cleanup runtime and model are an optional download, never part of the APK.
 */
public final class CleanupPreviewActivity extends AppCompatActivity {
    private static final int MIC_PERMISSION = 1;
    static final int MAX_CHARS = 8192;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private EditText input;
    private TextView status, result;
    private Button record, run, copy;
    private MaterialSwitch parakeet;
    private static final long RESULT_BUDGET_MS = 15_000;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private int generation;
    private boolean cleaning;
    private SpeechRecognizer recognizer;
    private MenuItem removeDownload;
    private boolean packInstalled;
    private boolean packStateKnown;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_cleanup_preview);
        MaterialToolbar toolbar = findViewById(R.id.cleanup_toolbar);
        toolbar.setNavigationOnClickListener(v -> finish());
        removeDownload = toolbar.getMenu().add(R.string.cleanup_pack_remove);
        removeDownload.setVisible(false);
        removeDownload.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item != removeDownload) return false;
            confirmRemove();
            return true;
        });
        File cacheDir = getCacheDir();
        WORKER.execute(() -> CleanupPack.deleteLegacyCache(cacheDir));
        input = findViewById(R.id.cleanup_input);
        status = findViewById(R.id.cleanup_status);
        result = findViewById(R.id.cleanup_result);
        record = findViewById(R.id.cleanup_record);
        run = findViewById(R.id.cleanup_run);
        copy = findViewById(R.id.cleanup_copy);
        parakeet = findViewById(R.id.cleanup_parakeet);
        findViewById(R.id.cleanup_add_correction).setOnClickListener(v -> openCorrectionEditor());
        record.setOnClickListener(v -> dictate());
        run.setOnClickListener(v -> clean());
        copy.setOnClickListener(v -> {
            if (TranscriptClipboard.copy(this, result.getText().toString()))
                Toast.makeText(this, R.string.cleanup_preview_copied, Toast.LENGTH_SHORT).show();
        });
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                clearResult();
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        parakeet.setOnCheckedChangeListener((button, checked) -> clearResult());
    }

    @Override protected void onResume() {
        super.onResume();
        refreshPackState();
    }

    private void refreshPackState() {
        packStateKnown = false;
        run.setEnabled(false);
        File filesDir = getFilesDir();
        WORKER.execute(() -> {
            boolean installed = CleanupPack.isInstalled(filesDir);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) showPackState(installed);
            });
        });
    }

    private void showPackState(boolean installed) {
        packStateKnown = true;
        packInstalled = installed;
        run.setEnabled(input.isEnabled());
        removeDownload.setVisible(packInstalled);
        if (packInstalled) {
            run.setText(R.string.cleanup_preview_clean);
        } else {
            run.setText(getString(R.string.cleanup_pack_download_button,
                    Formatter.formatShortFileSize(this, CleanupPack.BYTE_SIZE)));
        }
    }

    private void offerDownload() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_pack_title)
                .setMessage(getString(R.string.cleanup_pack_body,
                        Formatter.formatShortFileSize(this, CleanupPack.BYTE_SIZE)))
                .setPositiveButton(R.string.spoken_languages_download, (dialog, which) ->
                        ModelDownloadDialog.start(this, getFilesDir(), CleanupPack.DESCRIPTOR,
                                getText(R.string.cleanup_pack_downloading),
                                getText(R.string.cleanup_pack_title),
                                cancelled -> CleanupPack.installDownloaded(getFilesDir(), cancelled),
                                this::refreshPackState))
                .setNegativeButton(R.string.spoken_languages_later, (dialog, which) -> { })
                .show();
    }

    private void confirmRemove() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_pack_remove)
                .setMessage(getString(R.string.cleanup_pack_remove_body,
                        Formatter.formatShortFileSize(this, CleanupPack.BYTE_SIZE)))
                .setPositiveButton(R.string.cleanup_pack_remove_confirm, (dialog, which) -> remove())
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> { })
                .show();
    }

    private void remove() {
        if (cleaning || !BUSY.compareAndSet(false, true)) {
            status.setText(R.string.cleanup_preview_busy);
            return;
        }
        clearResult();
        setRunning(true);
        File filesDir = getFilesDir();
        File cacheDir = getCacheDir();
        WORKER.execute(() -> {
            boolean removed;
            try {
                CleanupPreviewModel.release();
                CleanupPack.remove(filesDir, cacheDir);
                removed = true;
            } catch (java.io.IOException | RuntimeException error) {
                removed = false;
            } finally {
                BUSY.set(false);
            }
            final boolean done = removed;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                setRunning(false);
                refreshPackState();
                status.setText(done ? R.string.cleanup_pack_removed : R.string.cleanup_pack_remove_failed);
            });
        });
    }

    @Override protected void onStop() {
        // Discard a running suggestion when this screen stops being visible.
        if (cleaning) {
            ++generation;
            cleaning = false;
            setRunning(false);
            clearResult();
        }
        main.removeCallbacksAndMessages(null);
        if (recognizer != null) stopRecognizer(true);
        WORKER.execute(CleanupPreviewModel::release);
        super.onStop();
    }

    private void clearResult() {
        result.setText("");
        status.setText("");
        copy.setEnabled(false);
    }

    private void openCorrectionEditor() {
        String selected = selectedText(input);
        if (selected.isEmpty()) selected = selectedText(result);
        Intent intent = new Intent(this, CustomTermsActivity.class)
                .putExtra(CustomTermsActivity.EXTRA_OPEN_CORRECTIONS, true)
                .putExtra(CustomTermsActivity.EXTRA_HEARD_PREFILL, selected);
        startActivity(intent);
    }

    private static String selectedText(TextView view) {
        if (view == null) return "";
        int start = view.getSelectionStart();
        int end = view.getSelectionEnd();
        CharSequence value = view.getText();
        if (value == null || start < 0 || end < 0 || start == end) return "";
        int from = Math.min(start, end);
        int to = Math.max(start, end);
        return value.subSequence(from, to).toString().trim();
    }

    private void dictate() {
        if (recognizer != null) {
            try { recognizer.stopListening(); record.setEnabled(false); }
            catch (RuntimeException error) { stopRecognizer(true); status.setText(R.string.cleanup_preview_record_error); }
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
            return;
        }
        startRecognizer();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != MIC_PERMISSION || isFinishing() || isDestroyed()) return;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) startRecognizer();
        else status.setText(R.string.cleanup_preview_record_error);
    }

    private void startRecognizer() {
        try {
            // Pin the existing local service; never use a system chooser or network recognizer.
            final SpeechRecognizer session = SpeechRecognizer.createSpeechRecognizer(this,
                    new ComponentName(this, VoiceRecognitionService.class));
            recognizer = session;
            session.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {
                    if (recognizer == session) status.setText(R.string.cleanup_preview_listening);
                }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rms) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() {
                    if (recognizer == session) {
                        record.setEnabled(false);
                        status.setText(R.string.cleanup_preview_transcribing);
                    }
                }
                @Override public void onError(int error) {
                    if (recognizer != session) return;
                    stopRecognizer(false);
                    status.setText(R.string.cleanup_preview_record_error);
                }
                @Override public void onResults(Bundle results) {
                    if (recognizer != session) return;
                    ArrayList<String> texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    stopRecognizer(false);
                    if (texts != null && !texts.isEmpty() && texts.get(0) != null && !texts.get(0).trim().isEmpty()) input.setText(texts.get(0));
                    else status.setText(R.string.cleanup_preview_record_error);
                }
                @Override public void onPartialResults(Bundle results) { }
                @Override public void onEvent(int type, Bundle params) { }
            });
            clearResult();
            setRunning(true);
            record.setEnabled(true);
            record.setText(R.string.cleanup_preview_stop);
            status.setText(R.string.cleanup_preview_listening);
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            session.startListening(intent);
        } catch (RuntimeException error) {
            stopRecognizer(true);
            status.setText(R.string.cleanup_preview_record_error);
        }
    }

    private void stopRecognizer(boolean cancel) {
        SpeechRecognizer session = recognizer;
        recognizer = null;
        if (session != null) {
            try { if (cancel) session.cancel(); }
            catch (RuntimeException ignored) { }
            try { session.destroy(); }
            catch (RuntimeException ignored) { }
        }
        record.setText(R.string.cleanup_preview_record);
        setRunning(false);
        status.setText("");
    }

    private void setRunning(boolean running) {
        input.setEnabled(!running);
        record.setEnabled(!running);
        run.setEnabled(!running && packStateKnown);
        parakeet.setEnabled(!running);
    }

    private void clean() {
        if (!packInstalled) {
            offerDownload();
            return;
        }
        final String text = input.getText().toString();
        if (text.trim().isEmpty()) { clearResult(); return; }
        if (text.length() > MAX_CHARS) {
            clearResult();
            status.setText(getString(R.string.cleanup_preview_too_long, MAX_CHARS));
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            status.setText(R.string.cleanup_preview_busy);
            return;
        }
        boolean isParakeet = parakeet.isChecked();
        clearResult();
        final int request = ++generation;
        cleaning = true;
        setRunning(true);
        status.setText(R.string.cleanup_preview_running);
        main.postDelayed(() -> {
            if (request != generation || !cleaning) return;
            ++generation;
            cleaning = false;
            setRunning(false);
            status.setText(R.string.cleanup_preview_error);
        }, RESULT_BUDGET_MS);
        WORKER.execute(() -> {
            long start = SystemClock.elapsedRealtime();
            String suggestion = null;
            try {
                suggestion = CleanupPreviewModel.clean(getApplicationContext(), text, isParakeet);
            } catch (Exception | LinkageError error) {
                // Never log user text or failed model output.
            } finally {
                BUSY.set(false);
            }
            final String candidate = suggestion;
            final long elapsed = SystemClock.elapsedRealtime() - start;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || request != generation || !cleaning) return;
                cleaning = false;
                main.removeCallbacksAndMessages(null);
                setRunning(false);
                if (elapsed >= RESULT_BUDGET_MS || candidate == null || candidate.trim().isEmpty()) {
                    status.setText(R.string.cleanup_preview_error);
                    return;
                }
                result.setText(candidate);
                status.setText(getString(R.string.cleanup_preview_elapsed, elapsed));
                copy.setEnabled(true);
            });
        });
    }
}
