package dev.notune.transcribe;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.ScrollView;

import androidx.appcompat.app.AlertDialog;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Model browsing and explicit acquisition. The service owns downloads across navigation. */
public class ModelsActivity extends AppCompatActivity {
    private static final String TAG = "ModelsActivity";
    private static final int REQ_PICK_MODEL = 301;
    /** Keep this much free space beyond the model file itself. */
    private static final long FREE_SPACE_MARGIN = 64L * 1024 * 1024;
    private static final ModelDownloadLifecycle DOWNLOAD_LIFECYCLE =
            ModelDownloadService.OWNER;
    private static final ModelImportLifecycle IMPORT_LIFECYCLE =
            new ModelImportLifecycle();
    private static final String DOWNLOAD_ORIGIN_RECOMMENDED = "recommended";
    private static final String DOWNLOAD_ORIGIN_CATALOG = "catalog";
    private static final boolean ENABLE_TINY_ASR_LANGUAGE_SETUP = false;

    static {
        NativeLibraries.load();
    }

    static final String EXTRA_PAGE = "models.page";
    static final String EXTRA_MODEL_ID = "models.id";
    static final String EXTRA_FROM_SETUP = "models.setup";
    private static final String EXTRA_DOWNLOAD = "models.consent";
    static final int PAGE_HOME = 0;
    static final int PAGE_COMPARE = 1;
    static final int PAGE_LANGUAGE = 2;
    static final int PAGE_PREFERENCES = 3;
    static final int PAGE_DETAIL = 4;
    private static final int PAGE_FAMILIES = 5;
    private static final int PAGE_VERSIONS = 6;
    private static final int PAGE_IMPORT = 7;
    private static final int PAGE_IMPORTED = 8;
    private static final String STATE_ROUTES = "models.routes";
    private static final String STATE_TINY_ASR_DRAFT = "models.tinyasr.draft";
    private static final String ARGUMENT = "argument";
    private static final String RIGHT_ID = "right";
    private static final String SCROLL_Y = "scrollY";
    private static final String PACK_QUERY = "packQuery";
    private static final String EXPANDED = "expanded";

    // Consume a setup tap once. Restoring this activity from a saved task or process
    // must not replay a download, even if Android retained the original intent.
    private static String pendingConsent;

    static Intent downloadIntent(Context context, ModelDescriptor model) {
        pendingConsent = java.util.UUID.randomUUID().toString();
        return new Intent(context, ModelsActivity.class)
                .putExtra(EXTRA_FROM_SETUP, true)
                .putExtra(EXTRA_PAGE, PAGE_DETAIL)
                .putExtra(EXTRA_MODEL_ID, model.id)
                .putExtra(EXTRA_DOWNLOAD, pendingConsent);
    }

