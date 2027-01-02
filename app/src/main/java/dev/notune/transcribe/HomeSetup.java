package dev.notune.transcribe;

import android.app.Activity;
import android.content.Intent;
import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Render model choices without setting a language, changing a selection or opening a connection. */
final class HomeSetup {
    private final Activity host;
    private final File files;
    private ModelDescriptor suggestion;

    HomeSetup(Activity activity) {
        host = activity;
        files = activity.getFilesDir();
        host.findViewById(R.id.setup_languages).setOnClickListener(v -> languages(true));
        host.findViewById(R.id.nav_models).setOnClickListener(v -> languages(false));
        host.findViewById(R.id.setup_more).setOnClickListener(v -> host.startActivity(setupIntent()));
        host.findViewById(R.id.setup_compare).setOnClickListener(v -> {
            Intent intent = setupIntent().putExtra(ModelsActivity.EXTRA_PAGE, ModelsActivity.PAGE_COMPARE);
            if (suggestion != null) intent.putExtra(ModelsActivity.EXTRA_MODEL_ID, suggestion.id);
            host.startActivity(intent);
        });
        host.findViewById(R.id.setup_download).setOnClickListener(v -> {
            if (suggestion == null || ModelDownloadService.OWNER.isRunning()) {
                host.startActivity(setupIntent());
            } else {
                host.startActivity(ModelsActivity.downloadIntent(host, suggestion));
            }
        });
    }

    private Intent setupIntent() {
        return new Intent(host, ModelsActivity.class).putExtra(ModelsActivity.EXTRA_FROM_SETUP, true);
    }

    private void languages(boolean setup) {
        host.startActivity(new Intent(host, ModelsActivity.class)
                .putExtra(ModelsActivity.EXTRA_PAGE, ModelsActivity.PAGE_LANGUAGE)
                .putExtra(ModelsActivity.EXTRA_FROM_SETUP, setup));
    }

    private String marker(String name) {
        File file = new File(files, name);
        try {
            if (file.isFile() && file.length() <= 512) {
                return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            }
        } catch (IOException ignored) { /* Default to Automatic. */ }
        return "";
    }

    private String languageName(String tag) {
        return Locale.forLanguageTag(tag.replace('_', '-')).getDisplayLanguage(Locale.getDefault());
    }

    private String languageNames(Iterable<String> tags) {
        List<String> names = new ArrayList<>();
        for (String tag : tags) names.add(languageName(tag));
        java.util.Collections.sort(names, java.text.Collator.getInstance());
        return android.icu.text.ListFormatter.getInstance().format(names);
    }

    void render(boolean installed, boolean onHome) {
        host.findViewById(R.id.home_setup).setVisibility(installed ? View.GONE : View.VISIBLE);
        host.findViewById(R.id.home_ready).setVisibility(installed ? View.VISIBLE : View.GONE);
        host.findViewById(R.id.setup_settings).setVisibility(installed ? View.GONE : View.VISIBLE);
        host.findViewById(R.id.home_local).setVisibility(installed ? View.VISIBLE : View.GONE);
        host.findViewById(R.id.main_navigation).setVisibility(installed || !onHome ? View.VISIBLE : View.GONE);
        String hint = marker("model_language");
        List<String> spoken = SpokenLanguages.read(files);
        boolean automatic = hint.isEmpty() || "auto".equalsIgnoreCase(hint);
        String display = spoken.size() > 1 ? languageNames(spoken)
                : automatic ? host.getString(R.string.ostt_auto) : languageName(hint);
        HomeAction settings = host.findViewById(R.id.nav_models);
        settings.setDetail(display);
        if (installed) {
            String name = marker("active_model");
            String title = ModelPresentation.nameForFile(name);
            ModelDescriptor model = ModelCatalog.findByFileName(name.isEmpty()
                    ? DefaultModelContract.FILE_NAME : name);
            if (model != null && ModelGuidance.isEnglishOnly(model)) {
                display = host.getString(R.string.guidance_english);
                settings.setDetail(display);
            } else if (model != null && ModelGuidance.isLanguagePack(model)) {
                List<String> used = ModelGuidance.installedPackLanguages(
                        files, model, spoken, SpokenLanguages.fixedHint(files));
                if (!used.isEmpty()) {
                    // The full name lists the pack's languages, which would repeat the one in use.
                    title = model.architecture;
                    display = languageNames(used);
                    settings.setDetail(display);
                }
            } else if (model != null && ModelGuidance.languageLock(model) == ModelDescriptor.Capability.UNSUPPORTED
                    && ModelGuidance.detection(model) == ModelDescriptor.Capability.SUPPORTED) {
                display = host.getString(R.string.ostt_auto);
            }
            ((Button) host.findViewById(R.id.btn_models)).setText(
                    host.getString(R.string.ostt_active_model, title, display));
            return;
        }
        // Locale helps rank a fresh installation. Explicit Auto remains a separate choice.
        String requested = hint.isEmpty() && spoken.isEmpty() ? Locale.getDefault().toLanguageTag() : hint;
        boolean translate = new File(files, "model_translate").exists();
        ModelRecommendation.Request request = ModelRecommendation.Request.forLanguages(
                requested, spoken, translate, translate ? ModelRecommendation.Goal.TRANSLATE
                        : ModelRecommendation.Goal.BALANCED);
        suggestion = ModelRecommendation.recommend(ModelDevice.profile(host), request).model;
        TextView reason = host.findViewById(R.id.setup_reason);
        TextView name = host.findViewById(R.id.setup_name);
        TextView description = host.findViewById(R.id.setup_description);
        HomeAction languages = host.findViewById(R.id.setup_languages);
        Button download = host.findViewById(R.id.setup_download);
        View more = host.findViewById(R.id.setup_more);
        if (suggestion == null) {
            reason.setVisibility(View.GONE);
            name.setText(R.string.ostt_no_match);
            description.setText(R.string.ostt_no_match_body);
            languages.setLabel(host.getString(R.string.ostt_change_language));
            languages.setDetail(display);
            download.setText(R.string.ostt_more);
        } else {
            reason.setVisibility(View.VISIBLE);
            reason.setText(request.languageTag.isEmpty() ? host.getString(R.string.ostt_generic)
                    : host.getString(R.string.ostt_suggestion, languageName(request.languageTag)));
            name.setText(ModelPresentation.shortName(suggestion));
            description.setText(ModelCatalog.GRANITE_5_FILE.equals(suggestion.fileName)
                    ? R.string.ostt_granite : ModelGuidanceText.subtitle(suggestion));
            int count = suggestion.languages.size();
            languages.setLabel(host.getResources().getQuantityString(R.plurals.ostt_language_count, count, count));
            languages.setDetail(count <= 7 ? languageNames(suggestion.languages)
                    : host.getString(R.string.ostt_change_language));
            String size = Formatter.formatFileSize(host, suggestion.byteSize);
            download.setText(host.getString(R.string.ostt_download_size, size));
        }
        boolean running = ModelDownloadService.OWNER.isRunning();
        if (running) download.setText(R.string.ostt_show_download);
        more.setVisibility(suggestion == null && !running ? View.GONE : View.VISIBLE);
    }
}
