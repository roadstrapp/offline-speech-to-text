package dev.notune.transcribe;

import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ScrollView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/** A draft checklist and one explicit consent for all missing TinyASR files. */
final class TinyAsrLanguageSetupDialog {
    interface Submitter {
        /** Accept the exact plan for background work, or leave the checklist open. */
        boolean submit(Consent consent);
    }

    static final class Consent {
        final PackCoveragePlan plan;
        final ModelDescriptor cachedDetector;
        final long selectionRevision;

        Consent(PackCoveragePlan plan, ModelDescriptor cachedDetector, long selectionRevision) {
            this.plan = plan;
            this.cachedDetector = cachedDetector;
            this.selectionRevision = selectionRevision;
        }

        boolean matches(Consent prior) {
            return prior != null && selectionRevision == prior.selectionRevision
                    && cachedDetector == prior.cachedDetector && plan.status == prior.plan.status
                    && plan.languages.equals(prior.plan.languages)
                    && plan.unavailableLanguages.equals(prior.plan.unavailableLanguages)
                    && plan.packs.equals(prior.plan.packs) && plan.downloads.equals(prior.plan.downloads);
        }
    }

    private final AppCompatActivity activity;
    private final Set<String> selected;
    private final Function<List<String>, Consent> consentFor;
    private final Consumer<ArrayList<String>> draftChanged;
    private final Submitter submitter;
    private final AlertDialog dialog;
    private Consent shownConsent;

    static AlertDialog show(AppCompatActivity activity, List<ModelDescriptor> packs, List<String> draft,
                            Function<List<String>, Consent> consentFor,
                            Consumer<ArrayList<String>> draftChanged, Submitter submitter) {
        return new TinyAsrLanguageSetupDialog(activity, packs, draft, consentFor, draftChanged, submitter).dialog;
    }

    private TinyAsrLanguageSetupDialog(AppCompatActivity activity, List<ModelDescriptor> packs, List<String> draft,
                                       Function<List<String>, Consent> consentFor,
                                       Consumer<ArrayList<String>> draftChanged, Submitter submitter) {
        this.activity = activity;
        this.consentFor = consentFor;
        this.draftChanged = draftChanged;
        this.submitter = submitter;
        selected = new LinkedHashSet<>();
        for (String code : draft) {
            String language = PackCoveragePlan.routeCode(code);
            if (!language.isEmpty()) selected.add(language);
        }

        Set<String> available = new LinkedHashSet<>(selected);
        for (ModelDescriptor pack : packs) available.addAll(pack.languages);
        List<String> codes = new ArrayList<>(available);
        codes.sort(Comparator.comparing(SpokenLanguagesDialog::displayName, Collator.getInstance()));
        String[] names = new String[codes.size()];
        boolean[] checked = new boolean[codes.size()];
        for (int i = 0; i < codes.size(); i++) {
            names[i] = SpokenLanguagesDialog.displayName(codes.get(i));
            checked[i] = selected.contains(codes.get(i));
        }
        dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.spoken_languages_title)
                .setMultiChoiceItems(names, checked, (picker, which, on) -> {
                    if (on && selected.size() >= SpokenLanguages.MAX) {
                        checked[which] = false;
                        ((AlertDialog) picker).getListView().setItemChecked(which, false);
                    } else {
                        select(codes.get(which), on);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.dictionary_apply, null)
                .show();
        // AppCompat applies the supplied checks as rows bind. Restore offscreen checks now too.
        ListView list = dialog.getListView();
        for (int i = 0; i < checked.length; i++) {
            if (checked[i]) list.setItemChecked(i, true);
        }
        DefaultLifecycleObserver observer = new DefaultLifecycleObserver() {
            @Override public void onDestroy(LifecycleOwner owner) { dialog.dismiss(); }
        };
        activity.getLifecycle().addObserver(observer);
        dialog.setOnDismissListener(ignored -> activity.getLifecycle().removeObserver(observer));
        Button action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        keepActionButtonsVisible(action);
        action.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        action.setOnClickListener(v -> confirm());
        showConsent(consentFor.apply(new ArrayList<>(selected)));
    }

    private static void keepActionButtonsVisible(Button action) {
        View bar = (View) action.getParent();
        if (!(bar.getParent() instanceof ScrollView)) return;
        ScrollView panel = (ScrollView) bar.getParent();
        panel.setFillViewport(false);
        // Reserve the entire stock action bar before giving the remaining space to the checklist.
        bar.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int height = bottom - top;
            if (panel.getMinimumHeight() != height) panel.setMinimumHeight(height);
        });
    }

    private void select(String language, boolean on) {
        if (on) selected.add(language);
        else selected.remove(language);
        ArrayList<String> draft = new ArrayList<>(selected);
        draftChanged.accept(draft);
        showConsent(consentFor.apply(draft));
    }

    private void showConsent(Consent consent) {
        shownConsent = consent;
        Button action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (consent == null) {
            action.setEnabled(false);
            return;
        }
        PackCoveragePlan plan = consent.plan;
        action.setEnabled(plan.status == PackCoveragePlan.Status.COVERED || !plan.unavailableLanguages.isEmpty());
        if (plan.downloadBytes > 0) {
            action.setText(activity.getString(R.string.ostt_download_size,
                    Formatter.formatShortFileSize(activity, plan.downloadBytes)));
        } else if (plan.status == PackCoveragePlan.Status.PACK_LIMIT
                || plan.status == PackCoveragePlan.Status.LANGUAGE_LIMIT) {
            action.setText(R.string.models_pack_setup_limit);
        } else if (!plan.unavailableLanguages.isEmpty()) {
            action.setText(R.string.models_pack_setup_review);
        } else {
            action.setText(R.string.dictionary_apply);
        }
    }

    private void confirm() {
        List<String> checked = new ArrayList<>(selected);
        Consent currentConsent = consentFor.apply(checked);
        // Any change to the captured inputs requires a new tap on the refreshed choice.
        if (currentConsent == null || !currentConsent.matches(shownConsent)) {
            showConsent(currentConsent);
            return;
        }
        PackCoveragePlan current = shownConsent.plan;
        if (!current.unavailableLanguages.isEmpty()) {
            String names = current.unavailableLanguages.stream().map(SpokenLanguagesDialog::displayName)
                    .collect(Collectors.joining(", "));
            new MaterialAlertDialogBuilder(activity)
                    .setMessage(activity.getString(R.string.models_pack_setup_unavailable, names))
                    .setPositiveButton(android.R.string.ok, null).show();
        } else if (current.status == PackCoveragePlan.Status.COVERED) {
            if (submitter.submit(shownConsent)) dialog.dismiss();
            else showConsent(consentFor.apply(checked));
        }
    }
}
