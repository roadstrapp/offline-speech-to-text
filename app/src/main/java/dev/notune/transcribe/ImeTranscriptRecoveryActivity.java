package dev.notune.transcribe;

import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Private recovery surface used only when a voice-keyboard insert is uncertain. */
public final class ImeTranscriptRecoveryActivity extends AppCompatActivity {
    static final String EXTRA_ALREADY_INSERTED = "already_inserted";
    private TextView transcript;
    private Button copy;
    private Button keep;
    private Button delete;
    private final ExecutorService recoveryIo = Executors.newSingleThreadExecutor();
    private PendingTranscriptRecovery displayed;
    private int loadGeneration;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_ime_transcript_recovery);
        TextView heading = findViewById(R.id.ime_recovery_heading);
        ViewCompat.setAccessibilityHeading(heading, true);
        TextView explanation = findViewById(R.id.ime_recovery_explanation);
        if (getIntent().getBooleanExtra(EXTRA_ALREADY_INSERTED, false)) {
            explanation.setText(R.string.ime_recovery_explanation_inserted);
        }
        transcript = findViewById(R.id.ime_recovery_text);
        copy = findViewById(R.id.ime_recovery_copy);
        keep = findViewById(R.id.ime_recovery_keep);
        delete = findViewById(R.id.ime_recovery_delete);
        copy.setOnClickListener(v -> copyAndClear());
        keep.setOnClickListener(v -> finish());
        delete.setOnClickListener(v -> confirmDelete());
    }

    @Override protected void onResume() {
        super.onResume();
        loadRecord();
    }

    private void loadRecord() {
        int generation = ++loadGeneration;
        displayed = null;
        transcript.setText(R.string.ime_recovery_loading);
        copy.setEnabled(false);
        keep.setVisibility(View.VISIBLE);
        delete.setVisibility(View.GONE);
        recoveryIo.execute(() -> {
            PendingTranscriptRecovery pending = PendingImeTranscriptStore.readRecovery(this);
            runOnUiThread(() -> renderLoaded(generation, pending));
        });
    }

    private void renderLoaded(int generation, PendingTranscriptRecovery pending) {
        if (generation != loadGeneration || isFinishing() || isDestroyed()) return;
        displayed = pending;
        if (pending == null || pending.text == null) {
            boolean damaged = pending != null;
            transcript.setText(damaged
                    ? R.string.ime_recovery_damaged : R.string.ime_recovery_unavailable);
            copy.setEnabled(false);
            keep.setVisibility(View.GONE);
            delete.setVisibility(damaged ? View.VISIBLE : View.GONE);
        } else {
            transcript.setText(pending.text);
            copy.setEnabled(true);
            keep.setVisibility(View.VISIBLE);
            delete.setVisibility(View.VISIBLE);
        }
        delete.setEnabled(pending != null);
    }

    private void copyAndClear() {
        PendingTranscriptRecovery record = displayed;
        if (record == null || record.text == null) {
            loadRecord();
            return;
        }
        try {
            if (!TranscriptClipboard.copy(this, record.text)) {
                Toast.makeText(this, R.string.ime_recovery_copy_failed, Toast.LENGTH_LONG).show();
                return;
            }
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, R.string.ime_recovery_copy_failed, Toast.LENGTH_LONG).show();
            return;
        }
        clearDisplayed(record, true);
    }

    private void confirmDelete() {
        PendingTranscriptRecovery record = displayed;
        if (record == null) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ime_recovery_delete_title)
                .setMessage(R.string.ime_recovery_delete_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.ime_recovery_delete,
                        (dialog, which) -> clearDisplayed(record, false))
                .show();
    }

    private void clearDisplayed(PendingTranscriptRecovery record, boolean copied) {
        copy.setEnabled(false);
        delete.setEnabled(false);
        recoveryIo.execute(() -> {
            PendingTranscriptFiles.ClearResult result =
                    PendingImeTranscriptStore.clearRecovery(this, record);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result == PendingTranscriptFiles.ClearResult.FAILED) {
                    copy.setEnabled(displayed != null && displayed.text != null);
                    delete.setEnabled(displayed != null);
                    Toast.makeText(this, R.string.ime_recovery_clear_failed,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                if (copied) {
                    Toast.makeText(this, R.string.ime_recovery_copied, Toast.LENGTH_SHORT).show();
                }
                if (result == PendingTranscriptFiles.ClearResult.CHANGED) {
                    loadRecord();
                } else {
                    finish();
                }
            });
        });
    }

    @Override protected void onDestroy() {
        recoveryIo.shutdownNow();
        super.onDestroy();
    }
}
