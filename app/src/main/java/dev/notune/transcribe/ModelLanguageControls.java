package dev.notune.transcribe;

import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** The language page: one fixed language or "Languages I speak", and what the active model does with them. */
final class ModelLanguageControls {
    interface Host {
        ModelDescriptor activeModel();
        boolean isVerified(ModelDescriptor model);
        boolean busy();
        String readConfig(String name);
        void writeConfig(String name, String value);
        /** Recommendations depend on the saved languages. */
        void languagesChanged();
        void reload();
        void showMessage(int message);
        void open(ModelDescriptor model);
        void use(ModelDescriptor model);
    }

    /**
     * Locales offered in the language dropdown. The empty tag is the model's
     * automatic mode; display names come from {@link Locale#getDisplayName()},
     * so they follow the device language without needing translations. Tags a
     * model doesn't support are never presented as an automatic recommendation.
     */
    private static final String[] TAGS = {
            "", "bg-BG", "hr-HR", "cs-CZ", "da-DK", "nl-NL", "en-US", "en-GB",
            "et-EE", "fi-FI", "fr-FR", "de-DE", "el-GR", "hu-HU", "it-IT",
            "lv-LV", "lt-LT", "mt-MT", "pl-PL", "pt-PT", "pt-BR", "ro-RO",
            "ru-RU", "sk-SK", "sl-SI", "es-ES", "sv-SE", "uk-UA",
            "ar-SA", "zh-CN", "hi-IN", "ja-JP", "ko-KR", "tr-TR", "ca", "id",
            "vi", "he", "ms", "ta", "no", "th", "ur", "la", "mi", "ml", "cy",
            "te", "fa", "bn", "sr", "az", "kn", "mk", "br", "eu", "is", "hy",
            "ne", "mn", "bs", "kk", "sq", "sw", "gl", "mr", "pa", "si", "km",
            "sn", "yo", "so", "af", "oc", "ka", "be", "tg", "sd", "gu", "am",
            "yi", "lo", "uz", "fo", "ht", "ps", "tk", "nn", "sa", "lb", "my",
            "bo", "tl", "mg", "as", "tt", "haw", "ln", "ha", "ba", "jw", "su",
            "yue", "or",
    };

    private final AppCompatActivity activity;
    private final Host host;
    private final Spinner hintSpinner;
    private List<String> hintTags = new ArrayList<>();

    ModelLanguageControls(AppCompatActivity activity, Host host) {
        this.activity = activity;
        this.host = host;
        hintSpinner = activity.findViewById(R.id.spinner_language);
    }

    void setup() {
        setupHint();
        setupList();
    }

    /** Shows languages saved elsewhere, such as while adding a language pack. */
    void refresh() {
        setupHint();
        update();
    }

    /** The fixed language shown in the dropdown; empty for automatic. */
    String selectedTag() {
        int position = hintSpinner.getSelectedItemPosition();
        return position >= 0 && position < hintTags.size() ? hintTags.get(position) : "";
    }

    /** While a transfer runs; {@link #update} enables them again. */
    void disable() {
        hintSpinner.setEnabled(false);
        activity.findViewById(R.id.btn_spoken_languages).setEnabled(false);
        activity.findViewById(R.id.btn_spoken_languages_canary).setEnabled(false);
    }

