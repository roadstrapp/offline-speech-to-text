package dev.notune.transcribe;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Intent;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.ScrollView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lets the user pick the speech model: the recommended Parakeet model, or any
 * transcribe.cpp GGUF model imported from a local file. The primary action
 * downloads, verifies, installs, and activates the recommended model inside
 * the app. Browser links and the system file picker remain explicit manual
 * alternatives.
 *
 * The selection is stored as marker files in filesDir (same pattern as the
 * other settings), read by the Rust engine loader:
 *   - {@code active_model}: file name of the GGUF under {@code files/models/},
 *     absent/empty = bundled model when present, otherwise no model.
 *   - {@code model_language}: optional language hint for GGUF models.
 */
public class ModelsActivity extends AppCompatActivity {
    private static final String TAG = "ModelsActivity";
    private static final int REQ_PICK_MODEL = 301;
    /** Keep this much free space beyond the model file itself. */
    private static final long FREE_SPACE_MARGIN = 64L * 1024 * 1024;
    private static final ModelDownloadLifecycle DOWNLOAD_LIFECYCLE =
            new ModelDownloadLifecycle();
    private static final ModelImportLifecycle IMPORT_LIFECYCLE =
            new ModelImportLifecycle();
    private static final String DOWNLOAD_ORIGIN_RECOMMENDED = "recommended";
    private static final String DOWNLOAD_ORIGIN_CATALOG = "catalog";

    static {
        NativeLibraries.load();
    }

    /** One entry in the curated download list. Names are proper nouns and stay
     *  untranslated; descriptions are string resources so they localize. */
    private static final class ModelLink {
        final String name;
        final int descRes;
        final String size;
        final String url;

        ModelLink(String name, int descRes, String size, String url) {
            this.name = name;
            this.descRes = descRes;
            this.size = size;
            this.url = url;
        }
    }

    private static final class CatalogRow {
        final Button action;
        final View progressArea;
        final ProgressBar progress;
        final TextView progressText;

        CatalogRow(Button action, View progressArea, ProgressBar progress,
                   TextView progressText) {
            this.action = action;
            this.progressArea = progressArea;
            this.progress = progress;
            this.progressText = progressText;
        }
    }


    private LinearLayout modelList;
    private LinearLayout downloadCatalog;
    private Spinner catalogFamilySpinner;
    private final List<Button> catalogDownloadButtons = new ArrayList<>();
    private final Map<String, CatalogRow> catalogRows = new LinkedHashMap<>();
    private final List<String> catalogFamilies = new ArrayList<>();
    private TextView statusText;
    private TextView activeSummaryText;
    private View importArea;
    private ProgressBar importBar;
    private TextView importText;
    private Button importButton;
    private Button retryButton;
    private Button downloadButton;
    private TextView recommendationText;
    private Spinner goalSpinner;
    private ModelDescriptor recommendedModel;
    private boolean recommendationUsesInstalledModel;
    private View recommendedProgressArea;
    private ProgressBar recommendedProgress;
    private TextView recommendedProgressText;
    private Spinner languageSpinner;
    private List<String> languageTags = new ArrayList<>();
    private com.google.android.material.materialswitch.MaterialSwitch translateSwitch;

