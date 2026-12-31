package dev.notune.transcribe;

import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;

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
        boolean submit(PackCoveragePlan plan);
    }

    private final AppCompatActivity activity;
    private final Set<String> selected;
    private final Function<List<String>, PackCoveragePlan> planFor;
    private final Consumer<ArrayList<String>> draftChanged;
    private final Submitter submitter;
    private final AlertDialog dialog;
    private PackCoveragePlan shownPlan;

    static AlertDialog show(AppCompatActivity activity, List<ModelDescriptor> packs, List<String> draft,
                            Function<List<String>, PackCoveragePlan> planFor,
                            Consumer<ArrayList<String>> draftChanged, Submitter submitter) {
        return new TinyAsrLanguageSetupDialog(activity, packs, draft, planFor, draftChanged, submitter).dialog;
    }

    private TinyAsrLanguageSetupDialog(AppCompatActivity activity, List<ModelDescriptor> packs, List<String> draft,
                                       Function<List<String>, PackCoveragePlan> planFor,
                                       Consumer<ArrayList<String>> draftChanged, Submitter submitter) {
        this.activity = activity;
        this.planFor = planFor;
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
        DefaultLifecycleObserver observer = new DefaultLifecycleObserver() {
            @Override public void onDestroy(LifecycleOwner owner) { dialog.dismiss(); }
        };
        activity.getLifecycle().addObserver(observer);
        dialog.setOnDismissListener(ignored -> activity.getLifecycle().removeObserver(observer));
        Button action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        action.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        action.setOnClickListener(v -> confirm());
        showPlan(planFor.apply(new ArrayList<>(selected)));
    }

    private void select(String language, boolean on) {
        if (on) selected.add(language);
        else selected.remove(language);
        ArrayList<String> draft = new ArrayList<>(selected);
        draftChanged.accept(draft);
        showPlan(planFor.apply(draft));
    }

    private void showPlan(PackCoveragePlan plan) {
        shownPlan = plan;
        Button action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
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
        PackCoveragePlan current = planFor.apply(new ArrayList<>(selected));
        // A changed plan requires a tap on the updated price and files.
        if (current.status != shownPlan.status || !current.packs.equals(shownPlan.packs)
                || !current.downloads.equals(shownPlan.downloads)) {
            showPlan(current);
            return;
        }
        if (!current.unavailableLanguages.isEmpty()) {
            String names = current.unavailableLanguages.stream().map(SpokenLanguagesDialog::displayName)
                    .collect(Collectors.joining(", "));
            new MaterialAlertDialogBuilder(activity)
                    .setMessage(activity.getString(R.string.models_pack_setup_unavailable, names))
                    .setPositiveButton(android.R.string.ok, null).show();
        } else if (current.status == PackCoveragePlan.Status.COVERED && submitter.submit(current)) {
            dialog.dismiss();
        }
    }
}
