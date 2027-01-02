package dev.notune.transcribe;

import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.autofill.AutofillId;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputBinding;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import androidx.annotation.RequiresApi;

import java.util.Objects;

/** Main-thread, process-local handoff for a correction after switching keyboards. */
final class ImeCorrectionTracker {
    private static final long LIFETIME_MS = 60_000L;
    // Android may destroy the service instance as it switches to the other IME.
    private static Insertion returning;
    private static final Handler HANDOFF_HANDLER = new Handler(Looper.getMainLooper());
    private static final Runnable EXPIRE_HANDOFF = () -> returning = null;

    private Insertion insertion;
    private Insertion returned;

    static final class Editor {
        private final String packageName;
        private final IBinder bindingToken;
        private final int fieldId;
        private final int inputType;
        private final AutofillId viewId;

        private Editor(EditorInfo info, IBinder bindingToken, AutofillId viewId) {
            packageName = info.packageName;
            fieldId = info.fieldId;
            inputType = info.inputType;
            this.bindingToken = bindingToken;
            this.viewId = viewId;
        }

        private boolean matches(Editor other) {
            return other != null && fieldId == other.fieldId && inputType == other.inputType
                    && packageName.equals(other.packageName)
                    && bindingToken.equals(other.bindingToken) && Objects.equals(viewId, other.viewId);
        }
    }

    private static final class Insertion {
        final Editor editor;
        final ImeCorrectionOffer capture;
        final long expiresAt;

        Insertion(Editor editor, ImeCorrectionOffer capture) {
            this.editor = editor;
            this.capture = capture;
            expiresAt = SystemClock.elapsedRealtime() + LIFETIME_MS;
        }

        boolean matches(Editor current) {
            return SystemClock.elapsedRealtime() < expiresAt && editor.matches(current);
        }
    }

    static Editor editor(EditorInfo info, InputBinding binding) {
        if (Build.VERSION.SDK_INT < 31 || info == null
                || (info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
                || ImeTextEdit.isSensitiveEditor(info.inputType, info.imeOptions)
                || (info.inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT
                || info.packageName == null || info.packageName.isEmpty()
                || binding == null || binding.getConnectionToken() == null) return null;

        AutofillId viewId = Build.VERSION.SDK_INT >= 36 ? info.getAutofillId() : null;
        if (viewId == null && (info.fieldId == View.NO_ID || info.fieldId == 0)) return null;
        return new Editor(info, binding.getConnectionToken(), viewId);
    }

    void acknowledge(Editor editor, InputConnection connection, String inserted) {
        if (editor == null || inserted.length() >= ImeCorrectionOffer.TEXT_LIMIT) return;
        if (Build.VERSION.SDK_INT < 31) return;
        SurroundingText text = readField(connection);
        if (text == null || text.getSelectionStart() != text.getSelectionEnd()) return;
        ImeCorrectionOffer capture = ImeCorrectionOffer.capture(text.getText().toString(),
                text.getSelectionStart(), inserted, editor.viewId != null);
        if (capture != null) insertion = new Insertion(editor, capture);
    }

    void switchingAway(Editor editor) {
        clearHandoff();
        if (insertion == null || !insertion.matches(editor)) return;
        returning = insertion;
        HANDOFF_HANDLER.postDelayed(EXPIRE_HANDOFF,
                Math.max(0, insertion.expiresAt - SystemClock.elapsedRealtime()));
        insertion = null;
    }

    void startInput(Editor editor, boolean restarting) {
        returned = null;
        if (!restarting || (insertion != null && !insertion.matches(editor))) insertion = null;
        if (returning != null && !returning.matches(editor)) clearHandoff();
    }

    PersonalCorrections.Rule inspectReturn(Editor editor, InputConnection connection) {
        returned = returning;
        clearHandoff();
        PersonalCorrections.Rule rule = currentRule(editor, connection);
        if (rule == null) returned = null;
        return rule;
    }

    PersonalCorrections.Rule currentRule(Editor editor, InputConnection connection) {
        if (returned == null || !returned.matches(editor) || Build.VERSION.SDK_INT < 31) return null;
        SurroundingText text = readField(connection);
        return text == null ? null : returned.capture.compare(text.getText().toString());
    }

    long remainingMillis() {
        Insertion current = returned != null ? returned : insertion;
        return current == null ? 0 : Math.max(0, current.expiresAt - SystemClock.elapsedRealtime());
    }

    void clearLocal() {
        insertion = null;
        returned = null;
    }

    private static void clearHandoff() {
        HANDOFF_HANDLER.removeCallbacks(EXPIRE_HANDOFF);
        returning = null;
    }

    @RequiresApi(31)
    private static SurroundingText readField(InputConnection connection) {
        if (connection == null) return null;
        try {
            SurroundingText text = connection.getSurroundingText(
                    ImeCorrectionOffer.TEXT_LIMIT, ImeCorrectionOffer.TEXT_LIMIT, 0);
            return text != null && text.getOffset() == 0
                    && text.getText().length() < ImeCorrectionOffer.TEXT_LIMIT ? text : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