    private boolean recommendationUsesBundledModel;
    private static final int PAGE_HOME = 0;
    private static final int PAGE_INSTALLED = 1;
    private static final int PAGE_BROWSE = 2;
    private static final int PAGE_PREFERENCES = 3;
    private static final String STATE_PAGE = "models_page";
    private int page = PAGE_HOME;
    private View transferCard;
    private TextView transferText;
    private ProgressBar transferBar;
    private final ModelDownloadLifecycle.Observer downloadObserver = this::renderDownloadState;
    private final ModelImportLifecycle.Observer importObserver = this::renderImportState;
    private final AtomicBoolean manualReloadInFlight = new AtomicBoolean(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { handleBackNavigation(); }
        });
        setContentView(R.layout.activity_models);

        modelList = findViewById(R.id.model_list);
        downloadCatalog = findViewById(R.id.download_catalog);
        catalogFamilySpinner = findViewById(R.id.spinner_catalog_family);
        statusText = findViewById(R.id.txt_model_status);
        activeSummaryText = findViewById(R.id.text_active_model_summary);
        importArea = findViewById(R.id.import_area);
        importBar = findViewById(R.id.import_progress);
        importText = findViewById(R.id.txt_import);
        importButton = findViewById(R.id.btn_import);
        retryButton = findViewById(R.id.btn_model_retry);
        downloadButton = findViewById(R.id.btn_download_recommended);
        recommendationText = findViewById(R.id.text_model_recommendation);
        goalSpinner = findViewById(R.id.spinner_model_goal);
        recommendedProgressArea = findViewById(R.id.recommended_download_progress_area);
        recommendedProgress = findViewById(R.id.recommended_download_progress);
        recommendedProgressText = findViewById(R.id.txt_recommended_download_progress);
        languageSpinner = findViewById(R.id.spinner_language);

        translateSwitch = findViewById(R.id.switch_translate);
        transferCard = findViewById(R.id.card_transfer);
        transferText = findViewById(R.id.text_transfer);
        transferBar = findViewById(R.id.bar_transfer);
        findViewById(R.id.btn_cancel_transfer)
                .setOnClickListener(v -> DOWNLOAD_LIFECYCLE.cancel());
        findViewById(R.id.btn_models_language)
                .setOnClickListener(v -> showPage(PAGE_PREFERENCES));
        findViewById(R.id.btn_models_installed)
                .setOnClickListener(v -> showPage(PAGE_INSTALLED));
        findViewById(R.id.btn_models_browse)
                .setOnClickListener(v -> showPage(PAGE_BROWSE));
        findViewById(R.id.btn_models_import)
                .setOnClickListener(v -> {
                    if (!DOWNLOAD_LIFECYCLE.isRunning() && !IMPORT_LIFECYCLE.isRunning())
                        importButton.performClick();
                });
        findViewById(R.id.btn_models_preferences)
                .setOnClickListener(v -> showPage(PAGE_PREFERENCES));
        com.google.android.material.appbar.MaterialToolbar modelToolbar = findViewById(R.id.toolbar);
        modelToolbar.getMenu().add(0, R.id.btn_models_browse, 0, R.string.models_other_models);
        modelToolbar.getMenu().add(0, R.id.btn_models_import, 1, R.string.models_import_short);
        modelToolbar.getMenu().add(0, R.id.btn_models_preferences, 2, R.string.models_preferences);
        modelToolbar.getMenu().add(0, R.id.models_network_settings, 3, R.string.models_remove_network_action);
        modelToolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.models_network_settings) { openAppSettings(); return true; }
            View action = findViewById(item.getItemId());
            if (action == null || !action.isEnabled()) return false;
            action.performClick();
            return true;
        });
        LinearLayout pageContent = (LinearLayout) findViewById(R.id.card_recommendation).getParent();
        View recommendation = findViewById(R.id.card_recommendation);
        View[] navigation = new View[] {findViewById(R.id.btn_models_installed),
                findViewById(R.id.btn_models_browse), findViewById(R.id.btn_models_import),
                findViewById(R.id.btn_models_preferences)};
        for (View item : navigation) pageContent.removeView(item);
        int afterRecommendation = pageContent.indexOfChild(recommendation) + 1;
        for (View item : navigation) pageContent.addView(item, afterRecommendation++);
        ((com.google.android.material.appbar.MaterialToolbar) findViewById(R.id.toolbar))
                .setNavigationIcon(R.drawable.ic_arrow_back);
        ((com.google.android.material.appbar.MaterialToolbar) findViewById(R.id.toolbar))
                .setNavigationContentDescription(R.string.models_back);
        ((com.google.android.material.appbar.MaterialToolbar) findViewById(R.id.toolbar))
                .setNavigationOnClickListener(v -> handleBackNavigation());

        importButton.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_PICK_MODEL);
        });

        findViewById(R.id.btn_model_links).setOnClickListener(v -> showLinksDialog());
        findViewById(R.id.btn_custom_terms).setOnClickListener(v ->
                startActivity(new Intent(this, CustomTermsActivity.class)));
        // Bundled builds switch locally. Small developer builds use this tap
        // as explicit consent for a verified download; browsing websites stays
        // a separate, clearly secondary action below manual import.
        downloadButton.setOnClickListener(v -> {
            if (recommendedModel == null) return;
            if (recommendationUsesBundledModel) {
                selectModel(null);
            } else if (recommendationUsesInstalledModel) {
                selectModel(recommendedModel.fileName);
            } else {
                beginDownload(recommendedModel, DOWNLOAD_ORIGIN_RECOMMENDED);
            }
        });
        findViewById(R.id.btn_recommended_details).setOnClickListener(v -> {
            if (recommendedModel != null) showModelDetails(recommendedModel);
        });
        findViewById(R.id.btn_cancel_recommended_download)
                .setOnClickListener(v -> DOWNLOAD_LIFECYCLE.cancel());
        retryButton.setOnClickListener(v -> {
            if (!manualReloadInFlight.compareAndSet(false, true)) return;
            retryButton.setEnabled(false);
            showModelStatus(getString(R.string.models_loading));
            // JNI captures the activity reference and performs model reset/load
            // on its own Rust worker thread; this call itself returns promptly.
            reloadModelNative(this);
        });

        setupLanguageSpinner();
        setupSpokenLanguages();
        setupThreadsSpinner();
        setupGoalSpinner();
        setupDownloadCatalog();

        translateSwitch.setChecked(!readConfig("model_translate").isEmpty());
        translateSwitch.setOnCheckedChangeListener((btn, checked) -> {
            writeConfig("model_translate", checked ? "1" : "");
            updateRecommendation();
            showModelStatus(getString(R.string.models_loading));
            reloadModelNative(this);
        });
        refreshList();
        updateRecommendation();
        showPage(savedInstanceState == null ? PAGE_HOME
                : savedInstanceState.getInt(STATE_PAGE, PAGE_HOME));
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt(STATE_PAGE, page);
        super.onSaveInstanceState(outState);
    }

    private boolean hasInstalledModels;

    private void showPage(int next) {
        if (next < PAGE_HOME || next > PAGE_PREFERENCES) next = PAGE_HOME;
        page = next;
        android.view.Menu options = ((com.google.android.material.appbar.MaterialToolbar)
                findViewById(R.id.toolbar)).getMenu();
        for (int index = 0; index < options.size(); index++) {
            android.view.MenuItem option = options.getItem(index);
            option.setVisible(option.getItemId() == R.id.models_network_settings
                    ? next == PAGE_PREFERENCES : next == PAGE_HOME);
        }

        findViewById(R.id.btn_models_language).setVisibility(next == PAGE_HOME ? View.VISIBLE : View.GONE);
        findViewById(R.id.btn_models_installed).setVisibility(View.GONE);
        findViewById(R.id.btn_models_browse).setVisibility(View.GONE);
        findViewById(R.id.btn_models_import).setVisibility(View.GONE);
        findViewById(R.id.btn_models_preferences).setVisibility(View.GONE);
        findViewById(R.id.card_recommendation).setVisibility(
                (next == PAGE_HOME && !hasInstalledModels && !transferBusy()) || next == PAGE_PREFERENCES ? View.VISIBLE : View.GONE);
        ((TextView) findViewById(R.id.text_models_recommendation_heading)).setText(
                next == PAGE_PREFERENCES ? R.string.models_goal_heading : R.string.models_recommended_section);
        recommendationText.setVisibility(next == PAGE_HOME ? View.VISIBLE : View.GONE);
        downloadButton.setVisibility(next == PAGE_HOME && recommendedModel != null
                ? View.VISIBLE : View.GONE);
        findViewById(R.id.btn_recommended_details).setVisibility(
                next == PAGE_HOME && recommendedModel != null ? View.VISIBLE : View.GONE);
        findViewById(R.id.spinner_model_goal).setVisibility(
                next == PAGE_PREFERENCES ? View.VISIBLE : View.GONE);
        findViewById(R.id.card_installed_models).setVisibility(next == PAGE_INSTALLED || (next == PAGE_HOME && hasInstalledModels) ? View.VISIBLE : View.GONE);
        findViewById(R.id.card_download_catalog).setVisibility(next == PAGE_BROWSE ? View.VISIBLE : View.GONE);
        findViewById(R.id.card_manual_models).setVisibility(
                next == PAGE_INSTALLED || next == PAGE_BROWSE ? View.VISIBLE : View.GONE);
        findViewById(R.id.card_model_language).setVisibility(
                next == PAGE_PREFERENCES ? View.VISIBLE : View.GONE);
        findViewById(R.id.card_model_threads).setVisibility(
                next == PAGE_PREFERENCES ? View.VISIBLE : View.GONE);
        ((com.google.android.material.appbar.MaterialToolbar) findViewById(R.id.toolbar)).setTitle(
                next == PAGE_HOME ? R.string.models_title : next == PAGE_INSTALLED
                        ? R.string.models_active_section : next == PAGE_BROWSE
                        ? R.string.models_catalog_section : R.string.models_preferences);
        ((ScrollView) findViewById(R.id.models_scroll)).smoothScrollTo(0, 0);
    }

    private void handleBackNavigation() {
        if (page != PAGE_HOME) {
            showPage(PAGE_HOME);
            return;
        }
        if (DOWNLOAD_LIFECYCLE.isRunning()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.models_cancel_leave_title)
                    .setMessage(R.string.models_cancel_leave_body)
                    .setNegativeButton(R.string.models_stay, null)
                    .setPositiveButton(R.string.models_cancel_and_leave, (dialog, which) -> {
                        DOWNLOAD_LIFECYCLE.cancel();
                        finish();
                    }).show();
            return;
        }
        if (IMPORT_LIFECYCLE.isRunning()) {
            new MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.models_import_leave_body)
                    .setPositiveButton(R.string.models_stay, null).show();
            return;
        }
        finish();
    }

    @Override
    protected void onStart() {
        super.onStart();
        DOWNLOAD_LIFECYCLE.attach(downloadObserver);
        IMPORT_LIFECYCLE.attach(importObserver);
        refreshList();
    }

    @Override
    protected void onStop() {
        DOWNLOAD_LIFECYCLE.detach(downloadObserver);
        IMPORT_LIFECYCLE.detach(importObserver);
        super.onStop();
    }

    private void setupDownloadCatalog() {
        catalogFamilies.clear();
        catalogFamilies.add(getString(R.string.models_catalog_all));
        LinkedHashSet<String> families = new LinkedHashSet<>();
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            families.add(model.architecture);
        }
        catalogFamilies.addAll(families);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, catalogFamilies);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        catalogFamilySpinner.setAdapter(adapter);
        int defaultFamily = catalogFamilies.indexOf("Parakeet");
        if (defaultFamily >= 0) catalogFamilySpinner.setSelection(defaultFamily, false);
        catalogFamilySpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(
                    AdapterView<?> parent, View view, int position, long id) {
                renderDownloadCatalog();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        renderDownloadCatalog();
    }

    private void setupGoalSpinner() {
        List<String> labels = Arrays.asList(
                getString(R.string.models_goal_balanced),
                getString(R.string.models_goal_compact),
                getString(R.string.models_goal_multilingual),
                getString(R.string.models_goal_translate),
                getString(R.string.models_goal_quality));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        goalSpinner.setAdapter(adapter);
        goalSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(
                    AdapterView<?> parent, View view, int position, long id) {
                updateRecommendation();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
    }

    private ModelRecommendation.Goal selectedGoal() {
        if (goalSpinner == null) return ModelRecommendation.Goal.BALANCED;
        switch (goalSpinner.getSelectedItemPosition()) {
            case 1: return ModelRecommendation.Goal.COMPACT;
            case 2: return ModelRecommendation.Goal.MULTILINGUAL;
            case 3: return ModelRecommendation.Goal.TRANSLATE;
            case 4: return ModelRecommendation.Goal.QUALITY;
            default: return ModelRecommendation.Goal.BALANCED;
        }
    }

    private void renderDownloadCatalog() {
        if (downloadCatalog == null || catalogFamilySpinner == null) return;
        downloadCatalog.removeAllViews();
        catalogDownloadButtons.clear();
        catalogRows.clear();
        int position = catalogFamilySpinner.getSelectedItemPosition();
        String selected = position > 0 && position < catalogFamilies.size()
                ? catalogFamilies.get(position) : null;
        boolean busy = DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning();
        ModelRecommendation.DeviceProfile device = currentDeviceProfile();
        boolean builtInAvailable = hasBuiltInModelAvailable();
        ModelDownloadLifecycle.Snapshot download = DOWNLOAD_LIFECYCLE.snapshot();
        List<ModelDescriptor> visibleModels = new ArrayList<>();
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            boolean isRunningModel = download.state == ModelDownloadLifecycle.State.RUNNING
                    && model.id.equals(download.modelId);
            if (selected != null && !selected.equals(model.architecture) && !isRunningModel) continue;
            visibleModels.add(model);
        }
        visibleModels.sort(Comparator.comparing((ModelDescriptor model) -> model.architecture)
                .thenComparingLong(model -> model.byteSize));
        String renderedFamily = null;
        for (ModelDescriptor model : visibleModels) {
            if (!model.architecture.equals(renderedFamily)) {
                renderedFamily = model.architecture;
                addFamilyHeader(renderedFamily);
            }
            View row = getLayoutInflater().inflate(
                    R.layout.item_model_download, downloadCatalog, false);
            ((TextView) row.findViewById(R.id.txt_download_model_name))
                    .setText(ModelPresentation.shortName(model));
            ((TextView) row.findViewById(R.id.txt_download_model_meta)).setText(
                    Formatter.formatShortFileSize(this, model.byteSize));
            String guidance = deviceFitLabel(ModelGuidance.fit(model, device));
            if (ModelCatalog.CANARY_FLASH_FILE.equals(model.fileName)) {
                guidance = getString(R.string.models_canary_flash_guidance, guidance);
            }
            if (ModelCatalog.GRANITE_5_FILE.equals(model.fileName)) {
                guidance = getString(R.string.models_granite_guidance, guidance);
            }
            ((TextView) row.findViewById(R.id.txt_download_model_guidance)).setText(guidance);
            row.findViewById(R.id.btn_download_details)
                    .setOnClickListener(v -> showModelDetails(model));
            Button action = row.findViewById(R.id.btn_download_model);
            File installed = new File(modelsDir(), model.fileName);
            boolean builtIn = builtInAvailable
                    && DefaultModelContract.FILE_NAME.equals(model.fileName);
            boolean verified = VerifiedModelProvenance.isVerified(
                    getFilesDir(), installed, model);
            boolean cpuCompatible = device.arm64
                    && (!model.requiresDotProduct || device.dotProduct)
                    && (!model.requiresFp16 || device.fp16);
            boolean enoughRam = device.totalRamBytes >= model.minimumRamBytes;
            boolean enoughStorage = device.freeStorageBytes >= model.minimumFreeBytes;
            ModelDownloadLifecycle.Snapshot downloadSnapshot = DOWNLOAD_LIFECYCLE.snapshot();
            boolean failedHere = downloadSnapshot.state == ModelDownloadLifecycle.State.FAILED
                    && model.id.equals(downloadSnapshot.modelId);
            if (builtIn) {
                action.setText(BuildConfig.HAS_BUNDLED_MODEL
                        ? R.string.models_included : R.string.models_installed);
            } else if (verified) {
                action.setText(R.string.models_installed);
            } else if (!cpuCompatible) {
                action.setText(R.string.models_device_unsupported);
            } else if (!enoughRam) {
                action.setText(R.string.models_needs_memory);
            } else if (!enoughStorage) {
                action.setText(R.string.models_needs_storage);
            } else if (failedHere) {
                action.setText(R.string.models_retry_download);
            } else {
                action.setText(R.string.models_download);
            }
            action.setEnabled(!builtIn && !verified && !busy
                    && cpuCompatible && enoughRam && enoughStorage);
            action.setOnClickListener(v -> beginDownload(model, DOWNLOAD_ORIGIN_CATALOG));
            row.findViewById(R.id.btn_cancel_model_download)
                    .setOnClickListener(v -> DOWNLOAD_LIFECYCLE.cancel());
            catalogDownloadButtons.add(action);
            catalogRows.put(model.id, new CatalogRow(
                    action,
                    row.findViewById(R.id.model_download_progress_area),
                    row.findViewById(R.id.model_download_progress),
                    row.findViewById(R.id.txt_model_download_progress)));
            downloadCatalog.addView(row);
        }
        renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
    }

    private void showModelDetails(ModelDescriptor model) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_details_title)
                .setMessage(getString(R.string.models_details_body,
                        model.displayName, model.fileName,
                        Formatter.formatShortFileSize(this, model.byteSize),
                        model.languages.size(), model.backend, model.licenseId, model.sourceUrl))
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private void addFamilyHeader(String family) {
        View header = getLayoutInflater().inflate(
                R.layout.item_model_family_header, downloadCatalog, false);
        ((TextView) header.findViewById(R.id.txt_model_family_name)).setText(
                getString(R.string.models_family_title, family));
        ((TextView) header.findViewById(R.id.txt_model_family_desc)).setText(
                familyDescriptionRes(family));
        downloadCatalog.addView(header);
    }

    private int familyDescriptionRes(String family) {
        switch (family) {
            case "Parakeet": return R.string.models_family_parakeet;
            case "Whisper": return R.string.models_family_whisper;
            case "Canary": return R.string.models_family_canary;
            case "Moonshine": return R.string.models_family_moonshine;
            case "GigaAM": return R.string.models_family_gigaam;
            case "MedASR": return R.string.models_family_medasr;
            case "Granite": return R.string.models_family_granite;
            case "Nemotron": return R.string.models_family_nemotron;
            default: return R.string.models_family_specialist;
        }
    }

    private String sizeTierLabel(ModelDescriptor.SizeTier tier) {
        switch (tier) {
            case COMPACT: return getString(R.string.models_size_compact);
            case PHONE_FRIENDLY: return getString(R.string.models_size_phone);
            case LARGE: return getString(R.string.models_size_large);
            default: return getString(R.string.models_size_very_large);
        }
    }

    private String deviceFitLabel(ModelGuidance.DeviceFit fit) {
        switch (fit) {
            case GOOD: return getString(R.string.models_fit_good);
            case DEMANDING: return getString(R.string.models_fit_demanding);
            case NOT_ENOUGH_RAM: return getString(R.string.models_fit_memory);
            case NOT_ENOUGH_STORAGE: return getString(R.string.models_fit_storage);
            default: return getString(R.string.models_fit_unsupported);
        }
    }

    // --- Language selection -------------------------------------------------

    /**
     * Locales offered in the language dropdown. The empty tag is the model's
     * automatic mode; display names come from {@link Locale#getDisplayName()},
     * so they follow the device language without needing translations. Tags a
     * model doesn't support are never presented as an automatic recommendation.
     */
    static final String[] LANGUAGE_TAGS = {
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
            "yue",
    };

    private void setupLanguageSpinner() {
        String stored = readConfig("model_language");
        boolean explicitlyAutomatic = stored.equalsIgnoreCase("auto");
        if (explicitlyAutomatic) stored = "";

        List<String> tags = new ArrayList<>(Arrays.asList(LANGUAGE_TAGS));
        // A value from an older version (free-text field) stays selectable.
        if (!stored.isEmpty() && !tags.contains(stored)) {
            tags.add(stored);
        }
        languageTags = tags;

        // A fresh install has no model from which to infer a useful default.
        // Seed the visible choice from the phone locale so recommendation can
        // choose a compatible family before the first download.
        if (stored.isEmpty() && !hasAnyUsableModel() && !explicitlyAutomatic) {
            stored = bestSupportedDeviceLanguage(tags);
            if (!stored.isEmpty()) writeConfig("model_language", stored);
        }

        List<String> labels = new ArrayList<>(tags.size());
        for (String tag : tags) {
            labels.add(tag.isEmpty()
                    ? getString(R.string.models_language_auto)
                    : Locale.forLanguageTag(tag).getDisplayName() + " (" + tag + ")");
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        languageSpinner.setAdapter(adapter);
        languageSpinner.setSelection(Math.max(0, tags.indexOf(stored)), false);
        languageSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String tag = tags.get(position);
                updateRecommendation();
                if (tag.equals(readConfig("model_language"))) return;
                writeConfig("model_language", tag);
                ModelDescriptor activeModel = activeKnownModel();
                snackbar(getString(!tag.isEmpty() && activeModel != null
                        && !activeModel.supportsLanguage(tag)
                        ? R.string.models_language_requires_model
                        : R.string.models_language_saved));
                showModelStatus(getString(R.string.models_loading));
                reloadModelNative(ModelsActivity.this);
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
    private void setupSpokenLanguages() {
        findViewById(R.id.btn_spoken_languages).setOnClickListener(v -> {
            if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
            ModelDescriptor active = activeKnownModel();
            if (active != null && active.languageChoice == ModelDescriptor.Capability.UNSUPPORTED) {
                try {
                    SpokenLanguages.write(getFilesDir(), java.util.Collections.emptyList());
                    setupLanguageSpinner();
                    updateSpokenLanguagesUi();
                    reloadModelNative(ModelsActivity.this);
                } catch (IOException error) { snackbar(getString(R.string.spoken_languages_save_failed)); }
                return;
            }
            List<String> codes = new ArrayList<>();
            for (String tag : LANGUAGE_TAGS) {
                if (!tag.isEmpty()) codes.add(Locale.forLanguageTag(tag).getLanguage());
            }
            SpokenLanguagesDialog.show(this, getFilesDir(), codes, () -> {
                setupLanguageSpinner();
                updateSpokenLanguagesUi();
                showModelStatus(getString(R.string.models_loading));
                reloadModelNative(ModelsActivity.this);
            });
        });
        updateSpokenLanguagesUi();
    }

    private void updateSpokenLanguagesUi() {
        Button button = findViewById(R.id.btn_spoken_languages);
        TextView unavailable = findViewById(R.id.text_spoken_languages_unavailable);
        Button canaryAction = findViewById(R.id.btn_spoken_languages_canary);
        ModelDescriptor active = activeKnownModel();
        boolean ignoresChoice = active != null
                && active.languageChoice == ModelDescriptor.Capability.UNSUPPORTED;
        String summary = SpokenLanguagesDialog.summary(getFilesDir());
        button.setText(summary == null
                ? getString(R.string.spoken_languages_button)
                : getString(R.string.spoken_languages_button_set, summary));
        if (ignoresChoice && summary != null) button.setText(R.string.spoken_languages_clear_list);
        button.setEnabled(!ignoresChoice || summary != null);
        languageSpinner.setEnabled(summary == null || ignoresChoice);
        languageSpinner.setAlpha(summary == null || ignoresChoice ? 1f : 0.5f);
        unavailable.setVisibility(ignoresChoice ? View.VISIBLE : View.GONE);
        canaryAction.setVisibility(ignoresChoice ? View.VISIBLE : View.GONE);
        if (!ignoresChoice) return;
        unavailable.setText(getString(R.string.spoken_languages_unavailable,
                ModelPresentation.nameForFile(active.fileName)));
        ModelDescriptor canary = ModelCatalog.findByFileName("canary-1b-v2-Q4_K_M.gguf");
        boolean installed = canary != null && new File(modelsDir(), canary.fileName).isFile();
        canaryAction.setText(installed
                ? R.string.spoken_languages_use_canary : R.string.spoken_languages_get_canary);
        canaryAction.setOnClickListener(v -> {
            if (installed) selectModel(canary.fileName); else showPage(PAGE_BROWSE);
        });
    }

    private static String bestSupportedDeviceLanguage(List<String> tags) {
        Locale device = Locale.getDefault();
        String exact = device.toLanguageTag();
        if (tags.contains(exact)) return exact;
        for (String tag : tags) {
            if (!tag.isEmpty() && Locale.forLanguageTag(tag).getLanguage()
                    .equals(device.getLanguage())) return tag;
        }
        return "";
    }

    private boolean hasAnyUsableModel() {
        return SpeechModelInventory.hasUsableModel(
                getFilesDir(), BuildConfig.HAS_BUNDLED_MODEL);
    }

    // --- Inference threads --------------------------------------------------

    /**
     * CPU thread count for inference, stored in {@code model_threads}. Empty =
     * automatic (the engine derives it from the CPU topology). Offered values
     * cover the realistic range on phones; the engine treats anything invalid
     * as automatic.
     */
    private void setupThreadsSpinner() {
        Spinner spinner = findViewById(R.id.spinner_threads);
        String stored = readConfig("model_threads");

        List<String> values = new ArrayList<>(
                Arrays.asList("", "1", "2", "3", "4", "5", "6", "8"));
        if (!stored.isEmpty() && !values.contains(stored)) {
            values.add(stored);
        }

        List<String> labels = new ArrayList<>(values.size());
        for (String v : values) {
            labels.add(v.isEmpty() ? getString(R.string.models_threads_auto) : v);
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(Math.max(0, values.indexOf(stored)), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String value = values.get(position);
                if (value.equals(readConfig("model_threads"))) return;
                writeConfig("model_threads", value);
                showModelStatus(getString(R.string.models_loading));
                reloadModelNative(ModelsActivity.this);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    // --- Model list -------------------------------------------------------

    private File modelsDir() {
        File dir = new File(getFilesDir(), "models");
        dir.mkdirs();
        return dir;
    }

    private ModelDescriptor activeKnownModel() {
        String active = readConfig("active_model");
        if (active.isEmpty() && hasBuiltInModelAvailable()) {
            return ModelCatalog.verifiedDefault();
        }
        return ModelCatalog.findByFileName(active);
    }

    private boolean hasBuiltInModelAvailable() {
        return BuildConfig.HAS_BUNDLED_MODEL
                || SpeechModelInventory.hasRetainedBuiltInModel(getFilesDir());
    }

    private String readConfig(String name) {
        File f = new File(getFilesDir(), name);
        if (!f.exists()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private void writeConfig(String name, String value) {
        File f = new File(getFilesDir(), name);
        if (value == null || value.isEmpty()) {
            f.delete();
            return;
        }
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + name, e);
        }
    }

    private void refreshList() {
        updateSpokenLanguagesUi();
        modelList.removeAllViews();
        String active = readConfig("active_model");

        List<String> names = new ArrayList<>();
        File[] files = modelsDir().listFiles(
                (dir, name) -> name.toLowerCase(Locale.ROOT).endsWith(".gguf"));
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) names.add(f.getName());
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        if (!active.isEmpty() && names.remove(active)) names.add(0, active);

        // If the active model's file has disappeared, clear the selection.
        if (!active.isEmpty() && !names.contains(active)) {
            try {
                ImportedModelSelection.deactivate(getFilesDir());
            } catch (IOException error) {
                snackbar(getString(R.string.models_select_failed));
            }
            active = "";
        }

        if (hasBuiltInModelAvailable()) {
            addModelRow(getString(R.string.models_builtin),
                    getString(BuildConfig.HAS_BUNDLED_MODEL
                            ? R.string.models_builtin_sub
                            : R.string.models_builtin_retained_sub),
                    null, active.isEmpty());
        }
        for (String name : names) {
            ModelDescriptor descriptor = ModelCatalog.findByFileName(name);
            boolean verified = descriptor != null && VerifiedModelProvenance.isVerified(
                    getFilesDir(), new File(modelsDir(), name), descriptor);
            String subtitle = name.equals(active) ? getString(R.string.models_in_use)
                    : getString(verified ? R.string.models_provenance_verified
                    : R.string.models_imported_short);
            if (!verified) subtitle = getString(R.string.models_imported_short)
                    + (name.equals(active) ? " · " + getString(R.string.models_in_use) : "")
                    + "\n" + name;
            addModelRow(verified ? ModelPresentation.nameForFile(name)
                    : ModelPresentation.importedName(name), subtitle, name, name.equals(active));
        }
        boolean installedNow = !names.isEmpty() || hasBuiltInModelAvailable();
        if (hasInstalledModels != installedNow) {
            hasInstalledModels = installedNow;
            showPage(page);
        }
        updateActiveSummary(active, names);
        updateCapabilityControls(active);
        renderDownloadCatalog();
    }

    private void updateCapabilityControls(String active) {
        boolean knownUnsupported = isVerifiedDefault(new File(modelsDir(), active))
                || (active.isEmpty() && hasBuiltInModelAvailable());
        findViewById(R.id.translate_row).setVisibility(
                knownUnsupported ? View.GONE : View.VISIBLE);
        updateCustomTermsSummary();
    }

    private void updateCustomTermsSummary() {
        TextView summary = findViewById(R.id.text_custom_terms_summary);
        int hintCount = 0;
        try {
            hintCount = CustomTerms.read(getFilesDir()).terms.size();
        } catch (IOException | CustomTerms.InvalidTermsException ignored) {
            // The editor exposes recovery for invalid data. Do not include
            // custom-term content or validation detail in diagnostic logs.
        }
        int correctionCount = 0;
        try {
            correctionCount = PersonalCorrections.read(getFilesDir()).rules.size();
        } catch (IOException | PersonalCorrections.InvalidCorrectionsException ignored) {
            // Same fail-closed recovery contract as the editor and native reader.
        }
        boolean correctionsActive = correctionCount > 0
                && PersonalCorrections.isEnabled(getFilesDir());
        summary.setText(getString(R.string.custom_dictionary_summary,
                hintCount, correctionCount,
                getString(correctionsActive
                        ? R.string.personal_corrections_on
                        : R.string.personal_corrections_off)));
    }

    private void updateRecommendation() {
        if (recommendationText == null || languageSpinner == null || goalSpinner == null) return;
        recommendationUsesBundledModel = false;
        recommendationUsesInstalledModel = false;
        recommendedModel = null;
        String languageTag = "";
        int position = languageSpinner.getSelectedItemPosition();
        if (position >= 0 && position < languageTags.size()) languageTag = languageTags.get(position);
        String languageLabel = languageSpinner.getSelectedItem() == null
                ? getString(R.string.models_language_auto)
                : languageSpinner.getSelectedItem().toString();
        String shortLanguage = languageTag.isEmpty() ? getString(R.string.models_language_auto)
                : Locale.forLanguageTag(languageTag).getDisplayName(Locale.getDefault());
        ((Button) findViewById(R.id.btn_models_language)).setText(
                getString(R.string.models_language_choice, shortLanguage));
        boolean wantsTranslation = selectedGoal() == ModelRecommendation.Goal.TRANSLATE
                || (translateSwitch != null && translateSwitch.isChecked());
        ModelRecommendation.Result result = ModelRecommendation.recommend(
                currentDeviceProfile(), new ModelRecommendation.Request(
                        languageTag, wantsTranslation, selectedGoal()));
        if (result.status == ModelRecommendation.Status.RECOMMENDED) {
            recommendedModel = result.model;
            downloadButton.setVisibility(page == PAGE_HOME ? View.VISIBLE : View.GONE);
            String fit = ModelGuidance.fit(result.model, currentDeviceProfile())
                    == ModelGuidance.DeviceFit.GOOD
                    ? getString(R.string.models_fit_short_good)
                    : getString(R.string.models_fit_short_demanding);
            recommendationText.setText(getString(R.string.models_recommendation_short,
                    ModelPresentation.shortName(result.model), fit,
                    Formatter.formatShortFileSize(this, result.model.byteSize)));
            findViewById(R.id.btn_recommended_details).setVisibility(
                    page == PAGE_HOME ? View.VISIBLE : View.GONE);
            boolean isDefault = DefaultModelContract.FILE_NAME.equals(result.model.fileName);
            if (hasBuiltInModelAvailable() && isDefault) {
                recommendationUsesBundledModel = true;
                boolean bundledActive = readConfig("active_model").isEmpty();
                downloadButton.setText(bundledActive
                        ? (BuildConfig.HAS_BUNDLED_MODEL
                                ? R.string.models_included : R.string.models_installed)
                        : (BuildConfig.HAS_BUNDLED_MODEL
                                ? R.string.models_use_included : R.string.models_use_installed));
                downloadButton.setEnabled(!bundledActive && !transferBusy());
                return;
            }
            File installed = new File(modelsDir(), result.model.fileName);
            boolean verified = VerifiedModelProvenance.isVerified(
                    getFilesDir(), installed, result.model);
            boolean active = result.model.fileName.equals(readConfig("active_model"));
            if (verified && active) {
                recommendationUsesInstalledModel = true;
                downloadButton.setText(R.string.models_installed);
                downloadButton.setEnabled(false);
                return;
            }
            downloadButton.setEnabled(!transferBusy());
            if (verified) {
                recommendationUsesInstalledModel = true;
                downloadButton.setText(R.string.models_use_installed);
            } else if (DOWNLOAD_LIFECYCLE.snapshot().state
                    == ModelDownloadLifecycle.State.FAILED
                    && result.model.id.equals(DOWNLOAD_LIFECYCLE.snapshot().modelId)) {
                downloadButton.setText(R.string.models_retry_download);
            } else {
                downloadButton.setText(R.string.models_download_and_use);
            }
        } else {
            findViewById(R.id.btn_recommended_details).setVisibility(View.GONE);
            downloadButton.setVisibility(View.GONE);
            recommendationText.setText(getString(R.string.models_recommendation_none,
                    recommendationReason(result)));
            downloadButton.setText(R.string.models_download_and_use);
            downloadButton.setEnabled(false);
        }
        renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
    }

    private ModelRecommendation.DeviceProfile currentDeviceProfile() {
        boolean arm64 = false;
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) arm64 = true;
        }
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        boolean optimizedBackend = NativeLibraries.supportsOptimizedBackend();
        return new ModelRecommendation.DeviceProfile(
                arm64,
                optimizedBackend,
                optimizedBackend,
                memory.totalMem,
                getFilesDir().getUsableSpace(),
                null);
    }

    private String recommendationReason(ModelRecommendation.Result result) {
        if (result.reasons.contains(ModelRecommendation.Reason.LANGUAGE_UNSUPPORTED)) {
            return getString(R.string.models_reason_language);
        }
        if (result.reasons.contains(ModelRecommendation.Reason.INSUFFICIENT_STORAGE)) {
            return getString(R.string.models_reason_storage);
        }
        if (result.reasons.contains(ModelRecommendation.Reason.INSUFFICIENT_RAM)) {
            return getString(R.string.models_reason_memory);
        }
        return getString(R.string.models_reason_device);
    }

    private void beginDownload(ModelDescriptor model, String origin) {
        if (!hasUsableNetworkAccess()) {
            showNetworkAccessDialog(model, origin, null);
            return;
        }
        startDownload(model, origin);
    }

    private void startDownload(ModelDescriptor model, String origin) {
        if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
        setTransferBusy(true);
        DOWNLOAD_LIFECYCLE.start(model.id, origin, listener ->
                ModelDownloadTask.start(getFilesDir(), model, listener));
    }

    private void renderDownloadState(ModelDownloadLifecycle.Snapshot snapshot) {
        runOnUiThread(() -> {
            if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
            if (snapshot.state == ModelDownloadLifecycle.State.RUNNING) {
                setTransferBusy(true);
                renderProgress(snapshot);
                return;
            }
            if (snapshot.state == ModelDownloadLifecycle.State.IDLE) {
                setTransferBusy(transferBusy());
                renderProgress(snapshot);
                return;
            }

            setTransferBusy(transferBusy());
            renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
            if (snapshot.state == ModelDownloadLifecycle.State.COMPLETE) {
                DOWNLOAD_LIFECYCLE.clearTerminal();
                snackbar(getString(R.string.models_download_done));
                refreshList();
                updateRecommendation();
                showModelStatus(getString(R.string.models_loading));
                reloadModelNative(ModelsActivity.this);
                // Network controls remain on demand in Model preferences.
            } else {
                String failure = snapshot.failure == null || snapshot.failure.trim().isEmpty()
                        ? getString(R.string.models_download_failed_unknown)
                        : snapshot.failure;
                if (DOWNLOAD_LIFECYCLE.consumeFailureAnnouncement()) {
                    snackbar(getString(R.string.models_download_failed, failure));
                    if (!hasUsableNetworkAccess()) {
                        ModelDescriptor model = ModelCatalog.findById(snapshot.modelId);
                        if (model != null) {
                            showNetworkAccessDialog(model, snapshot.origin, failure);
                        }
                    }
                }
                updateRecommendation();
                renderDownloadCatalog();
            }
        });
    }

    private void renderProgress(ModelDownloadLifecycle.Snapshot snapshot) {
        recommendedProgressArea.setVisibility(View.GONE);
        for (CatalogRow row : catalogRows.values()) row.progressArea.setVisibility(View.GONE);
        ModelImportLifecycle.Snapshot importing = IMPORT_LIFECYCLE.snapshot();
        importArea.setVisibility(View.GONE);
        View cancelAction = findViewById(R.id.btn_cancel_transfer);
        if (importing.state == ModelImportLifecycle.State.RUNNING) {
            transferCard.setVisibility(View.VISIBLE);
            transferBar.setVisibility(View.VISIBLE);
            cancelAction.setVisibility(View.GONE);
            transferText.setText(getString(R.string.models_importing,
                    ModelPresentation.importedName(importing.requestedName)));
            transferBar.setIndeterminate(importing.total <= 0L);
            if (importing.total > 0L) transferBar.setProgress((int) Math.min(
                    100L, importing.copied * 100L / importing.total));
            return;
        }
        cancelAction.setVisibility(View.VISIBLE);
        if (snapshot.state == ModelDownloadLifecycle.State.FAILED) {
            transferCard.setVisibility(View.VISIBLE);
            transferBar.setVisibility(View.GONE);
            transferText.setText(getString(R.string.models_download_failed,
                    snapshot.failure == null ? getString(R.string.models_download_failed_unknown)
                            : snapshot.failure));
            Button action = findViewById(R.id.btn_cancel_transfer);
            action.setText(R.string.models_retry_download);
            ModelDescriptor failed = ModelCatalog.findById(snapshot.modelId);
            action.setEnabled(failed != null);
            action.setOnClickListener(v -> {
                if (failed != null) beginDownload(failed, snapshot.origin);
            });
            return;
        }
        if (snapshot.state != ModelDownloadLifecycle.State.RUNNING) {
            transferCard.setVisibility(View.GONE);
            return;
        }
        transferCard.setVisibility(View.VISIBLE);
        transferBar.setVisibility(View.VISIBLE);
        Button cancel = findViewById(R.id.btn_cancel_transfer);
        cancel.setText(R.string.models_cancel_download);
        cancel.setEnabled(true);
        cancel.setOnClickListener(v -> DOWNLOAD_LIFECYCLE.cancel());
        transferBar.setIndeterminate(snapshot.total <= 0L);
        if (snapshot.total > 0L) {
            int percent = (int) Math.min(100L, snapshot.downloaded * 100L / snapshot.total);
            transferBar.setProgress(percent);
            transferText.setText(percent >= 100
                    ? getString(R.string.models_checking_installing)
                    : getString(R.string.models_downloading_progress, percent,
                    Formatter.formatShortFileSize(this, snapshot.downloaded),
                    Formatter.formatShortFileSize(this, snapshot.total)));
        } else {
            transferText.setText(R.string.models_downloading);
        }
        ModelDescriptor transferring = ModelCatalog.findById(snapshot.modelId);
        if (transferring != null) transferText.setText(getString(R.string.models_named_transfer,
                ModelPresentation.shortName(transferring), transferText.getText()));
    }

    private void setModelChoiceControlsEnabled(boolean enabled) {
        goalSpinner.setEnabled(enabled);
        languageSpinner.setEnabled(enabled);
        translateSwitch.setEnabled(enabled);
    }

    private void setTransferBusy(boolean busy) {
        findViewById(R.id.card_recommendation).setVisibility(
                page == PAGE_PREFERENCES || (page == PAGE_HOME && !hasInstalledModels && !busy)
                        ? View.VISIBLE : View.GONE);
        importButton.setEnabled(!busy);
        findViewById(R.id.btn_models_import).setEnabled(!busy);
        android.view.MenuItem importOption = ((com.google.android.material.appbar.MaterialToolbar)
                findViewById(R.id.toolbar)).getMenu().findItem(R.id.btn_models_import);
        if (importOption != null) importOption.setEnabled(!busy);
        catalogFamilySpinner.setEnabled(!busy);
        setModelChoiceControlsEnabled(!busy);
        if (busy) {
            downloadButton.setEnabled(false);
            for (Button button : catalogDownloadButtons) button.setEnabled(false);
        }
    }

    private boolean hasUsableNetworkAccess() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.INTERNET)
                != PackageManager.PERMISSION_GRANTED) return false;
        ConnectivityManager manager =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return false;
        Network active = manager.getActiveNetwork();
        NetworkCapabilities capabilities = active == null
                ? null : manager.getNetworkCapabilities(active);
        // VALIDATED is intentionally not required: Android validation can lag
        // or be suppressed by a VPN/proxy even when the explicit HTTPS
        // download will work. Let the transport report those failures.
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void showNetworkAccessDialog(ModelDescriptor model, String origin, String failure) {
        String message = getString(R.string.models_network_body);
        if (failure != null && !failure.trim().isEmpty()) {
            message += "\n\n" + getString(R.string.models_download_failed, failure);
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_network_title)
                .setMessage(message)
                .setPositiveButton(R.string.models_open_app_settings,
                        (dialog, which) -> openAppSettings())
                .setNegativeButton(R.string.models_retry_download,
                        (dialog, which) -> beginDownload(model, origin))
                .setNeutralButton(android.R.string.cancel, null)
                .show();
    }

    private void openAppSettings() {
        Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
        startActivity(settings);
    }

    @Override
    protected void onDestroy() {
        if (DOWNLOAD_LIFECYCLE.isRunning()
                && ModelDownloadLifecycle.shouldCancelOnDestroy(isChangingConfigurations())) {
            DOWNLOAD_LIFECYCLE.cancel();
        }
        super.onDestroy();
    }

    private void updateActiveSummary(String active, List<String> names) {
        boolean selected = (active.isEmpty() && hasBuiltInModelAvailable())
                || (!active.isEmpty() && names.contains(active));
        activeSummaryText.setVisibility(selected ? View.GONE : View.VISIBLE);
        if (!selected) activeSummaryText.setText(names.isEmpty()
                ? R.string.models_active_none : R.string.models_choose_installed);
    }

    /** Adds one selectable row; {@code fileName} is null for the built-in model. */
    private void addModelRow(String title, String subtitle, String fileName, boolean checked) {
        View row = getLayoutInflater().inflate(R.layout.item_model, modelList, false);
        ((TextView) row.findViewById(R.id.txt_model_name)).setText(title);
        ((TextView) row.findViewById(R.id.txt_model_sub)).setText(subtitle);
        RadioButton radio = row.findViewById(R.id.radio_model);
        radio.setChecked(checked);
        row.setOnClickListener(v -> {
            if (DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning()) {
                snackbar(getString(R.string.models_busy));
                return;
            }
            if (!checked) selectModel(fileName);
        });

        ImageButton delete = row.findViewById(R.id.btn_model_delete);
        row.findViewById(R.id.btn_model_details).setOnClickListener(v -> {
            ModelDescriptor descriptor = ModelCatalog.findByFileName(fileName);
            if (descriptor != null && VerifiedModelProvenance.isVerified(
                    getFilesDir(), new File(modelsDir(), fileName), descriptor)) {
                showModelDetails(descriptor);
            } else if (fileName != null) {
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.models_details_title)
                        .setMessage(fileName + "\n"
                                + Formatter.formatShortFileSize(this,
                                new File(modelsDir(), fileName).length()) + "\n"
                                + getString(R.string.models_provenance_imported))
                        .setPositiveButton(android.R.string.ok, null).show();
            }
        });
        if (fileName == null) row.findViewById(R.id.btn_model_details).setVisibility(View.GONE);
        if (fileName != null) {
            delete.setContentDescription(getString(R.string.models_delete_named, title));
            delete.setOnClickListener(v -> confirmDelete(fileName));
        } else {
            delete.setVisibility(View.GONE);
        }

        modelList.addView(row);
    }

    private boolean transferBusy() {
        return DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning();
    }

    private void selectModel(String fileNameOrNull) {
        if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
        try {
            if (fileNameOrNull == null) {
                ImportedModelSelection.deactivate(getFilesDir());
            } else {
                ImportedModelSelection.activate(getFilesDir(), fileNameOrNull);
            }
        } catch (IOException error) {
            snackbar(getString(R.string.models_select_failed));
            return;
        }
        refreshList();
        updateRecommendation();
        showModelStatus(getString(R.string.models_loading));
        reloadModelNative(this);
    }

    private void confirmDelete(String fileName) {
        if (DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning()) {
            snackbar(getString(R.string.models_busy));
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_delete)
                .setMessage(getString(R.string.models_delete_confirm,
                        ModelPresentation.nameForFile(fileName) + "\n" + fileName))
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    if (DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning()) {
                        snackbar(getString(R.string.models_busy));
                        return;
                    }
                    if (!new File(modelsDir(), fileName).delete()) {
                        snackbar(getString(R.string.models_delete_failed));
                        return;
                    }
                    try {
                        VerifiedModelProvenance.forget(getFilesDir(), fileName);
                    } catch (IOException ignored) {
                        // A marker alone cannot verify the now-missing model.
                    }
                    if (fileName.equals(readConfig("active_model"))) {
                        selectModel(null);
                    } else {
                        refreshList();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private boolean isVerifiedDefault(File model) {
        return VerifiedModelProvenance.isVerified(
                getFilesDir(), model, ModelCatalog.verifiedDefault());
    }


    // --- Download links ----------------------------------------------------

    private void showLinksDialog() {
        List<ModelLink> links = new ArrayList<>();
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            links.add(new ModelLink(model.displayName, R.string.model_desc_source,
                    Formatter.formatShortFileSize(this, model.byteSize), model.sourceUrl));
        }
        links.add(new ModelLink("huggingface.co/handy-computer",
                R.string.model_desc_browse, "", "https://huggingface.co/handy-computer"));
        ArrayAdapter<ModelLink> adapter = new ArrayAdapter<ModelLink>(
                this, R.layout.item_model_link, links) {
            @Override
            public View getView(int position, View convertView, android.view.ViewGroup parent) {
                View row = convertView != null ? convertView
                        : getLayoutInflater().inflate(R.layout.item_model_link, parent, false);
                ModelLink link = links.get(position);
                ((TextView) row.findViewById(R.id.txt_link_name)).setText(link.name);
                ((TextView) row.findViewById(R.id.txt_link_size)).setText(link.size);
                ((TextView) row.findViewById(R.id.txt_link_desc)).setText(link.descRes);
                return row;
            }
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_links_title)
                .setAdapter(adapter, (d, which) -> {
                    Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(links.get(which).url));
                    try {
                        startActivity(view);
                    } catch (android.content.ActivityNotFoundException e) {
                        snackbar(getString(R.string.models_no_browser));
                    }
                })
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    // --- Import ------------------------------------------------------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MODEL || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;

        String name = queryDisplayName(uri);
        long size = querySize(uri);

        if (!ModelInstaller.isSafeModelName(name)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.models_import_bad_title)
                    .setMessage(R.string.models_import_bad_body)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }
        if (size > 0 && getFilesDir().getUsableSpace() < size + FREE_SPACE_MARGIN) {
            snackbar(getString(R.string.models_import_no_space));
            return;
        }

        importModel(uri, name, size);
    }

    private void importModel(Uri uri, String name, long size) {
        if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
        File filesDir = getFilesDir();
        ContentResolver resolver = getApplicationContext().getContentResolver();
        IMPORT_LIFECYCLE.start(name, size, listener -> ModelImportTask.start(
                filesDir, name, size, () -> resolver.openInputStream(uri), listener));
    }

    private void renderImportState(ModelImportLifecycle.Snapshot snapshot) {
        runOnUiThread(() -> {
            if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
            if (snapshot.state == ModelImportLifecycle.State.IDLE) {
                importArea.setVisibility(View.GONE);
                setTransferBusy(transferBusy());
                renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
                return;
            }
            if (snapshot.state == ModelImportLifecycle.State.RUNNING) {
                setTransferBusy(true);
                renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
                return;
            }

            IMPORT_LIFECYCLE.clearTerminal();
            importArea.setVisibility(View.GONE);
            findViewById(R.id.btn_cancel_transfer).setVisibility(View.VISIBLE);
            renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
            setTransferBusy(transferBusy());
            if (snapshot.state == ModelImportLifecycle.State.COMPLETE) {
                snackbar(getString(R.string.models_import_done,
                        ModelPresentation.nameForFile(snapshot.installedName)));
                refreshList();
                updateRecommendation();
                showModelStatus(getString(R.string.models_loading));
                reloadModelNative(this);
            } else {
                snackbar(getString(snapshot.failure
                        == ModelImportTask.Failure.DEFAULT_MODEL_MISMATCH
                        ? R.string.models_import_default_mismatch
                        : R.string.models_import_failed));
                refreshList();
                updateRecommendation();
            }
        });
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query display name", e);
        }
        return uri.getLastPathSegment();
    }

    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query size", e);
        }
        return -1;
    }

    private void snackbar(String message) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG).show();
    }

    // Called from Rust with load progress ("Loading model...", "Ready", "Error: ...").
    public void onStatusUpdate(String status) {
        runOnUiThread(() -> {
            showModelStatus(status);
            if (!status.startsWith("Loading") && manualReloadInFlight.getAndSet(false)) {
                retryButton.setEnabled(true);
            }
        });
    }

    private void showModelStatus(String status) {
        boolean ready = "Ready".equals(status);
        boolean failed = status.startsWith("Error:");
        statusText.setText(status);
        statusText.setVisibility(ready ? View.GONE : View.VISIBLE);
        retryButton.setVisibility(failed ? View.VISIBLE : View.GONE);
    }

    private native String loadedModelPathNative();
    private native String loadedModelConfigurationNative();

    private native void reloadModelNative(ModelsActivity activity);
}