    private ModelsUi ui;
    private ScrollView scroll;
    private LinearLayout header;
    private LinearLayout actions;
    private LinearLayout modelList;
    private LinearLayout downloadCatalog;
    private EditText packQueryInput;
    private TextView statusText;
    private TextView activeSummaryText;
    private Button importButton;
    private Button retryButton;
    private Button downloadButton;
    private TextView recommendationText;
    private Spinner goalSpinner;
    private ModelDescriptor recommendedModel;
    private boolean recommendationUsesInstalledModel;
    private boolean recommendationUsesBundledModel;
    private ModelLanguageControls languages;
    private com.google.android.material.materialswitch.MaterialSwitch translateSwitch;
    private final Map<String, List<ModelDescriptor>> families = new LinkedHashMap<>();
    private final List<String> installedNames = new ArrayList<>();
    private List<ModelDescriptor> installedPacks = new ArrayList<>();
    private ArrayList<String> tinyAsrDraft;
    private TinyAsrLanguageSetupDialog.Submitter tinyAsrSubmitter;
    private AlertDialog tinyAsrPicker;
    private TinyAsrBatch tinyAsrBatch;
    private TinyAsrBatch.Snapshot interruptedTinyAsr;
    private TinyAsrServiceTransfer.Update tinyAsrUpdate;
    private UUID cancellingTinyAsr;
    private long tinyAsrRecoveryGeneration;
    private boolean attachingTinyAsr;
    private final java.util.function.Consumer<TinyAsrServiceTransfer.Update> tinyAsrObserver =
            this::renderTinyAsrState;
    private String activeFile = "";
    private boolean builtInAvailable;
    private boolean hasInstalledModels;
    private boolean fromSetup;
    private ArrayList<Bundle> routes = new ArrayList<>();
    private int page;
    private boolean expanded;
    private View transferCard;
    private TextView transferText;
    private ProgressBar transferBar;
    private boolean observingDownloads;
    private long modelChoice;
    private final java.util.function.Consumer<String> activationObserver = this::onStatusUpdate;
    private final ModelDownloadLifecycle.Observer downloadObserver = this::renderDownloadState;
    private final ModelImportLifecycle.Observer importObserver = this::renderImportState;
    private final AtomicBoolean manualReloadInFlight = new AtomicBoolean(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModelDownloadService.recoverInterrupted(this);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (packQueryInput != null) togglePackSearch();
                else handleBackNavigation();
            }
        });
        setContentView(R.layout.activity_models);
        OsttNavigation.bind(this, R.id.navigation_models);
        ui = new ModelsUi(this);
        header = findViewById(R.id.models_header);
        actions = findViewById(R.id.models_actions);
        scroll = findViewById(R.id.models_scroll);
        modelList = findViewById(R.id.model_list);
        downloadCatalog = findViewById(R.id.download_catalog);
        statusText = findViewById(R.id.txt_model_status);
        activeSummaryText = findViewById(R.id.text_active_model_summary);
        importButton = findViewById(R.id.btn_import);
        retryButton = findViewById(R.id.btn_model_retry);
        downloadButton = findViewById(R.id.btn_download_recommended);
        recommendationText = findViewById(R.id.text_model_recommendation);
        goalSpinner = findViewById(R.id.spinner_model_goal);
        translateSwitch = findViewById(R.id.switch_translate);
        transferCard = findViewById(R.id.card_transfer);
        transferText = findViewById(R.id.text_transfer);
        transferBar = findViewById(R.id.bar_transfer);
        fromSetup = getIntent().getBooleanExtra(EXTRA_FROM_SETUP, false);
        setupDownloadCatalog();
        if (ENABLE_TINY_ASR_LANGUAGE_SETUP) {
            tinyAsrBatch = new TinyAsrBatch(getFilesDir());
            tinyAsrSubmitter = this::submitTinyAsr;
        }
        int initial = getIntent().getIntExtra(EXTRA_PAGE, PAGE_HOME);
        String modelId = getIntent().getStringExtra(EXTRA_MODEL_ID);
        if (savedInstanceState != null) {
            routes = savedInstanceState.getParcelableArrayList(STATE_ROUTES);
            tinyAsrDraft = savedInstanceState.getStringArrayList(STATE_TINY_ASR_DRAFT);
            expanded = savedInstanceState.getBoolean(EXPANDED);
        } else {
            expanded = initial == PAGE_HOME || getIntent().hasExtra(EXTRA_DOWNLOAD);
        }
        if (routes == null) routes = new ArrayList<>();
        if (routes.isEmpty()) {
            if (initial < PAGE_HOME || initial > PAGE_DETAIL
                    || (initial == PAGE_DETAIL && catalogModel(modelId) == null)) initial = PAGE_HOME;
            routes.add(route(initial, modelId));
        }
        page = current().getInt(EXTRA_PAGE);

        importButton.setOnClickListener(v -> {
            if (transferBusy()) return;
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_PICK_MODEL);
        });
        findViewById(R.id.btn_model_links).setOnClickListener(v -> showLinksDialog());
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
        retryButton.setOnClickListener(v -> {
            if (transferBusy() || !manualReloadInFlight.compareAndSet(false, true)) return;
            retryButton.setEnabled(false);
            showModelStatus(getString(R.string.models_loading));
            reloadModel(this);
        });
        languages = languageControls();
        languages.setup();
        setupThreadsSpinner();
        setupGoalSpinner();
        translateSwitch.setChecked(!readConfig("model_translate").isEmpty());
        translateSwitch.setOnCheckedChangeListener((btn, checked) -> {
            writeConfig("model_translate", checked ? "1" : "");
            updateRecommendation();
            reloadAfterPreferenceChange();
        });
        refreshList();
        if (savedInstanceState != null) restoreScroll();

        String consent = getIntent().getStringExtra(EXTRA_DOWNLOAD);
        if (savedInstanceState == null && consent != null && consent.equals(pendingConsent)) {
            pendingConsent = null;
            ModelDescriptor chosen = catalogModel(modelId);
            if (chosen != null && !isInstalled(chosen) && !transferBusy()) {
                beginDownload(chosen, DOWNLOAD_ORIGIN_RECOMMENDED);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        current().putInt(SCROLL_Y, scroll.getScrollY());
        outState.putParcelableArrayList(STATE_ROUTES, routes);
        outState.putStringArrayList(STATE_TINY_ASR_DRAFT, tinyAsrDraft);
        outState.putBoolean(EXPANDED, expanded);
        super.onSaveInstanceState(outState);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        ui = new ModelsUi(this);
        renderPage();
    }

    private static Bundle route(int page, String argument) {
        Bundle route = new Bundle();
        route.putInt(EXTRA_PAGE, page);
        route.putString(ARGUMENT, argument);
        return route;
    }

    private Bundle current() {
        return routes.get(routes.size() - 1);
    }

    private void showPage(int next) {
        showPage(route(next, null));
    }

    private void showPage(Bundle next) {
        modelChoice++;
        current().putInt(SCROLL_Y, scroll.getScrollY());
        hidePackKeyboard();
        routes.add(next);
        page = next.getInt(EXTRA_PAGE);
        renderPage();
        scroll.scrollTo(0, 0);
    }

    private void restoreScroll() {
        Bundle route = current();
        scroll.post(() -> {
            if (current() == route) scroll.scrollTo(0, route.getInt(SCROLL_Y));
        });
    }

    private void handleBackNavigation() {
        modelChoice++;
        hidePackKeyboard();
        if (IMPORT_LIFECYCLE.isRunning()) {
            new MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.models_import_leave_body)
                    .setPositiveButton(R.string.models_stay, null).show();
        } else if (expanded && hasTransfer()) {
            expanded = false;
            renderPage();
            scroll.scrollTo(0, 0);
        } else if (routes.size() > 1) {
            routes.remove(routes.size() - 1);
            page = current().getInt(EXTRA_PAGE);
            renderPage();
            restoreScroll();
        } else {
            finish();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        observingDownloads = true;
        // A pack installed while this screen was hidden can have added its language.
        languages.refresh();
        ModelDownloadService.observeActivation(activationObserver);
        DOWNLOAD_LIFECYCLE.attach(downloadObserver);
        IMPORT_LIFECYCLE.attach(importObserver);
        if (tinyAsrBatch != null) {
            attachingTinyAsr = true;
            ModelDownloadService.observeTinyAsr(tinyAsrObserver);
            attachingTinyAsr = false;
            recoverTinyAsr();
        }
        refreshList();
    }

    @Override
    protected void onStop() {
        observingDownloads = false;
        tinyAsrRecoveryGeneration++;
        ModelDownloadService.detachTinyAsr(tinyAsrObserver);
        ModelDownloadService.detachActivation(activationObserver);
        DOWNLOAD_LIFECYCLE.detach(downloadObserver);
        IMPORT_LIFECYCLE.detach(importObserver);
        super.onStop();
    }

    private void setupDownloadCatalog() {
        for (String name : Arrays.asList("Granite", "Parakeet", "Whisper", "Canary")) {
            families.put(name, new ArrayList<>());
        }
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            families.computeIfAbsent(model.architecture, key -> new ArrayList<>()).add(model);
        }
        families.values().removeIf(List::isEmpty);
        for (List<ModelDescriptor> models : families.values()) {
            models.sort(Comparator.comparingLong(model -> model.byteSize));
        }
    }

    private ModelDescriptor catalogModel(String id) {
        ModelDescriptor model = ModelCatalog.findById(id);
        return model != null && families.containsKey(model.architecture)
                && families.get(model.architecture).contains(model) ? model : null;
    }

    private void setupGoalSpinner() {
        List<String> labels = Arrays.asList(
                getString(R.string.models_goal_balanced),
                getString(R.string.models_goal_compact),
                getString(R.string.models_goal_multilingual),
                getString(R.string.models_goal_translate),
                getString(R.string.models_goal_quality));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, R.layout.models_spinner, labels);
        adapter.setDropDownViewResource(R.layout.models_spinner_option);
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

    // --- Model browser -----------------------------------------------------

    private void visible(int id, boolean show) {
        findViewById(id).setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private String titleOf(Bundle route) {
        String argument = route.getString(ARGUMENT);
        switch (route.getInt(EXTRA_PAGE)) {
            case PAGE_COMPARE: return getString(R.string.ostt_compare);
            case PAGE_FAMILIES: return getString(R.string.models_families_title);
            case PAGE_VERSIONS: return argument;
            case PAGE_DETAIL: return ModelPresentation.shortName(ModelCatalog.findById(argument));
            case PAGE_IMPORTED: return ModelPresentation.importedName(argument);
            case PAGE_IMPORT: return getString(R.string.models_import_link);
            case PAGE_LANGUAGE: return getString(R.string.ostt_language);
            case PAGE_PREFERENCES: return getString(R.string.models_preferences);
            default: return getString(R.string.ostt_models);
        }
    }

    private void renderPage() {
        boolean busy = transferBusy();
        boolean progress = hasTransfer();
        boolean tinyAsrTransfer = showsTinyAsrTransfer();
        boolean full = progress && (expanded || IMPORT_LIFECYCLE.isRunning());
        boolean home = !full && page == PAGE_HOME;
        boolean preferences = !full && page == PAGE_PREFERENCES;
        boolean packs = !full && page == PAGE_VERSIONS
                && ModelCatalog.TINY_ASR.equals(current().getString(ARGUMENT));
        if (!packs) hidePackKeyboard();
        int packCursor = packQueryInput != null && packQueryInput.hasFocus()
                ? packQueryInput.getSelectionEnd() : -1;
        packQueryInput = null;
        header.removeAllViews();
        actions.removeAllViews();
        downloadCatalog.removeAllViews();
        modelList.removeAllViews();
        visible(R.id.main_navigation, home && !fromSetup);
        visible(R.id.card_model_language, !full && page == PAGE_LANGUAGE);
        visible(R.id.card_model_threads, preferences);
        visible(R.id.card_manual_models, !full && page == PAGE_IMPORT);
        visible(R.id.card_installed_models, home && hasInstalledModels);
        visible(R.id.card_recommendation, !busy && (preferences || (home && !hasInstalledModels)));
        visible(R.id.card_download_catalog, !full);
        importButton.setEnabled(!busy);
        goalSpinner.setEnabled(!busy);
        translateSwitch.setEnabled(!busy);
        findViewById(R.id.spinner_threads).setEnabled(!busy);
        retryButton.setEnabled(!busy && !manualReloadInFlight.get());
        languages.update();
        if (busy) {
            downloadButton.setEnabled(false);
            languages.disable();
        }
        transferCard.setVisibility(progress ? View.VISIBLE : View.GONE);
        if (full) {
            if (tinyAsrTransfer) renderTinyAsrTransferPage();
            else renderTransferPage();
            return;
        }
        if (!home || fromSetup) {
            String previous = routes.size() > 1 ? titleOf(routes.get(routes.size() - 2))
                    : getString(fromSetup ? R.string.ostt_title : page == PAGE_PREFERENCES
                    ? R.string.home_advanced_title : R.string.home_settings_title);
            ui.back(header, previous, this::handleBackNavigation);
        }
        String title = titleOf(current());
        setTitle(title);
        if (!packs) ui.title(header, title, home ? this::compareDefault : null);
        if (progress) {
            LinearLayout recovery = findViewById(R.id.models_recovery);
            recovery.removeAllViews();
            ui.action(recovery, false, getString(R.string.ostt_show_download), 0, () -> {
                expanded = true;
                renderPage();
                scroll.scrollTo(0, 0);
            });
            if (tinyAsrTransfer) renderTinyAsrProgress();
            else renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
        }
        switch (page) {
            case PAGE_HOME: renderHome(); break;
            case PAGE_FAMILIES: renderFamilies(); break;
            case PAGE_VERSIONS: renderVersions(current().getString(ARGUMENT)); break;
            case PAGE_DETAIL: renderDetails(ModelCatalog.findById(current().getString(ARGUMENT))); break;
            case PAGE_IMPORTED: renderImportDetails(current().getString(ARGUMENT)); break;
            case PAGE_COMPARE: renderComparison(); break;
            case PAGE_PREFERENCES:
                ui.action(actions, false, getString(R.string.models_remove_network_action),
                        R.drawable.ostt_lock, this::openAppSettings).setId(R.id.models_network_settings);
                break;
        }
        if (packQueryInput != null && packCursor >= 0) {
            packQueryInput.requestFocus();
            packQueryInput.setSelection(Math.min(packCursor, packQueryInput.length()));
        }
    }

    private String size(ModelDescriptor model) {
        return Formatter.formatShortFileSize(this, model.byteSize);
    }

    private String languageCount(ModelDescriptor model) {
        return getResources().getQuantityString(R.plurals.ostt_language_count,
                model.languages.size(), model.languages.size());
    }

    private String languageSummary(ModelDescriptor model) {
        return ModelGuidance.isEnglishOnly(model) ? getString(R.string.guidance_english) : languageCount(model);
    }

    private String pair(String first, String second) {
        return getString(R.string.models_compact_meta, first, second);
    }

    private void renderHome() {
        if (hasInstalledModels) {
            updateActiveSummary(activeFile, installedNames);
            if (builtInAvailable && activeFile.isEmpty()) addModelRow(null, true);
            if (!activeFile.isEmpty()) addModelRow(activeFile, true);
            boolean installedHeading = false;
            if (builtInAvailable && !activeFile.isEmpty()) {
                ui.section(modelList, R.string.models_active_section, false);
                installedHeading = true;
                addModelRow(null, false);
            }
            boolean packs = installedPacks.contains(activeKnownModel());
            for (String file : installedNames) {
                if (file.equals(activeFile)) continue;
                // Packs work together, so several share one row.
                if (installedPacks.size() > 1 && installedPacks.contains(ModelCatalog.findByFileName(file))) {
                    if (packs) continue;
                    packs = true;
                }
                if (!installedHeading) ui.section(modelList, R.string.models_active_section, false);
                installedHeading = true;
                addModelRow(file, false);
            }
        }
        ui.section(downloadCatalog, R.string.models_other_models, false);
        for (String file : Arrays.asList(ModelCatalog.GRANITE_5_FILE, ModelCatalog.COHERE_2_NANO_FILE,
                "whisper-base-Q4_K_M.gguf",
                DefaultModelContract.FILE_NAME, ModelCatalog.PARAKEET_V2_FILE, "canary-1b-v2-Q4_K_M.gguf")) {
            ModelDescriptor model = ModelCatalog.findByFileName(file);
            if (model == null || catalogModel(model.id) == null || isInstalled(model)
                    || (!hasInstalledModels && model == recommendedModel)) continue;
            ui.row(downloadCatalog, ModelGuidanceText.familyIcon(model.architecture), ModelPresentation.shortName(model),
                    getString(ModelGuidanceText.subtitle(model)), size(model), false,
                    () -> showModelDetails(model)).setTag(model.id);
            ui.divider(downloadCatalog);
        }
        ui.row(downloadCatalog, R.drawable.ostt_layers, getString(R.string.models_families_link),
                null, null, false, () -> showPage(PAGE_FAMILIES)).setId(R.id.btn_models_browse);
        ui.divider(downloadCatalog);
        ui.row(downloadCatalog, R.drawable.models_folder, getString(R.string.models_import_link),
                null, null, false, () -> showPage(PAGE_IMPORT)).setId(R.id.btn_models_import);
        findViewById(R.id.btn_models_import).setEnabled(!transferBusy());
    }

    private void renderFamilies() {
        ui.note(downloadCatalog, 0, getString(R.string.models_families_intro));
        ui.section(downloadCatalog, R.string.models_browse_by_family, false);
        int index = 0;
        for (String family : families.keySet()) {
            if (index++ > 0) ui.divider(downloadCatalog);
            View row = ui.row(downloadCatalog, ModelGuidanceText.familyIcon(family), family,
                    getString(ModelGuidanceText.familyDescription(family, false)), null, false,
                    () -> showPage(route(PAGE_VERSIONS, family)));
            row.setTag(family);
            row.setId(R.id.models_family);
        }
        ui.action(actions, false, getString(R.string.models_import_link), R.drawable.models_folder,
                () -> showPage(PAGE_IMPORT)).setEnabled(!transferBusy());
    }

    private void renderVersions(String family) {
        List<ModelDescriptor> versions = families.get(family);
        if (versions == null) { handleBackNavigation(); return; }
        if (ModelCatalog.TINY_ASR.equals(family)) { renderPacks(versions); return; }
        ui.note(downloadCatalog, 0, getString(ModelGuidanceText.familyDescription(family, true)));
        ui.section(downloadCatalog, R.string.models_versions, false);
        for (ModelDescriptor model : versions) {
            String subtitle = languageSummary(model);
            int separator = model.displayName.lastIndexOf(" · ");
            if (separator > 0) subtitle = pair(subtitle, model.displayName.substring(separator + 3));
            if (isInstalled(model)) subtitle = pair(subtitle, getString(
                    model == activeKnownModel() ? R.string.models_in_use : R.string.models_installed));
            View row = ui.row(downloadCatalog, 0, ModelPresentation.shortName(model),
                    subtitle, size(model), false, () -> showModelDetails(model));
            row.setId(R.id.models_version);
            row.setTag(model.id);
            ui.divider(downloadCatalog);
        }
        if ("Granite".equals(family)) {
            ui.section(downloadCatalog, R.string.models_version_changes, false);
            ui.note(downloadCatalog, R.drawable.models_audio, getString(R.string.models_granite_5_difference));
            ui.note(downloadCatalog, R.drawable.ostt_timer, getString(R.string.models_granite_4_difference));
        }
        if (versions.size() >= 2) {
            ui.action(actions, true, getString(versions.size() == 2 ? R.string.models_compare_both
                    : R.string.models_compare_versions), R.drawable.ostt_compare,
                    () -> compare(versions.get(0), versions.get(1)));
        }
    }

    /** Packs differ only by language, so each row is just its languages. */
    private void renderPacks(List<ModelDescriptor> packs) {
        List<ModelDescriptor> inUse = ModelGuidance.packsInUse(getFilesDir(), activeKnownModel());
        Locale locale = Locale.getDefault();
        List<ModelDescriptor> sorted = PackSetup.sorted(packs, installedPacks::contains,
                PackSetup.wanted(getFilesDir(), locale.getLanguage()));
        Bundle route = current();
        packQueryInput = ui.packTitle(header, ModelCatalog.TINY_ASR, route.getString(PACK_QUERY),
                this::togglePackSearch, query -> {
                    route.putString(PACK_QUERY, query);
                    renderPackMatches(PackLanguageSearch.filter(sorted, query, locale), inUse);
                    scroll.scrollTo(0, 0);
                }, !transferBusy(), tinyAsrSubmitter == null ? null : this::openTinyAsrLanguageSetup);
        if (packQueryInput != null) {
            packQueryInput.setOnEditorActionListener((view, action, event) -> {
                if (action != EditorInfo.IME_ACTION_SEARCH) return false;
                hidePackKeyboard();
                return true;
            });
        }
        renderPackMatches(PackLanguageSearch.filter(sorted, route.getString(PACK_QUERY, ""), locale),
                inUse);
    }

    private void renderPackMatches(List<ModelDescriptor> packs, List<ModelDescriptor> inUse) {
        downloadCatalog.removeAllViews();
        if (packs.isEmpty()) ui.note(downloadCatalog, 0, getString(R.string.models_pack_no_matches));
        for (ModelDescriptor pack : packs) {
            String state = !installedPacks.contains(pack) ? null : getString(
                    inUse.contains(pack) ? R.string.models_in_use : R.string.models_installed);
            View row = ui.row(downloadCatalog, 0, ModelPresentation.languageList(pack), state, size(pack), false,
                    () -> showModelDetails(pack));
            row.setId(R.id.models_version);
            row.setTag(pack.id);
            ui.divider(downloadCatalog);
        }
    }

    /** The service owner supplies this after registering its transfer observer. */
    void setTinyAsrLanguageSetupSubmitter(TinyAsrLanguageSetupDialog.Submitter submitter) {
        tinyAsrSubmitter = submitter;
        if (showingTinyAsr()) renderPage();
    }

    private void clearTinyAsrDraft(List<String> confirmedLanguages) {
        if (confirmedLanguages.equals(tinyAsrDraft)) tinyAsrDraft = null;
    }

    private boolean showingTinyAsr() {
        return page == PAGE_VERSIONS && ModelCatalog.TINY_ASR.equals(current().getString(ARGUMENT));
    }

    AlertDialog openTinyAsrLanguageSetup() {
        if (tinyAsrSubmitter == null || !showingTinyAsr() || transferBusy()) return null;
        if (tinyAsrPicker != null && tinyAsrPicker.isShowing()) return tinyAsrPicker;
        List<ModelDescriptor> packs = families.get(ModelCatalog.TINY_ASR);
        if (tinyAsrDraft == null) {
            File root = getFilesDir();
            try (SelectionRevision.Gate gate = SelectionRevision.enter(root)) {
                checkedTinyAsrRevision(root, gate);
                tinyAsrDraft = new ArrayList<>(SpokenLanguages.read(root));
                String hint = SpokenLanguages.fixedHint(root);
                if (tinyAsrDraft.isEmpty() && !hint.isEmpty()) tinyAsrDraft.add(PackCoveragePlan.routeCode(hint));
            } catch (IOException error) {
                snackbar(getString(R.string.models_select_failed));
                return null;
            }
        }
        tinyAsrPicker = TinyAsrLanguageSetupDialog.show(this, packs, tinyAsrDraft,
                checked -> captureTinyAsrConsent(checked, packs), draft -> tinyAsrDraft = draft,
                consent -> !transferBusy() && tinyAsrSubmitter != null && tinyAsrSubmitter.submit(consent));
        return tinyAsrPicker;
    }

    private TinyAsrLanguageSetupDialog.Consent captureTinyAsrConsent(List<String> checked, List<ModelDescriptor> packs) {
        File root = getFilesDir();
        long revision;
        ModelDescriptor active;
        ModelDescriptor detector;
        List<ModelDescriptor> installed;
        try (SelectionRevision.Gate gate = SelectionRevision.enter(root)) {
            revision = checkedTinyAsrRevision(root, gate);
            byte[] marker = PackActivation.readMarker(new File(root, ImportedModelSelection.ACTIVE_MODEL_FILE));
            active = marker == null ? null : ModelCatalog.findByFileName(new String(marker, StandardCharsets.UTF_8).trim());
            installed = ModelGuidance.installedPacks(root);
            detector = SpokenLanguages.needsDetector(checked) ? SpokenLanguages.verifiedPackDetector(root, checked) : null;
        } catch (IOException error) {
            return null;
        }
        PackCoveragePlan plan = PackCoveragePlan.plan(checked, active, installed, packs, detector != null);
        return new TinyAsrLanguageSetupDialog.Consent(plan, detector, revision);
    }

    private static long checkedTinyAsrRevision(File root, SelectionRevision.Gate gate) throws IOException {
        if (TinyAsrPublication.hasPending(root)) throw new IOException("TinyASR publication recovery is pending");
        return gate.read().revision;
    }

    private void togglePackSearch() {
        Bundle route = current();
        if (route.containsKey(PACK_QUERY)) {
            hidePackKeyboard();
            route.remove(PACK_QUERY);
            renderPage();
            View action = findViewById(R.id.models_pack_find_action);
            if (action != null) action.requestFocus();
            return;
        }
        route.putString(PACK_QUERY, "");
        renderPage();
        scroll.scrollTo(0, 0);
        EditText input = packQueryInput;
        if (input == null) return;
        input.requestFocus();
        input.post(() -> {
            if (packQueryInput == input && input.hasFocus()) {
                getSystemService(InputMethodManager.class).showSoftInput(input,
                        InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void hidePackKeyboard() {
        if (packQueryInput != null && packQueryInput.hasFocus()) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(
                    packQueryInput.getWindowToken(), 0);
            packQueryInput.clearFocus();
        }
    }

    private void showModelDetails(ModelDescriptor model) {
        showPage(route(PAGE_DETAIL, model.id));
    }

    private void technicalDetails(ModelDescriptor model) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_details_title)
                .setMessage(getString(R.string.models_details_body,
                        model.displayName, model.fileName, size(model),
                        model.languages.size(), model.backend, model.licenseId, model.sourceUrl))
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private void renderDetails(ModelDescriptor model) {
        if (model == null) { handleBackNavigation(); return; }
        boolean builtin = builtInAvailable && model == ModelCatalog.verifiedDefault()
                && !current().getBoolean("downloaded");
        boolean installed = builtin || isVerified(model);
        boolean active = installed && (builtin ? activeFile.isEmpty() : model.fileName.equals(activeFile)
                || ModelGuidance.packsInUse(getFilesDir(), activeKnownModel()).contains(model));
        PackSetup setup = ModelGuidance.isLanguagePack(model) && !active ? packSetup(model, null) : null;
        boolean busy = transferBusy();
        ModelGuidance.DeviceFit fit = downloadFit(model);
        if (active) ui.section(downloadCatalog, R.string.models_in_use, true);
        String description = getString(ModelGuidanceText.subtitle(model));
        if (installed) {
            description = builtin ? getString(BuildConfig.HAS_BUNDLED_MODEL
                    ? R.string.models_builtin_sub : R.string.models_builtin_retained_sub)
                    : getString(R.string.models_provenance_verified);
        } else {
            description = pair(description, deviceFitLabel(fit));
        }
        ui.note(downloadCatalog, 0, description);
        boolean needsLanguage = setup == null ? needsLanguage(model)
                : setup.step == PackSetup.Step.CHANGE_LIST;
        showCompatibility(model, setup == null ? savedLanguages() : setup.languages, needsLanguage);
        List<String> names = new ArrayList<>();
        names.addAll(ModelPresentation.languageNames(model.languages));
        names.sort(java.text.Collator.getInstance());
        String languages = android.icu.text.ListFormatter.getInstance().format(names);
        ui.row(downloadCatalog, R.drawable.ostt_globe, languageCount(model),
                names.size() <= 7 ? languages : null, null, false,
                () -> new MaterialAlertDialogBuilder(this).setTitle(languageCount(model))
                        .setMessage(languages).setPositiveButton(android.R.string.ok, null).show());
        ui.features(downloadCatalog, model, null, null);
        if (catalogModel(model.id) != null && previousPage() != PAGE_COMPARE) {
            ui.row(downloadCatalog, R.drawable.ostt_compare, getString(R.string.ostt_compare),
                    null, null, false, () -> compareWith(model));
        }
        ui.row(downloadCatalog, R.drawable.ostt_info, getString(R.string.models_details_title),
                null, null, false, () -> technicalDetails(model)).setId(R.id.models_details);
        if (needsLanguage) {
            ui.action(actions, true, getString(R.string.ostt_language_options), R.drawable.ostt_globe,
                    () -> showPage(PAGE_LANGUAGE)).setEnabled(!busy);
        } else if (active) {
            ui.action(actions, true, getString(R.string.models_compare_keep,
                    ModelPresentation.shortName(model)), 0, this::handleBackNavigation);
        } else if (installed) {
            ui.action(actions, true, getString(builtin && BuildConfig.HAS_BUNDLED_MODEL
                    ? R.string.models_use_included : R.string.models_use_model),
                    R.drawable.ostt_check, () -> selectModel(builtin ? null : model.fileName))
                    .setEnabled(!busy);
        } else if (catalogModel(model.id) != null) {
            String label = getString(R.string.ostt_download_size, downloadSize(model));
            switch (fit) {
                case UNSUPPORTED: label = getString(R.string.models_device_unsupported); break;
                case NOT_ENOUGH_RAM: label = getString(R.string.models_needs_memory); break;
                case NOT_ENOUGH_STORAGE: label = getString(R.string.models_needs_storage); break;
            }
            ui.action(actions, true, label, R.drawable.ostt_download,
                    () -> beginDownload(model, DOWNLOAD_ORIGIN_CATALOG)).setEnabled(!busy && fits(fit));
        }
        if (installed && !builtin) deleteAction(model.fileName);
    }

    private int previousPage() {
        return routes.size() < 2 ? -1 : routes.get(routes.size() - 2).getInt(EXTRA_PAGE);
    }

    /** The list, or the fixed language, or nothing for automatic. */
    private List<String> savedLanguages() {
        List<String> languages = SpokenLanguages.read(getFilesDir());
        if (!SpokenLanguages.needsDetector(languages)) {
            String hint = readConfig("model_language");
            languages.clear();
            if (!hint.isEmpty() && !"auto".equalsIgnoreCase(hint)) languages.add(hint);
        }
        return languages;
    }

    private void showCompatibility(ModelDescriptor model, List<String> languages, boolean needsLanguage) {
        boolean pack = ModelGuidance.isLanguagePack(model);
        if (needsLanguage && !pack) {
            ui.note(downloadCatalog, R.drawable.ostt_info, getString(R.string.models_needs_english));
        } else if (!pack && SpokenLanguages.needsDetector(languages)
                && model.languageChoice == ModelDescriptor.Capability.UNSUPPORTED) {
            ui.note(downloadCatalog, R.drawable.ostt_info, getString(R.string.models_list_ignored));
        } else if (pack ? ModelGuidance.installedPackLanguages(getFilesDir(), model, languages, "").size() < languages.size()
                : languages.stream().anyMatch(language -> !model.supportsLanguage(language))) {
            ui.note(downloadCatalog, R.drawable.ostt_info, getString(R.string.models_mismatch));
        }
        if (translateSwitch.isChecked()
                && ModelGuidance.translation(model) == ModelDescriptor.Capability.UNSUPPORTED) {
            ui.note(downloadCatalog, R.drawable.ostt_info, getString(R.string.models_translation_mismatch));
        }
        if (ModelGuidance.detection(model) == ModelDescriptor.Capability.UNSUPPORTED
                && model.languages.size() > 1 && !needsLanguage && previousPage() != PAGE_LANGUAGE) {
            ui.row(downloadCatalog, R.drawable.models_translate, getString(R.string.ostt_language_options),
                    null, null, false, () -> showPage(PAGE_LANGUAGE));
        }
    }

    private void renderImportDetails(String fileName) {
        if (!installedNames.contains(fileName)) { handleBackNavigation(); return; }
        boolean active = fileName.equals(activeFile);
        if (active) ui.section(downloadCatalog, R.string.models_in_use, true);
        ui.note(downloadCatalog, R.drawable.ostt_lock, getString(R.string.models_provenance_imported));
        ui.note(downloadCatalog, 0, fileName);
        ui.note(downloadCatalog, 0, Formatter.formatShortFileSize(this,
                new File(modelsDir(), fileName).length()));
        ui.note(downloadCatalog, 0, getString(R.string.models_language_unknown));
        if (!active) {
            ui.action(actions, true, getString(R.string.models_use_model), R.drawable.ostt_check,
                    () -> selectModel(fileName)).setEnabled(!transferBusy());
        }
        deleteAction(fileName);
    }

    private void deleteAction(String fileName) {
        ui.action(actions, false, getString(R.string.models_delete), R.drawable.ic_delete,
                () -> confirmDelete(fileName)).setEnabled(!transferBusy());
    }

    private void compareDefault() {
        ModelDescriptor first = activeKnownModel();
        if (first == null || catalogModel(first.id) == null) first = recommendedModel;
        compareWith(first == null ? ModelCatalog.verifiedDefault() : first);
    }

    private ModelDescriptor alternative(ModelDescriptor model) {
        ModelDescriptor whisper = ModelCatalog.findByFileName("whisper-base-Q4_K_M.gguf");
        return model == whisper ? ModelCatalog.findByFileName(ModelCatalog.GRANITE_5_FILE) : whisper;
    }

    private void compareWith(ModelDescriptor first) {
        ModelDescriptor active = activeKnownModel();
        if (active != null && active != first && catalogModel(active.id) != null) compare(active, first);
        else compare(first, alternative(first));
    }

    private void compare(ModelDescriptor first, ModelDescriptor second) {
        Bundle route = route(PAGE_COMPARE, first.id);
        route.putString(RIGHT_ID, second.id);
        showPage(route);
    }

    private void renderComparison() {
        ModelDescriptor first = catalogModel(current().getString(ARGUMENT));
        if (first == null) {
            first = activeKnownModel();
            if (first == null || catalogModel(first.id) == null) first = recommendedModel;
            if (first == null) first = ModelCatalog.verifiedDefault();
        }
        ModelDescriptor second = catalogModel(current().getString(RIGHT_ID));
        if (second == null || second == first) second = alternative(first);
        current().putString(ARGUMENT, first.id);
        current().putString(RIGHT_ID, second.id);
        ui.features(downloadCatalog, first, second, this::changeComparison);
        comparisonAction(first, true);
        comparisonAction(second, false);
    }

    private void comparisonAction(ModelDescriptor model, boolean primary) {
        boolean active = model == activeKnownModel();
        String action = getString(active ? R.string.models_compare_keep : R.string.models_compare_view,
                ModelPresentation.shortName(model));
        ui.action(actions, primary, action, 0, () -> {
            if (active) handleBackNavigation();
            else showModelDetails(model);
        });
    }

    private androidx.appcompat.app.AlertDialog changeComparison(boolean left) {
        Bundle route = current();
        int columnId = left ? R.id.models_left : R.id.models_right;
        String key = left ? ARGUMENT : RIGHT_ID;
        String exclude = current().getString(left ? RIGHT_ID : ARGUMENT);
        List<ModelDescriptor> choices = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (List<ModelDescriptor> family : families.values()) {
            for (ModelDescriptor candidate : family) {
                if (candidate.id.equals(exclude)) continue;
                choices.add(candidate);
                labels.add(pair(ModelPresentation.shortName(candidate), size(candidate)));
            }
        }
        ModelDescriptor selected = catalogModel(route.getString(key));
        return new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ostt_compare)
                .setSingleChoiceItems(labels.toArray(new String[0]), choices.indexOf(selected),
                        (dialog, index) -> {
                            dialog.dismiss();
                            // A transfer can replace the comparison while the chooser is open.
                            if (isFinishing() || isDestroyed() || current() != route || page != PAGE_COMPARE
                                    || findViewById(columnId) == null) return;
                            route.putString(key, choices.get(index).id);
                            renderPage();
                            View column = findViewById(columnId);
                            if (column != null) column.requestFocus();
                        })
                .setNegativeButton(android.R.string.cancel, null).show();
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

    private ModelLanguageControls languageControls() {
        return new ModelLanguageControls(this, new ModelLanguageControls.Host() {
            @Override public ModelDescriptor activeModel() { return activeKnownModel(); }
            @Override public boolean isVerified(ModelDescriptor model) { return ModelsActivity.this.isVerified(model); }
            @Override public boolean busy() { return transferBusy(); }
            @Override public String readConfig(String name) { return ModelsActivity.this.readConfig(name); }
            @Override public void languagesChanged() { updateRecommendation(); }
            @Override public void reload() { reloadAfterPreferenceChange(); }
            @Override public void showMessage(int message) { snackbar(getString(message)); }
            @Override public void open(ModelDescriptor model) { showModelDetails(model); }
            @Override public void use(ModelDescriptor model) { selectModel(model.fileName); }
        });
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
                this, R.layout.models_spinner, labels);
        adapter.setDropDownViewResource(R.layout.models_spinner_option);
        spinner.setAdapter(adapter);
        spinner.setSelection(Math.max(0, values.indexOf(stored)), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String value = values.get(position);
                if (value.equals(readConfig("model_threads"))) return;
                writeConfig("model_threads", value);
                reloadAfterPreferenceChange();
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
        ModelDescriptor known = ModelCatalog.findByFileName(active);
        return isVerified(known) ? known : null;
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
        activeFile = readConfig("active_model");
        installedNames.clear();
        File[] files = modelsDir().listFiles(
                (dir, name) -> ModelInstaller.isSafeSpeechModelName(name));
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) installedNames.add(f.getName());
            }
            installedNames.sort(String.CASE_INSENSITIVE_ORDER);
            // Never drop a user's choice when storage is temporarily unreadable.
            if (!activeFile.isEmpty() && !installedNames.contains(activeFile)) {
                try {
                    activeFile = ImportedModelSelection.clearMissing(getFilesDir(), activeFile);
                } catch (IOException error) {
                    snackbar(getString(R.string.models_select_failed));
                }
            }
        }
        installedPacks = ModelGuidance.installedPacks(getFilesDir());
        builtInAvailable = hasBuiltInModelAvailable();
        hasInstalledModels = !installedNames.isEmpty() || builtInAvailable;
        updateCapabilityControls();
        updateRecommendation();
        renderPage();
    }

    private boolean isVerified(ModelDescriptor model) {
        return model != null && VerifiedModelProvenance.isVerified(
                getFilesDir(), new File(modelsDir(), model.fileName), model);
    }

    private boolean isInstalled(ModelDescriptor model) {
        return (model == ModelCatalog.verifiedDefault() && builtInAvailable) || isVerified(model);
    }

    private void updateActiveSummary(String active, List<String> names) {
        boolean selected = (active.isEmpty() && builtInAvailable) || names.contains(active);
        activeSummaryText.setVisibility(selected ? View.GONE : View.VISIBLE);
    }

    /** Null identifies the included or retained copy, even if a separate download exists. */
    private void addModelRow(String fileName, boolean active) {
        ModelDescriptor model = fileName == null ? ModelCatalog.verifiedDefault()
                : ModelCatalog.findByFileName(fileName);
        boolean known = fileName == null || isVerified(model);
        if (fileName != null && installedPacks.size() > 1 && installedPacks.contains(model)) {
            addPacksRow(active);
            return;
        }
        String title = known ? ModelPresentation.shortName(model) : ModelPresentation.importedName(fileName);
        String size = known ? size(model) : Formatter.formatShortFileSize(this,
                new File(modelsDir(), fileName).length());
        String subtitle = pair(size, known ? languageSummary(model) : getString(R.string.models_imported_short));
        if (fileName == null) subtitle = getString(BuildConfig.HAS_BUNDLED_MODEL
                ? R.string.models_builtin_sub : R.string.models_builtin_retained_sub);
        if (active) ui.section(modelList, R.string.models_in_use, true);
        int icon = active ? 0 : known ? ModelGuidanceText.familyIcon(model.architecture) : R.drawable.models_folder;
        ui.row(modelList, icon, title, subtitle, null, active, () -> {
            Bundle next = known ? route(PAGE_DETAIL, model.id) : route(PAGE_IMPORTED, fileName);
            next.putBoolean("downloaded", fileName != null);
            showPage(next);
        });
        ui.divider(modelList);
    }

    /** Several installed packs as one entry, with the languages in use or how many they cover. */
    private void addPacksRow(boolean active) {
        java.util.Set<String> covered = new java.util.TreeSet<>();
        long bytes = 0L;
        for (ModelDescriptor pack : installedPacks) {
            covered.addAll(pack.languages);
            bytes += pack.byteSize;
        }
        List<String> used = !active ? new ArrayList<>() : ModelGuidance.installedPackLanguages(getFilesDir(),
                activeKnownModel(), SpokenLanguages.read(getFilesDir()), SpokenLanguages.fixedHint(getFilesDir()));
        String detail = used.isEmpty() ? getResources().getQuantityString(R.plurals.ostt_language_count,
                covered.size(), covered.size())
                : android.icu.text.ListFormatter.getInstance().format(ModelPresentation.languageNames(used));
        if (active) ui.section(modelList, R.string.models_in_use, true);
        ui.row(modelList, active ? 0 : ModelGuidanceText.familyIcon(ModelCatalog.TINY_ASR), ModelCatalog.TINY_ASR,
                pair(Formatter.formatShortFileSize(this, bytes), detail), null, active,
                () -> showPage(route(PAGE_VERSIONS, ModelCatalog.TINY_ASR)));
        ui.divider(modelList);
    }

    private void updateCapabilityControls() {
        ModelDescriptor active = activeKnownModel();
        boolean ignoresHint = active != null && active.languages.size() > 1
                && ModelGuidance.languageLock(active) == ModelDescriptor.Capability.UNSUPPORTED;
        int languageDescription = ignoresHint
                ? R.string.models_language_not_locked : R.string.models_language_desc_short;
        if (active != null && ModelGuidance.isEnglishOnly(active)) {
            languageDescription = R.string.guidance_english;
        }
        ((TextView) findViewById(R.id.models_language_desc)).setText(languageDescription);
        boolean ignoresTranslation = active != null
                && ModelGuidance.translation(active) == ModelDescriptor.Capability.UNSUPPORTED;
        ((TextView) findViewById(R.id.models_translate_info)).setText(ignoresTranslation
                ? R.string.models_language_translate_unavailable : R.string.models_translate_desc_short);
    }

    private void updateRecommendation() {
        recommendationUsesBundledModel = false;
        recommendationUsesInstalledModel = false;
        recommendedModel = null;
        String languageTag = languages.selectedTag();
        List<String> spoken = SpokenLanguages.read(getFilesDir());
        // A fresh device locale can inform suggestions without silently locking recognition.
        if (languageTag.isEmpty() && readConfig("model_language").isEmpty()
                && !hasAnyUsableModel() && spoken.isEmpty()
                && selectedGoal() != ModelRecommendation.Goal.COMPACT) {
            languageTag = Locale.getDefault().toLanguageTag();
        }
        boolean wantsTranslation = selectedGoal() == ModelRecommendation.Goal.TRANSLATE
                || translateSwitch.isChecked();
        ModelRecommendation.DeviceProfile device = ModelDevice.profile(this);
        ModelRecommendation.Result result = ModelRecommendation.recommend(device,
                ModelRecommendation.Request.forLanguages(languageTag, spoken, wantsTranslation, selectedGoal()));
        if (result.status == ModelRecommendation.Status.RECOMMENDED) {
            recommendedModel = result.model;
            downloadButton.setVisibility(View.VISIBLE);
            String fit = ModelGuidance.fit(result.model, device) == ModelGuidance.DeviceFit.GOOD
                    ? getString(R.string.models_fit_short_good)
                    : getString(R.string.models_fit_short_demanding);
            recommendationText.setText(getString(R.string.models_recommendation_short,
                    ModelPresentation.shortName(result.model), fit, size(result.model)));
            findViewById(R.id.btn_recommended_details).setVisibility(View.VISIBLE);
            recommendationUsesBundledModel = builtInAvailable && result.model == ModelCatalog.verifiedDefault();
            recommendationUsesInstalledModel = isVerified(result.model);
            if (recommendationUsesBundledModel || recommendationUsesInstalledModel) {
                boolean active = activeKnownModel() == result.model
                        || ModelGuidance.packsInUse(getFilesDir(), activeKnownModel()).contains(result.model);
                boolean included = recommendationUsesBundledModel && BuildConfig.HAS_BUNDLED_MODEL;
                downloadButton.setText(active
                        ? (included ? R.string.models_included : R.string.models_installed)
                        : (included ? R.string.models_use_included : R.string.models_use_installed));
                downloadButton.setEnabled(!active && !transferBusy());
            } else {
                downloadButton.setEnabled(!transferBusy());
                downloadButton.setText(getString(R.string.ostt_download_size, downloadSize(result.model)));
            }
        } else {
            findViewById(R.id.btn_recommended_details).setVisibility(View.GONE);
            downloadButton.setVisibility(View.GONE);
            recommendationText.setText(getString(R.string.models_recommendation_none,
                    recommendationReason(result)));
            downloadButton.setText(R.string.models_download_and_use);
            downloadButton.setEnabled(false);
        }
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

    // --- Explicit downloads and interrupted transfers -----------------------

    private boolean hasTransfer() {
        ModelDownloadLifecycle.State state = DOWNLOAD_LIFECYCLE.snapshot().state;
        return showsTinyAsrTransfer() || IMPORT_LIFECYCLE.isRunning()
                || state == ModelDownloadLifecycle.State.RUNNING || state == ModelDownloadLifecycle.State.FAILED;
    }

    private long partialBytes(ModelDescriptor model) {
        if (ModelInstaller.hasInstalledPackBytes(getFilesDir(), model)) return model.byteSize;
        File partial = new File(new File(modelsDir(), ".downloads"), model.id + ".part");
        long count = partial.length();
        return count <= model.byteSize ? count : 0L;
    }

    private ModelGuidance.DeviceFit downloadFit(ModelDescriptor model) {
        ModelRecommendation.DeviceProfile device = ModelDevice.profile(this);
        // ModelDownloadTask discounts bytes already staged for this precise artifact.
        ModelRecommendation.DeviceProfile available = new ModelRecommendation.DeviceProfile(
                device.arm64, device.dotProduct, device.fp16, device.totalRamBytes,
                device.freeStorageBytes + partialBytes(model), device.benchmarkRealtimeFactor);
        return ModelGuidance.fit(model, available);
    }

    private boolean fits(ModelGuidance.DeviceFit fit) {
        return fit == ModelGuidance.DeviceFit.GOOD || fit == ModelGuidance.DeviceFit.DEMANDING;
    }

    private void beginDownload(ModelDescriptor model, String origin) {
        modelChoice++;
        beginDownload(model, origin, null);
    }

    /** @param language the answer when a pack needed one, or null */
    private void beginDownload(ModelDescriptor model, String origin, String language) {
        ModelDownloadLifecycle.Snapshot transfer = DOWNLOAD_LIFECYCLE.snapshot();
        if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
        if (model == null || catalogModel(model.id) == null || !model.isVerifiedDownload()
                || model.auxiliary || !canDownload(model, transfer)) {
            refreshList();
            return;
        }
        boolean pack = ModelGuidance.isLanguagePack(model);
        if (!pack && needsLanguageChange(model)) return;
        ModelGuidance.DeviceFit fit = downloadFit(model);
        if (!fits(fit)) {
            snackbar(deviceFitLabel(fit));
            renderPage();
            return;
        }
        if (!pack && offersDetector(model, continueChoice(() -> beginDownload(model, origin, null)))) return;
        if (!ModelInstaller.hasInstalledPackBytes(getFilesDir(), model) && !hasUsableNetworkAccess()) {
            showNetworkAccessDialog(continueChoice(() -> beginDownload(model, origin, language)));
            return;
        }
        if (pack) {
            PackSetup setup = PackSetup.forDownload(getFilesDir(), model, activeKnownModel(),
                    Locale.getDefault().getLanguage(),
                    language == null ? PackSetup.remembered(getFilesDir(), model) : language);
            if (asksLanguage(setup, chosen -> beginDownload(model, origin, chosen))) return;
            ModelDescriptor detector = setup.missingDetector(getFilesDir(), model);
            if (detector != null) {
                // The button already showed the size of both.
                SpokenLanguagesDialog.download(this, getFilesDir(), detector,
                        continueChoice(() -> beginDownload(model, origin, language)));
                return;
            }
            try {
                setup.remember(getFilesDir(), model);
            } catch (IOException error) {
                snackbar(getString(R.string.spoken_languages_save_failed));
                return;
            }
        }
        startDownload(model, origin);
    }

    private boolean canDownload(ModelDescriptor model, ModelDownloadLifecycle.Snapshot transfer) {
        return !isInstalled(model) || (transfer.state == ModelDownloadLifecycle.State.FAILED
                && model.id.equals(transfer.modelId) && ModelGuidance.isLanguagePack(model));
    }

    private PackSetup packSetup(ModelDescriptor pack, String language) {
        return PackSetup.plan(getFilesDir(), pack, activeKnownModel(), Locale.getDefault().getLanguage(),
                language == null ? PackSetup.remembered(getFilesDir(), pack) : language);
    }

    /** What the user downloads: a pack brings the detector when it needs one. */
    private String downloadSize(ModelDescriptor model) {
        ModelDescriptor detector = ModelGuidance.isLanguagePack(model)
                ? packSetup(model, null).missingDetector(getFilesDir(), model) : null;
        return Formatter.formatShortFileSize(this, model.byteSize + (detector == null ? 0L : detector.byteSize));
    }

    /** Asks which of the pack's languages to use, unless that is already clear. */
    private boolean asksLanguage(PackSetup setup, java.util.function.Consumer<String> next) {
        if (setup.step == PackSetup.Step.CHANGE_LIST) {
            showLanguagePage(R.string.models_mismatch);
            return true;
        }
        if (setup.step != PackSetup.Step.ASK) return false;
        String[] names = setup.choices.stream().map(SpokenLanguagesDialog::displayName).toArray(String[]::new);
        long choice = modelChoice;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ostt_language_options)
                .setItems(names, (dialog, index) -> {
                    if (choice == modelChoice && !isFinishing() && !isDestroyed()) {
                        next.accept(setup.choices.get(index));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null).show();
        return true;
    }

    private Runnable continueChoice(Runnable action) {
        long choice = modelChoice;
        return () -> whenVisible(() -> {
            if (choice == modelChoice && !isFinishing() && !isDestroyed()) action.run();
        });
    }

    /** Android refuses to start a transfer from the background, so wait until the screen is back. */
    private void whenVisible(Runnable action) {
        if (isFinishing() || isDestroyed()) return;
        if (getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            action.run();
            return;
        }
        getLifecycle().addObserver(new androidx.lifecycle.DefaultLifecycleObserver() {
            @Override public void onStart(androidx.lifecycle.LifecycleOwner visible) {
                visible.getLifecycle().removeObserver(this);
                action.run();
            }
        });
    }

    private void startDownload(ModelDescriptor model, String origin) {
        if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
        expanded = true;
        scroll.scrollTo(0, 0);
        ModelDownloadService.request(this, model, origin);
    }

    private void renderDownloadState(ModelDownloadLifecycle.Snapshot snapshot) {
        runOnUiThread(() -> {
            if (!observingDownloads || isFinishing() || isDestroyed()
                    || snapshot != DOWNLOAD_LIFECYCLE.snapshot()) return;
            if (snapshot.state == ModelDownloadLifecycle.State.RUNNING) {
                if (transferCard.getVisibility() != View.VISIBLE || snapshot.total <= 0L) renderPage();
                else renderProgress(snapshot);
                return;
            }
            if (snapshot.state == ModelDownloadLifecycle.State.IDLE) return;
            if (snapshot.state == ModelDownloadLifecycle.State.COMPLETE) {
                DOWNLOAD_LIFECYCLE.clearTerminal();
                // Installing a pack can add its language.
                languages.refresh();
                if (!ModelDownloadService.hasActivation(snapshot.installedName)) {
                    showModelStatus(getString(R.string.models_loading));
                    reloadModelWhenIdle();
                }
                installed();
            } else if ("Download cancelled.".equals(snapshot.failure)) {
                DOWNLOAD_LIFECYCLE.clearTerminal();
                if (fromSetup && getIntent().hasExtra(EXTRA_DOWNLOAD)) finish();
                else refreshList();
            } else {
                if (DOWNLOAD_LIFECYCLE.consumeFailureAnnouncement()) {
                    expanded = true;
                    scroll.scrollTo(0, 0);
                }
                refreshList();
            }
        });
    }

    private void installed() {
        modelChoice++;
        expanded = false;
        if (fromSetup) {
            finish();
            return;
        }
        if (routes.get(0).getInt(EXTRA_PAGE) == PAGE_HOME) {
            routes.subList(1, routes.size()).clear();
            page = PAGE_HOME;
        }
        scroll.scrollTo(0, 0);
        refreshList();
    }

    private boolean submitTinyAsr(TinyAsrLanguageSetupDialog.Consent consent) {
        boolean wasExpanded = expanded;
        expanded = true;
        try {
            if (ModelDownloadService.requestTinyAsr(this, tinyAsrBatch, consent.plan,
                    consent.cachedDetector, consent.selectionRevision)) {
                scroll.scrollTo(0, 0);
                return true;
            }
        } catch (IOException error) {
            Log.w(TAG, "TinyASR setup could not start", error);
        }
        expanded = wasExpanded;
        snackbar(getString(R.string.models_download_background_start_failed));
        return false;
    }

    private void retryTinyAsr(TinyAsrBatch.Snapshot shown) {
        if (shown != interruptedTinyAsr || transferBusy() || cancellingTinyAsr != null) return;
        try {
            if (ModelDownloadService.retryTinyAsr(this, tinyAsrBatch, shown.token)) return;
        } catch (IOException error) {
            Log.w(TAG, "TinyASR setup could not resume", error);
            snackbar(getString(R.string.models_download_background_start_failed));
        }
        recoverTinyAsr();
    }

    private void recoverTinyAsr() {
        if (ModelDownloadService.isPreparingTinyAsr()) return;
        long generation = ++tinyAsrRecoveryGeneration;
        new Thread(() -> {
            TinyAsrBatch.Snapshot recovered = null;
            try {
                recovered = tinyAsrBatch.recover();
            } catch (IOException error) {
                Log.w(TAG, "TinyASR setup could not be recovered", error);
            }
            TinyAsrBatch.Snapshot current = recovered;
            runOnUiThread(() -> {
                if (!observingDownloads || isFinishing() || generation != tinyAsrRecoveryGeneration
                        || ModelDownloadService.isPreparingTinyAsr()) return;
                TinyAsrBatch.Snapshot pending = current != null && (current.state == TinyAsrBatch.State.PENDING
                        || current.state == TinyAsrBatch.State.READY) ? current : null;
                if (pending == null && interruptedTinyAsr == null) return;
                interruptedTinyAsr = pending;
                renderPage();
            });
        }, "tinyasr-recovery").start();
    }

    private void renderTinyAsrState(TinyAsrServiceTransfer.Update update) {
        if (!observingDownloads || isFinishing() || update == tinyAsrUpdate) return;
        TinyAsrServiceTransfer.Update previous = tinyAsrUpdate;
        tinyAsrUpdate = update;
        interruptedTinyAsr = null;
        tinyAsrRecoveryGeneration++;
        if (update.state == TinyAsrServiceTransfer.State.INSTALLED) {
            if (previous != null && previous.attempt == update.attempt && update.completedRevision > 0) {
                clearTinyAsrDraft(update.attempt.request.languages);
            }
            if (!attachingTinyAsr) {
                expanded = false;
                languages.refresh();
                refreshList();
            }
        } else if (!attachingTinyAsr) {
            if (previous != null && previous.attempt == update.attempt
                    && previous.state == TinyAsrServiceTransfer.State.RUNNING && runningTinyAsr()) {
                renderTinyAsrProgress();
            } else {
                renderPage();
            }
            if (update.state == TinyAsrServiceTransfer.State.FAILED
                    || update.state == TinyAsrServiceTransfer.State.PAUSED) recoverTinyAsr();
        }
    }

    private boolean runningTinyAsr() {
        return tinyAsrUpdate != null && tinyAsrUpdate.state == TinyAsrServiceTransfer.State.RUNNING
                && ModelDownloadService.isPreparingTinyAsr();
    }

    private boolean showsTinyAsrTransfer() {
        return runningTinyAsr() || (interruptedTinyAsr != null
                && !DOWNLOAD_LIFECYCLE.isRunning() && !IMPORT_LIFECYCLE.isRunning());
    }

    private void renderTinyAsrTransferPage() {
        boolean running = runningTinyAsr();
        int title = running ? R.string.models_transfer_title : R.string.models_transfer_interrupted;
        setTitle(title);
        ui.back(header, titleOf(current()), this::handleBackNavigation);
        ui.title(header, getString(title), null);
        ((LinearLayout) findViewById(R.id.models_recovery)).removeAllViews();
        renderTinyAsrProgress();

        TinyAsrServiceTransfer.Update update = tinyAsrUpdate;
        TinyAsrBatch.Snapshot interrupted = interruptedTinyAsr;
        boolean cancelling = running ? update.attempt.handle.isStopped() : cancellingTinyAsr != null;
        if (!running) {
            ui.action(actions, true, getString(R.string.models_transfer_resume), R.drawable.ostt_download,
                    () -> retryTinyAsr(interrupted)).setEnabled(!cancelling);
        }
        Button cancel = ui.action(actions, false,
                getString(cancelling ? R.string.models_transfer_canceling : R.string.models_cancel_download),
                0, () -> cancelTinyAsr(update, interrupted));
        cancel.setId(R.id.btn_cancel_transfer);
        cancel.setEnabled(!cancelling);
    }

    private void cancelTinyAsr(TinyAsrServiceTransfer.Update update, TinyAsrBatch.Snapshot interrupted) {
        if (runningTinyAsr()) {
            try {
                ModelDownloadService.cancelTinyAsr(update);
            } catch (IOException error) {
                Log.w(TAG, "TinyASR setup could not be cancelled", error);
                snackbar(getString(R.string.models_transfer_discard_failed));
            }
            renderPage();
            return;
        }
        if (interrupted == null || interrupted != interruptedTinyAsr || cancellingTinyAsr != null) return;
        cancellingTinyAsr = interrupted.token;
        renderPage();
        new Thread(() -> {
            IOException failure = null;
            try {
                tinyAsrBatch.cancel(interrupted.token);
            } catch (IOException error) {
                failure = error;
            }
            IOException error = failure;
            runOnUiThread(() -> {
                cancellingTinyAsr = null;
                if (!observingDownloads || isFinishing()) return;
                if (error != null) {
                    Log.w(TAG, "Interrupted TinyASR setup could not be cancelled", error);
                    snackbar(getString(R.string.models_transfer_discard_failed));
                }
                recoverTinyAsr();
            });
        }, "tinyasr-cancel").start();
    }

    private void renderTinyAsrProgress() {
        boolean running = runningTinyAsr();
        TinyAsrBatch.Snapshot request = running ? tinyAsrUpdate.attempt.request : interruptedTinyAsr;
        long downloaded = tinyAsrUpdate != null && request.token.equals(tinyAsrUpdate.attempt.request.token)
                ? tinyAsrUpdate.downloaded : 0L;
        String name = ModelCatalog.TINY_ASR;
        if (!running && !expanded) {
            name = pair(name, getString(R.string.models_transfer_interrupted));
        } else if (running && downloaded >= request.downloadBytes) {
            name = getString(R.string.models_named_transfer, name, getString(R.string.models_checking_installing));
        }
        showTransferProgress(name, downloaded, request.downloadBytes, !running);
    }

    private void renderTransferPage() {
        ModelDownloadLifecycle.Snapshot snapshot = DOWNLOAD_LIFECYCLE.snapshot();
        ModelDescriptor model = ModelCatalog.findById(snapshot.modelId);
        boolean importing = IMPORT_LIFECYCLE.isRunning();
        boolean failed = !importing && snapshot.state == ModelDownloadLifecycle.State.FAILED;
        boolean offline = failed && !ModelInstaller.hasInstalledPackBytes(getFilesDir(), model) && !hasUsableNetworkAccess()
                && (snapshot.failure == null || snapshot.failure.startsWith("Network")
                || snapshot.failure.startsWith("Download interrupted"));
        long bytes = failed && model != null ? partialBytes(model) : 0L;
        int title = importing ? R.string.models_transfer_import
                : !failed ? R.string.models_transfer_title
                : offline ? R.string.models_transfer_disconnected : R.string.models_transfer_interrupted;
        setTitle(title);
        if (failed || fromSetup) {
            getLayoutInflater().inflate(R.layout.models_landscape, header, true);
        } else if (!importing) {
            ui.back(header, titleOf(current()), this::handleBackNavigation);
        }
        ui.title(header, getString(title), null);
        LinearLayout recovery = findViewById(R.id.models_recovery);
        recovery.removeAllViews();
        renderProgress(snapshot);
        if (importing) return;
        if (failed) {
            ui.divider(recovery);
            String failure = snapshot.failure == null || snapshot.failure.trim().isEmpty()
                    ? getString(R.string.models_download_failed_unknown) : snapshot.failure;
            if (offline) {
                ui.note(recovery, 0, getString(R.string.models_transfer_reconnect));
                ui.action(recovery, false, getString(R.string.models_open_app_settings),
                        R.drawable.ostt_gear, this::openAppSettings);
            } else if (PackSetup.LANGUAGES_CHANGED.equals(failure)) {
                ui.note(recovery, 0, getString(R.string.models_mismatch));
            } else if (!failure.startsWith("Download interrupted")) {
                ui.note(recovery, 0, getString(R.string.models_download_failed, failure));
            }
            if (model != null && catalogModel(model.id) != null && canDownload(model, snapshot)) {
                ui.action(actions, true, getString(bytes > 0 ? R.string.models_transfer_resume
                        : R.string.models_retry_download), R.drawable.ostt_download,
                        () -> {
                            if (snapshot == DOWNLOAD_LIFECYCLE.snapshot()) beginDownload(model, snapshot.origin);
                        });
            }
        }
        if (!activeFile.isEmpty() || builtInAvailable) {
            ModelDescriptor known = activeKnownModel();
            String prior = known == null ? ModelPresentation.importedName(activeFile)
                    : ModelPresentation.shortName(known);
            ui.note(recovery, R.drawable.ostt_circle, getString(R.string.models_download_active, prior));
        }
        Button cancel = ui.action(actions, false, getString(R.string.models_cancel_download), 0,
                () -> cancelTransfer(snapshot));
        cancel.setId(R.id.btn_cancel_transfer);
    }

    private void cancelTransfer(ModelDownloadLifecycle.Snapshot displayed) {
        modelChoice++;
        if (displayed.state == ModelDownloadLifecycle.State.FAILED) {
            if (ModelDownloadService.discardInterrupted(this, displayed)) {
                if (fromSetup && getIntent().hasExtra(EXTRA_DOWNLOAD)) finish();
                else refreshList();
            } else {
                snackbar(getString(R.string.models_transfer_discard_failed));
            }
            return;
        }
        if (!DOWNLOAD_LIFECYCLE.cancel(displayed)) return;
        Button cancel = findViewById(R.id.btn_cancel_transfer);
        cancel.setEnabled(false);
        cancel.setText(R.string.models_transfer_canceling);
    }

    private void renderProgress(ModelDownloadLifecycle.Snapshot snapshot) {
        ModelImportLifecycle.Snapshot importing = IMPORT_LIFECYCLE.snapshot();
        boolean copying = importing.state == ModelImportLifecycle.State.RUNNING;
        boolean failed = !copying && snapshot.state == ModelDownloadLifecycle.State.FAILED;
        ModelDescriptor model = ModelCatalog.findById(snapshot.modelId);
        long total = copying ? importing.total : model != null && failed ? model.byteSize : snapshot.total;
        long bytes = copying ? importing.copied : model != null && failed ? partialBytes(model) : snapshot.downloaded;
        int percent = total <= 0 ? 0 : (int) Math.min(100.0, bytes * 100.0 / total);
        String name = copying ? ModelPresentation.importedName(importing.requestedName)
                : ModelPresentation.shortName(model);
        if (failed && !expanded) name = pair(name, getString(R.string.models_transfer_interrupted));
        if (!copying && !failed && percent == 100) {
            name = getString(R.string.models_named_transfer, name, getString(R.string.models_checking_installing));
        }
        showTransferProgress(name, bytes, total, failed);
    }

    private void showTransferProgress(String name, long bytes, long total, boolean failed) {
        int percent = total <= 0L ? 0 : (int) Math.min(100.0, bytes * 100.0 / total);
        transferText.setText(name);
        visible(R.id.bar_transfer, !failed || bytes > 0L);
        visible(R.id.models_progress_labels, total > 0L && (!failed || bytes > 0L));
        transferBar.setIndeterminate(total <= 0L && !failed);
        if (total > 0L) {
            transferBar.setProgress(percent);
            ((TextView) findViewById(R.id.models_percent)).setText(getString(
                    R.string.models_transfer_progress, percent));
            ((TextView) findViewById(R.id.models_bytes)).setText(getString(
                    R.string.models_transfer_sizes, Formatter.formatShortFileSize(this, bytes),
                    Formatter.formatShortFileSize(this, total)));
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

    private void showNetworkAccessDialog(Runnable retry) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_network_title)
                .setMessage(R.string.models_network_body)
                .setPositiveButton(R.string.models_open_app_settings,
                        (dialog, which) -> openAppSettings())
                .setNegativeButton(R.string.models_retry_download,
                        (dialog, which) -> retry.run())
                .setNeutralButton(android.R.string.cancel, null)
                .show();
    }

    private void openAppSettings() {
        Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
        startActivity(settings);
    }

    boolean transferBusy() {
        return DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning()
                || ModelDownloadService.isPreparingTinyAsr();
    }

    private boolean needsLanguage(ModelDescriptor model) {
        return ModelGuidance.needsLanguageChoice(getFilesDir(), model, SpokenLanguages.read(getFilesDir()),
                SpokenLanguages.fixedHint(getFilesDir()));
    }

    // Recheck on retries and selection, including a list changed in another activity.
    private boolean needsLanguageChange(ModelDescriptor model) {
        if (model == null || !needsLanguage(model)) return false;
        showLanguagePage(!ModelGuidance.isLanguagePack(model) ? R.string.models_needs_english
                : SpokenLanguages.read(getFilesDir()).isEmpty() ? R.string.ostt_language_options
                : R.string.models_mismatch);
        return true;
    }

    private void showLanguagePage(int reason) {
        snackbar(getString(reason));
        // A failed download can cover the language page. Keep it available for retry.
        expanded = false;
        if (page == PAGE_LANGUAGE) {
            renderPage();
            scroll.scrollTo(0, 0);
        } else {
            showPage(PAGE_LANGUAGE);
        }
    }

    /** Without its detector the engine refuses the model, so offer it first and then run {@code next}. */
    private boolean offersDetector(ModelDescriptor model, Runnable next) {
        return offersDetector(model, SpokenLanguages.read(getFilesDir()), next);
    }

    private boolean offersDetector(ModelDescriptor model, List<String> spoken, Runnable next) {
        ModelDescriptor missing = model == null ? null
                : SpokenLanguages.missingDetector(getFilesDir(), model, spoken);
        if (missing != null) SpokenLanguagesDialog.offerDetector(this, getFilesDir(), missing, next);
        return missing != null;
    }

    private void selectModel(String fileNameOrNull) {
        modelChoice++;
        selectModel(fileNameOrNull, null);
    }

    /** @param language the answer when a pack needed one, or null */
    private void selectModel(String fileNameOrNull, String language) {
        if (transferBusy()) { snackbar(getString(R.string.models_busy)); return; }
        ModelDescriptor model = ModelCatalog.findByFileName(fileNameOrNull);
        PackSetup setup = null;
        if (model != null && ModelGuidance.isLanguagePack(model)) {
            if (!isVerified(model)) { refreshList(); return; }
            setup = PackSetup.plan(getFilesDir(), model, activeKnownModel(), Locale.getDefault().getLanguage(), language);
            if (asksLanguage(setup, chosen -> selectModel(fileNameOrNull, chosen))
                    || offersDetector(model, setup.languages,
                            continueChoice(() -> selectModel(fileNameOrNull, language)))) return;
        } else if (needsLanguageChange(model)
                // The name alone doesn't say what an unverified import needs.
                || offersDetector(isVerified(model) ? model : null,
                        continueChoice(() -> selectModel(fileNameOrNull, null)))) return;
        // Without a selection, the deleted model may still be writing a recording or live subtitles.
        activate(fileNameOrNull, fileNameOrNull == null, setup);
    }

    private void activate(String fileNameOrNull, boolean whenIdle, PackSetup setup) {
        try {
            if (fileNameOrNull == null) {
                ImportedModelSelection.deactivate(getFilesDir());
            } else {
                ImportedModelSelection.activate(getFilesDir(), fileNameOrNull, setup);
            }
        } catch (IOException error) {
            snackbar(getString(R.string.models_select_failed));
            return;
        }
        if (setup != null) languages.refresh();
        showModelStatus(getString(R.string.models_loading));
        if (whenIdle) reloadModelWhenIdle();
        else reloadModel(this);
        installed();
    }

    private void confirmDelete(String fileName) {
        if (DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning()) {
            snackbar(getString(R.string.models_busy));
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_delete)
                .setMessage(getString(R.string.models_delete_confirm,
                        (isVerified(ModelCatalog.findByFileName(fileName))
                                ? ModelPresentation.nameForFile(fileName)
                                : ModelPresentation.importedName(fileName)) + "\n" + fileName))
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    if (DOWNLOAD_LIFECYCLE.isRunning() || IMPORT_LIFECYCLE.isRunning()) {
                        snackbar(getString(R.string.models_busy));
                        return;
                    }
                    try {
                        ModelInstaller.remove(getFilesDir(), fileName);
                    } catch (IOException error) {
                        snackbar(getString(R.string.models_delete_failed));
                        return;
                    }
                    if (fileName.equals(readConfig("active_model"))) {
                        // Another installed pack can still serve the remaining languages.
                        ModelDescriptor next = fileName.endsWith(ModelInstaller.PACK_EXTENSION)
                                ? PackSetup.replacement(getFilesDir()) : null;
                        if (next == null) selectModel(null);
                        else activate(next.fileName, true, null);
                    } else {
                        // The engine may have this pack loaded beside the active one. Reload when nothing uses it.
                        if (fileName.endsWith(ModelInstaller.PACK_EXTENSION)) reloadModelWhenIdle();
                        if (page == PAGE_IMPORTED || page == PAGE_DETAIL) handleBackNavigation();
                        refreshList();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // --- Download links ----------------------------------------------------

    private void showLinksDialog() {
        ModelLinksDialog.show(this, () -> snackbar(getString(R.string.models_no_browser)));
    }

    // --- Import ------------------------------------------------------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MODEL || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;

        String name = ImportedDocument.name(getContentResolver(), uri);
        long size = ImportedDocument.size(getContentResolver(), uri);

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
            if (!observingDownloads || isFinishing() || isDestroyed()
                    || snapshot != IMPORT_LIFECYCLE.snapshot()) return;
            if (snapshot.state == ModelImportLifecycle.State.IDLE) return;
            if (snapshot.state == ModelImportLifecycle.State.RUNNING) {
                if (snapshot.copied == 0L || transferCard.getVisibility() != View.VISIBLE) {
                    expanded = true;
                    renderPage();
                    scroll.scrollTo(0, 0);
                } else {
                    renderProgress(DOWNLOAD_LIFECYCLE.snapshot());
                }
                return;
            }
            IMPORT_LIFECYCLE.clearTerminal();
            if (snapshot.state == ModelImportLifecycle.State.COMPLETE) {
                snackbar(getString(R.string.models_import_done,
                        ModelPresentation.importedName(snapshot.installedName)));
                showModelStatus(getString(R.string.models_loading));
                reloadModel(this);
                installed();
            } else {
                snackbar(getString(snapshot.failure
                        == ModelImportTask.Failure.DEFAULT_MODEL_MISMATCH
                        ? R.string.models_import_default_mismatch
                        : R.string.models_import_failed));
                refreshList();
            }
        });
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

    private void reloadAfterPreferenceChange() {
        // Preferences are available during setup, before there is an engine to reload.
        if (!hasAnyUsableModel()) return;
        showModelStatus(getString(R.string.models_loading));
        reloadModel(this);
    }

    private void reloadModel(ModelsActivity activity) {
        reloadModelNative(ModelDownloadService.beginActivation(activity, ""));
    }

    private void reloadModelWhenIdle() {
        reloadDownloadedModelNative(ModelDownloadService.beginActivation(this, ""));
    }

    private native void reloadModelNative(ModelDownloadService.Activation activation);

    private native void reloadDownloadedModelNative(ModelDownloadService.Activation activation);
}
