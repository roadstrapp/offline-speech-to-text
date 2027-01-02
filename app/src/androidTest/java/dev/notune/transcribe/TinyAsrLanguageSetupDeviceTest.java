package dev.notune.transcribe;

import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.Layout;
import android.text.format.Formatter;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ListView;

import androidx.appcompat.app.AlertDialog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Exercises the checklist using an injected submitter in the isolated validation app. */
final class TinyAsrLanguageSetupDeviceTest {
    private static final ModelDescriptor WESTERN = ModelCatalog.findByFileName("en-es-it-pt.tzf.gz");
    private static final ModelDescriptor GERMAN = ModelCatalog.findByFileName("fr-de.tzf.gz");
    private static final ModelDescriptor DETECTOR = ModelCatalog.tinyLanguageId();

    static void run(Instrumentation instrumentation) throws Exception {
        check(instrumentation.getTargetContext().getPackageName().equals("app.offlinespeechtotext.validation"),
                "Requires the isolated validation app");
        File root = instrumentation.getTargetContext().getFilesDir();
        check(ModelGuidance.installedPacks(root).isEmpty() && !SpokenLanguages.detectorInstalled(root, WESTERN),
                "Requires a fresh language-pack inventory");
        check(SpokenLanguages.read(root).isEmpty() && SpokenLanguages.fixedHint(root).isEmpty(),
                "Requires an empty language choice");
        File selection = new File(root, "active_model");
        byte[] before = selection.isFile() ? Files.readAllBytes(selection.toPath()) : null;
        ModelsActivity activity = (ModelsActivity) instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), ModelsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        List<TinyAsrLanguageSetupDialog.Consent> submitted = new ArrayList<>();
        AtomicBoolean accepts = new AtomicBoolean(false);
        AtomicReference<AlertDialog> picker = new AtomicReference<>();
        List<ModelDescriptor> fixtures = new ArrayList<>();
        try {
            onMain(instrumentation, () -> {
                activity.setTinyAsrLanguageSetupSubmitter(consent -> {
                    submitted.add(consent);
                    return accepts.get();
                });
                check(activity.findViewById(R.id.btn_models_browse).performClick(), "Cannot browse models");
                View tinyAsr = activity.getWindow().getDecorView().findViewWithTag(ModelCatalog.TINY_ASR);
                check(tinyAsr != null && tinyAsr.performClick(), "Cannot browse TinyASR");
            });
            capture(instrumentation, root, "tinyasr-language-entry.png");
            onMain(instrumentation, () -> {
                View entry = activity.findViewById(R.id.models_tinyasr_language_setup);
                check(entry != null && entry.isShown() && entry.performClick(), "Checklist action missing");
                AlertDialog dialog = activity.openTinyAsrLanguageSetup();
                picker.set(dialog);
                check(!action(dialog).isEnabled(), "An empty choice can submit");
                toggle(dialog, "en");
                toggle(dialog, "de");
                checkEnglishGermanQuote(activity, dialog);
                ListView list = dialog.getListView();
                list.setSelection(position(list, "en"));
            });
            AlertDialog checkedPicker = picker.get();
            waitForWindow(instrumentation, () -> hasVisibleLabel(action(checkedPicker))
                            && hasVisibleLabel(checkedPicker.getButton(AlertDialog.BUTTON_NEGATIVE)),
                    "TinyASR checklist must show the full Download and Cancel buttons");
            waitForWindow(instrumentation, () -> isCheckedRowVisible(checkedPicker, "en")
                            && isCheckedRowVisible(checkedPicker, "de"),
                    "TinyASR checklist must show checked English and German after scrolling");
            capture(instrumentation, root, "tinyasr-language-checklist.png");
            onMain(instrumentation, () -> {
                AlertDialog dialog = picker.get();
                for (String code : Arrays.asList("hi", "sk", "sv")) toggle(dialog, code);
                check(!action(dialog).isEnabled(), "Five packs can submit");
                for (String code : Arrays.asList("hi", "sk", "sv")) toggle(dialog, code);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            });
            instrumentation.waitForIdleSync();
            check(submitted.isEmpty(), "Cancel submitted a plan");
            onMain(instrumentation, () -> {
                AlertDialog previous = picker.getAndSet(activity.openTinyAsrLanguageSetup());
                check(!previous.isShowing() && picker.get() != previous, "Cancel left the checklist open");
                check(has(picker.get(), "en") && has(picker.get(), "de"), "Draft checks lost after Cancel");
                checkEnglishGermanQuote(activity, picker.get());
            });
            AlertDialog reopened = picker.get();
            waitForWindow(instrumentation, () -> reopened.getWindow().getDecorView().hasWindowFocus(),
                    "Reopened TinyASR checklist did not gain window focus before Back");
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            waitForWindow(instrumentation, () -> !reopened.isShowing(),
                    "Focused TinyASR checklist did not close after system Back");
            onMain(instrumentation, () -> {
                check(submitted.isEmpty(), "Back submitted a plan");
                AlertDialog dialog = activity.openTinyAsrLanguageSetup();
                picker.set(dialog);
                check(has(dialog, "en") && has(dialog, "de"), "Draft checks lost after Back");
                checkEnglishGermanQuote(activity, dialog);
                action(dialog).performClick();
                check(dialog.isShowing() && submitted.size() == 1, "Rejected submission lost the draft");
                TinyAsrLanguageSetupDialog.Consent consent = submitted.get(0);
                check(consent.cachedDetector == null, "Missing detector appeared as cached");
                PackCoveragePlan plan = consent.plan;
                check(plan.languages.equals(Arrays.asList("en", "de")), "Checked languages changed");
                check(plan.packs.equals(Arrays.asList(WESTERN, GERMAN)), "Expected two packs");
                check(plan.downloads.equals(Arrays.asList(DETECTOR, WESTERN, GERMAN)), "Incorrect downloads");
            });

            // Sparse files with valid receipts test UI reuse only. The injected submitter cannot load them.
            ModelDescriptor generalDetector = ModelCatalog.languageId();
            for (ModelDescriptor fixture : Arrays.asList(generalDetector, WESTERN, GERMAN)) {
                cacheFixture(root, fixtures, fixture);
            }
            onMain(instrumentation, () -> {
                AlertDialog dialog = picker.get();
                action(dialog).performClick();
                check(submitted.size() == 1 && dialog.isShowing(), "Inventory change bypassed renewed consent");
                check(action(dialog).getText().toString().equals(activity.getString(R.string.dictionary_apply)),
                        "Already installed packs did not switch to Apply");
                action(dialog).performClick();
                check(submitted.size() == 2 && dialog.isShowing(), "Apply did not reach the injected submitter");
                check(submitted.get(1).cachedDetector == generalDetector, "General detector was not captured");
                check(submitted.get(1).plan.downloads.isEmpty(), "Apply requested a download");
            });

            // Install a preferred detector without advancing the selection record to isolate detector equality.
            cacheFixture(root, fixtures, DETECTOR);
            onMain(instrumentation, () -> {
                AlertDialog dialog = picker.get();
                action(dialog).performClick();
                check(submitted.size() == 2 && dialog.isShowing(), "Detector-only change bypassed renewed consent");
                action(dialog).performClick();
                TinyAsrLanguageSetupDialog.Consent consent = submitted.get(2);
                check(consent.cachedDetector == DETECTOR && consent.plan.downloads.isEmpty(), "Compact detector missing");
                check(consent.selectionRevision == submitted.get(1).selectionRevision, "Detector fixture changed revision");
            });

            long revision;
            try (SelectionRevision.Gate gate = SelectionRevision.enter(root)) {
                revision = gate.advance().revision;
            }
            accepts.set(true);
            onMain(instrumentation, () -> {
                AlertDialog dialog = picker.get();
                action(dialog).performClick();
                check(submitted.size() == 3 && dialog.isShowing(), "Revision-only change bypassed renewed consent");
                action(dialog).performClick();
                check(submitted.size() == 4 && !dialog.isShowing(), "Confirmed Apply did not close the picker");
                check(submitted.get(3).selectionRevision == revision, "Accepted consent did not carry the displayed revision");
                check(submitted.get(3).cachedDetector == DETECTOR, "Confirmed consent lost its detector");
            });
            check(SpokenLanguages.read(root).isEmpty() && SpokenLanguages.fixedHint(root).isEmpty(),
                    "The checklist changed language settings before activation");
            byte[] after = selection.isFile() ? Files.readAllBytes(selection.toPath()) : null;
            check(Arrays.equals(before, after), "The checklist changed the active model");
        } finally {
            instrumentation.runOnMainSync(activity::finish);
            try {
                for (ModelDescriptor fixture : fixtures) {
                    Files.deleteIfExists(modelFile(root, fixture).toPath());
                    VerifiedModelProvenance.forget(root, fixture.fileName);
                }
            } finally {
                instrumentation.waitForIdleSync();
            }
        }
    }

    private static void checkEnglishGermanQuote(ModelsActivity activity, AlertDialog dialog) {
        long bytes = DETECTOR.byteSize + WESTERN.byteSize + GERMAN.byteSize;
        check(action(dialog).getText().toString().equals(activity.getString(R.string.ostt_download_size,
                Formatter.formatShortFileSize(activity, bytes))), "Incorrect English and German download size");
    }

    private static void cacheFixture(File root, List<ModelDescriptor> fixtures, ModelDescriptor fixture)
            throws Exception {
        File file = modelFile(root, fixture);
        check(!file.exists(), "Fixture already exists");
        Files.createDirectories(file.getParentFile().toPath());
        fixtures.add(fixture);
        try (RandomAccessFile bytes = new RandomAccessFile(file, "rw")) {
            bytes.setLength(fixture.byteSize);
        }
        VerifiedModelProvenance.markVerified(root, file, fixture);
    }

    private static File modelFile(File root, ModelDescriptor model) {
        return new File(new File(root, model.auxiliary ? ModelInstaller.AUXILIARY_DIRECTORY : "models"), model.fileName);
    }

    private static void capture(Instrumentation instrumentation, File root, String fileName) throws Exception {
        instrumentation.waitForIdleSync();
        Bitmap screenshot = instrumentation.getUiAutomation().takeScreenshot();
        check(screenshot != null, "Cannot capture " + fileName);
        try (FileOutputStream stream = new FileOutputStream(new File(root, fileName))) {
            check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, stream), "Cannot write " + fileName);
        }
    }

    private static Button action(AlertDialog dialog) {
        return dialog.getButton(AlertDialog.BUTTON_POSITIVE);
    }

    private static void toggle(AlertDialog dialog, String code) {
        ListView list = dialog.getListView();
        int position = position(list, code);
        check(list.performItemClick(null, position, list.getItemIdAtPosition(position)), "Cannot select " + code);
    }

    private static boolean has(AlertDialog dialog, String code) {
        ListView list = dialog.getListView();
        return list.isItemChecked(position(list, code));
    }

    private static boolean hasVisibleLabel(Button button) {
        if (!isFullyVisible(button)) return false;
        Layout label = button.getLayout();
        int textHeight = button.getHeight() - button.getCompoundPaddingTop() - button.getCompoundPaddingBottom();
        if (label == null || label.getHeight() > textHeight) return false;
        for (int line = 0; line < label.getLineCount(); line++) {
            if (label.getEllipsisCount(line) > 0) return false;
        }
        return true;
    }

    private static boolean isCheckedRowVisible(AlertDialog dialog, String code) {
        ListView list = dialog.getListView();
        int position = position(list, code);
        int childIndex = position - list.getFirstVisiblePosition();
        return list.isItemChecked(position) && isFullyVisible(list.getChildAt(childIndex));
    }

    private static boolean isFullyVisible(View view) {
        Rect bounds = new Rect();
        return view != null && view.getWidth() > 0 && view.getHeight() > 0 && view.getGlobalVisibleRect(bounds)
                && bounds.width() == view.getWidth() && bounds.height() == view.getHeight();
    }

    private static int position(ListView list, String code) {
        String label = SpokenLanguagesDialog.displayName(code);
        for (int i = 0; i < list.getCount(); i++) {
            if (label.equals(list.getItemAtPosition(i))) return i;
        }
        throw new AssertionError("Language absent: " + code);
    }

    private static void waitForWindow(Instrumentation instrumentation, BooleanSupplier ready, String timeoutMessage) {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        AtomicBoolean met = new AtomicBoolean();
        do {
            onMain(instrumentation, () -> met.set(ready.getAsBoolean()));
            if (met.get()) return;
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(timeoutMessage);
    }

    private static void onMain(Instrumentation instrumentation, Runnable operation) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { operation.run(); }
            catch (RuntimeException | AssertionError error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