    private void setupHint() {
        String stored = host.readConfig("model_language");
        if (stored.equalsIgnoreCase("auto")) stored = "";
        hintSpinner.setOnItemSelectedListener(null);

        List<String> tags = new ArrayList<>(Arrays.asList(TAGS));
        // A value from an older version (free-text field) stays selectable.
        if (!stored.isEmpty() && !tags.contains(stored)) {
            tags.add(stored);
        }
        hintTags = tags;

        List<String> labels = new ArrayList<>(tags.size());
        for (String tag : tags) {
            labels.add(tag.isEmpty()
                    ? activity.getString(R.string.models_language_auto)
                    : Locale.forLanguageTag(tag).getDisplayName() + " (" + tag + ")");
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                activity, R.layout.models_spinner, labels);
        adapter.setDropDownViewResource(R.layout.models_spinner_option);
        hintSpinner.setAdapter(adapter);
        hintSpinner.setSelection(Math.max(0, tags.indexOf(stored)), false);
        hintSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String tag = tags.get(position);
                synchronized (SpokenLanguages.class) {
                    String prior = host.readConfig("model_language");
                    if (tag.equals(prior) || (tag.isEmpty() && "auto".equalsIgnoreCase(prior))) return;
                    host.writeConfig("model_language", tag.isEmpty() ? "auto" : tag);
                }
                host.languagesChanged();
                ModelDescriptor activeModel = host.activeModel();
                host.showMessage(!tag.isEmpty() && activeModel != null
                        && !activeModel.supportsLanguage(tag)
                        ? R.string.models_unsupported_language
                        : R.string.models_language_saved);
                update();
                host.reload();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    /**
     * "Languages I speak": with two or more the single-language spinner is superseded, because
     * each recording picks its language from that list.
     */
    private void setupList() {
        activity.findViewById(R.id.btn_spoken_languages).setOnClickListener(v -> {
            if (host.busy()) { host.showMessage(R.string.models_busy); return; }
            ModelDescriptor active = host.activeModel();
            if (active != null && active.languageChoice == ModelDescriptor.Capability.UNSUPPORTED) {
                try {
                    SpokenLanguages.write(activity.getFilesDir(), java.util.Collections.emptyList());
                    setupHint();
                    host.languagesChanged();
                    update();
                    host.reload();
                } catch (IOException error) { host.showMessage(R.string.spoken_languages_save_failed); }
                return;
            }
            List<String> codes = new ArrayList<>();
            for (String tag : TAGS) {
                if (!tag.isEmpty()) codes.add(Locale.forLanguageTag(tag).getLanguage());
            }
            codes.removeAll(SpokenLanguages.NOT_DETECTED);
            SpokenLanguagesDialog.show(activity, activity.getFilesDir(), codes, active, () -> {
                setupHint();
                host.languagesChanged();
                update();
                host.reload();
            });
        });
        update();
    }

    void update() {
        Button button = activity.findViewById(R.id.btn_spoken_languages);
        TextView unavailable = activity.findViewById(R.id.text_spoken_languages_unavailable);
        Button other = activity.findViewById(R.id.btn_spoken_languages_canary);
        ModelDescriptor active = host.activeModel();
        boolean ignoresChoice = active != null
                && active.languageChoice == ModelDescriptor.Capability.UNSUPPORTED;
        String summary = SpokenLanguagesDialog.summary(activity.getFilesDir());
        button.setText(summary == null
                ? activity.getString(R.string.spoken_languages_button)
                : activity.getString(R.string.spoken_languages_button_set, summary));
        if (ignoresChoice && summary != null) button.setText(R.string.spoken_languages_clear_list);
        button.setEnabled(!ignoresChoice || summary != null);
        hintSpinner.setEnabled(summary == null || ignoresChoice);
        hintSpinner.setAlpha(summary == null || ignoresChoice ? 1f : 0.5f);
        // A pack for the missing language helps more than a model that follows the list.
        ModelDescriptor pack = PackSetup.forMissingLanguages(activity.getFilesDir(), active);
        unavailable.setVisibility(ignoresChoice && pack == null ? View.VISIBLE : View.GONE);
        other.setVisibility(ignoresChoice || pack != null ? View.VISIBLE : View.GONE);
        other.setEnabled(true);
        if (pack != null) {
            other.setText(activity.getString(R.string.models_compare_view, ModelPresentation.shortName(pack)));
            other.setOnClickListener(v -> host.open(pack));
            return;
        }
        if (!ignoresChoice) return;
        unavailable.setText(activity.getString(R.string.spoken_languages_unavailable,
                ModelPresentation.nameForFile(active.fileName)));
        ModelDescriptor canary = ModelCatalog.findByFileName("canary-1b-v2-Q4_K_M.gguf");
        boolean installed = host.isVerified(canary);
        other.setText(installed
                ? R.string.spoken_languages_use_canary : R.string.spoken_languages_get_canary);
        other.setOnClickListener(v -> {
            if (installed) host.use(canary);
            else if (canary != null) host.open(canary);
        });
    }
}
