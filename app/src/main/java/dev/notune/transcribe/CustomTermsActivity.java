package dev.notune.transcribe;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputLayout;
import com.google.android.material.textfield.TextInputEditText;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Compact editor for model-aware hints and all-model exact corrections. */
public final class CustomTermsActivity extends AppCompatActivity {
    static final String EXTRA_OPEN_CORRECTIONS = "dev.notune.transcribe.OPEN_CORRECTIONS";
    static final String EXTRA_HEARD_PREFILL = "dev.notune.transcribe.HEARD_PREFILL";
    private static final long WORDS_SAVE_DELAY_MS = 350;

    private final Handler wordsHandler = new Handler(Looper.getMainLooper());
    private final Runnable saveWordsAfterTyping = () -> flushWords();
    private EditText editor;
    private TextInputLayout wordsInput;
    private TextView supportText;
    private TextView countText;
    private boolean whisperPromptActive;
    private TextView correctionsLoadError;
    private TextView correctionsPausedNotice;
    private Button correctionsAddButton;
    private MaterialSwitch correctionsEnabledSwitch;
    private ListView correctionsList;
    private CorrectionRows correctionRows;
    private boolean updatingCorrectionsSwitch;
    private List<PersonalCorrections.Rule> correctionRules = Collections.emptyList();
    private List<PersonalCorrections.Group> correctionGroups = Collections.emptyList();
    private String savedWordsText;
    private String storedWordsText;
    private int section;
    private AlertDialog correctionDialog;
    private TextInputEditText draftHeard;
    private TextInputEditText draftWritten;
    private int draftIndex = -1;
    private boolean correctionsLoaded;
    private boolean correctionsLoadFailed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { attemptFinish(); }
        });
        setContentView(R.layout.activity_custom_terms);

        findViewById(R.id.custom_terms_close).setOnClickListener(view -> attemptFinish());
        findViewById(R.id.dictionary_tab_words).setOnClickListener(view -> showSection(0));
        findViewById(R.id.dictionary_tab_corrections).setOnClickListener(view -> {
            flushWords();
            showSection(1);
        });
        findViewById(R.id.dictionary_info).setOnClickListener(view -> showSectionInfo());
        editor = findViewById(R.id.custom_terms_editor);
        wordsInput = findViewById(R.id.custom_terms_input);
        supportText = findViewById(R.id.custom_terms_support);
        countText = findViewById(R.id.custom_terms_count);
        findViewById(R.id.custom_terms_clear).setOnClickListener(view -> confirmClear());
        loadWords();
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                wordsHandler.removeCallbacks(saveWordsAfterTyping);
                wordsHandler.postDelayed(saveWordsAfterTyping, WORDS_SAVE_DELAY_MS);
            }
        });
        correctionsList = findViewById(R.id.personal_corrections_rows);
        View header = getLayoutInflater().inflate(R.layout.personal_corrections_header,
                correctionsList, false);
        correctionsList.setItemsCanFocus(true);
        correctionsList.addHeaderView(header, null, false);
        correctionRows = new CorrectionRows();
        correctionsList.setAdapter(correctionRows);
        correctionsLoadError = header.findViewById(R.id.personal_corrections_load_error);
        correctionsPausedNotice = header.findViewById(R.id.personal_corrections_paused);
        correctionsAddButton = header.findViewById(R.id.personal_corrections_add);
        correctionsEnabledSwitch = header.findViewById(R.id.personal_corrections_enabled);
        correctionsEnabledSwitch.setSaveEnabled(false);
        correctionsAddButton.setOnClickListener(view -> showCorrectionEditor(-1, "", ""));
        header.findViewById(R.id.personal_corrections_clear)
                .setOnClickListener(view -> confirmClearCorrections());
        header.findViewById(R.id.dictionary_corrections_info)
                .setOnClickListener(view -> showSectionInfo());
        showSection(savedInstanceState == null ? 0 : savedInstanceState.getInt("dictionary_section", 0));
        boolean openCorrections = savedInstanceState == null
                && getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_OPEN_CORRECTIONS, false);
        if (openCorrections) {
            showSection(1);
        }
        if (savedInstanceState != null && savedInstanceState.getBoolean("dictionary_draft_open")) {
            showCorrectionEditor(savedInstanceState.getInt("dictionary_draft_index", -1),
                    savedInstanceState.getString("dictionary_draft_heard", ""),
                    savedInstanceState.getString("dictionary_draft_written", ""));
        } else if (openCorrections && !correctionsLoadFailed) {
            String prefill = getIntent().getStringExtra(EXTRA_HEARD_PREFILL);
            if (prefill == null) prefill = "";
            prefill = prefill.trim().replaceAll("\\s+", " ");
            if (prefill.codePointCount(0, prefill.length()) > PersonalCorrections.MAX_SIDE_CODE_POINTS) {
                prefill = "";
            }
            showCorrectionEditor(-1, prefill, "");
        }
        correctionsEnabledSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingCorrectionsSwitch) return;
            try {
                PersonalCorrections.setEnabled(getFilesDir(), checked);
                snackbar(getString(checked
                        ? R.string.personal_corrections_enabled_notice
                        : R.string.personal_corrections_disabled_notice));
            } catch (IOException error) {
                setCorrectionsSwitch(!checked);
                snackbar(getString(R.string.personal_corrections_save_failed));
            }
            updateCorrectionsPausedNotice();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateSupport();
    }

    @Override
    protected void onPause() {
        flushWords();
        super.onPause();
    }

    private void loadWords() {
        try {
            CustomTerms.Parsed parsed = CustomTerms.read(getFilesDir());
            storedWordsText = parsed.storedText;
            editor.setText(parsed.storedText);
            editor.setSelection(editor.length());
        } catch (IOException | CustomTerms.InvalidTermsException error) {
            wordsInput.setError(getString(R.string.custom_terms_load_failed));
            // Preserve recoverability if an older or externally restored file
            // does not meet the current bounds: show its bounded raw contents
            // so the user can edit or clear it, but native code will ignore it.
            File file = new File(getFilesDir(), CustomTerms.FILE_NAME);
            try {
                if (file.isFile() && file.length() <= 65536) {
                    editor.setText(DictionaryFiles.read(file, 65536));
                }
            } catch (IOException ignored) {
                editor.setText("");
            }
        }
        savedWordsText = editor.getText().toString();
    }

    private void loadCorrections() {
        setCorrectionsSwitch(PersonalCorrections.isEnabled(getFilesDir()));
        try {
            PersonalCorrections.Parsed parsed = PersonalCorrections.read(getFilesDir());
            correctionsLoadFailed = false;
            setCorrectionRows(parsed.rules);
        } catch (IOException | PersonalCorrections.InvalidCorrectionsException error) {
            correctionsLoadFailed = true;
            snackbar(getString(R.string.dictionary_corrections_unreadable));
            // Preserve unreadable bytes until the explicit Clear confirmation.
            setCorrectionRows(Collections.emptyList());
        }
    }

    private void showSection(int selected) {
        section = selected == 1 ? 1 : 0;
        if (section == 1 && !correctionsLoaded) {
            loadCorrections();
            correctionsLoaded = true;
        }
        findViewById(R.id.dictionary_preferred_section).setVisibility(
                section == 0 ? View.VISIBLE : View.GONE);
        findViewById(R.id.dictionary_info).setVisibility(
                section == 0 ? View.VISIBLE : View.GONE);
        correctionsList.setVisibility(section == 1 ? View.VISIBLE : View.GONE);
        com.google.android.material.button.MaterialButton words =
                findViewById(R.id.dictionary_tab_words);
        com.google.android.material.button.MaterialButton corrections =
                findViewById(R.id.dictionary_tab_corrections);
        words.setCheckable(true);
        corrections.setCheckable(true);
        words.setChecked(section == 0);
        words.setSelected(section == 0);
        corrections.setChecked(section == 1);
        corrections.setSelected(section == 1);
    }

    private void showSectionInfo() {
        String message = section == 0
                ? getString(R.string.dictionary_words_explanation) + "\n\n" + supportText.getText()
                : getString(R.string.dictionary_correction_explanation);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dictionary_how_it_works)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt("dictionary_section", section);
        if (correctionDialog != null && correctionDialog.isShowing()) {
            outState.putBoolean("dictionary_draft_open", true);
            outState.putInt("dictionary_draft_index", draftIndex);
            outState.putString("dictionary_draft_heard", draftHeard.getText().toString());
            outState.putString("dictionary_draft_written", draftWritten.getText().toString());
        }
        super.onSaveInstanceState(outState);
    }


    @Override
    protected void onDestroy() {
        wordsHandler.removeCallbacks(saveWordsAfterTyping);
        if (correctionDialog != null) correctionDialog.dismiss();
        super.onDestroy();
    }

    private void attemptFinish() {
        if (flushWords()) {
            finish();
        } else {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dictionary_discard_title)
                    .setMessage(R.string.dictionary_discard_message)
                    .setNegativeButton(R.string.dictionary_keep_editing, null)
                    .setPositiveButton(R.string.dictionary_discard, (dialog, which) -> {
                        editor.setText(savedWordsText);
                        finish();
                    })
                    .show();
        }
    }

    private boolean flushWords() {
        wordsHandler.removeCallbacks(saveWordsAfterTyping);
        String text = editor.getText().toString();
        if (savedWordsText.equals(text)) {
            if (storedWordsText != null) wordsInput.setError(null);
            return true;
        }
        try {
            CustomTerms.Parsed parsed = CustomTerms.parse(text);
            if (!parsed.storedText.equals(storedWordsText)) {
                CustomTerms.writeParsed(getFilesDir(), parsed);
                storedWordsText = parsed.storedText;
            }
            savedWordsText = text;
            wordsInput.setError(null);
            showWordsCount(parsed);
            return true;
        } catch (CustomTerms.InvalidTermsException error) {
            wordsInput.setError(problemMessage(error.problem));
        } catch (IOException error) {
            wordsInput.setError(getString(R.string.custom_terms_save_failed));
        }
        return false;
    }

    private void confirmClear() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.custom_terms_clear_title)
                .setMessage(R.string.custom_terms_clear_body)
                .setPositiveButton(R.string.custom_terms_clear, (dialog, which) -> {
                    try {
                        CustomTerms.write(getFilesDir(), "");
                        savedWordsText = "";
                        storedWordsText = "";
                        editor.setText("");
                        flushWords();
                        snackbar(getString(R.string.custom_terms_cleared));
                        updateSupport();
                    } catch (IOException | CustomTerms.InvalidTermsException error) {
                        snackbar(getString(R.string.custom_terms_save_failed));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmClearCorrections() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.personal_corrections_clear_title)
                .setMessage(R.string.personal_corrections_clear_body)
                .setPositiveButton(R.string.custom_terms_clear, (dialog, which) -> {
                    try {
                        PersonalCorrections.write(getFilesDir(), "");
                        correctionsLoadFailed = false;
                        setCorrectionRows(Collections.emptyList());
                        snackbar(getString(R.string.personal_corrections_cleared));
                    } catch (IOException | PersonalCorrections.InvalidCorrectionsException error) {
                        snackbar(getString(R.string.personal_corrections_save_failed));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void setCorrectionRows(List<PersonalCorrections.Rule> rules) {
        correctionRules = rules;
        correctionGroups = PersonalCorrections.groups(rules);
        correctionRows.notifyDataSetChanged();
        updateCorrectionsValidation();
    }

    private final class CorrectionRows extends BaseAdapter {
        @Override public int getCount() {
            return correctionGroups.size();
        }

        @Override public PersonalCorrections.Group getItem(int position) {
            return correctionGroups.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            PersonalCorrections.Group group = getItem(position);
            View row = convertView == null ? getLayoutInflater().inflate(
                    R.layout.item_personal_correction, parent, false) : convertView;
            Button edit = row.findViewById(R.id.personal_correction_edit);
            int count = group.heard.size();
            String label = count == 1
                    ? getString(R.string.dictionary_correction_item, group.heard.get(0), group.written)
                    : getString(R.string.dictionary_correction_group, group.written, count);
            edit.setText(group.hasInactiveRules
                    ? getString(R.string.dictionary_correction_inactive_group, label) : label);
            edit.setOnClickListener(view -> showCorrectionEditor(
                    position, String.join("\n", group.heard), group.written));
            ImageButton delete = row.findViewById(R.id.personal_correction_delete);
            delete.setContentDescription(getString(R.string.dictionary_remove_correction, group.written));
            delete.setOnClickListener(view -> confirmRemoveCorrection(group));
            return row;
        }
    }

    private void showCorrectionEditor(int requestedIndex, String originalValue, String replacementValue) {
        final int index = requestedIndex >= 0 && requestedIndex < correctionGroups.size()
                ? requestedIndex : -1;
        draftIndex = index;
        PersonalCorrections.Group saved = index < 0 ? null : correctionGroups.get(index);
        final String savedHeard = saved == null ? "" : String.join("\n", saved.heard);
        final String savedWritten = saved == null ? "" : saved.written;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, 0);
        TextInputLayout heardLayout = new TextInputLayout(this);
        heardLayout.setHint(getString(R.string.personal_corrections_original_hint));
        heardLayout.setHelperText(getString(R.string.dictionary_correction_variants_hint));
        draftHeard = new TextInputEditText(heardLayout.getContext());
        draftHeard.setId(R.id.personal_correction_original);
        draftHeard.setSaveEnabled(false);
        draftHeard.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        draftHeard.setGravity(Gravity.TOP | Gravity.START);
        draftHeard.setMinLines(2);
        draftHeard.setMaxLines(5);
        draftHeard.setFilters(new InputFilter[] {
                new InputFilter.LengthFilter(PersonalCorrections.MAX_FILE_BYTES)
        });
        draftHeard.setText(originalValue);
        heardLayout.addView(draftHeard);
        form.addView(heardLayout);
        TextInputLayout writtenLayout = new TextInputLayout(this);
        writtenLayout.setHint(getString(R.string.personal_corrections_replacement_hint));
        draftWritten = new TextInputEditText(writtenLayout.getContext());
        draftWritten.setId(R.id.personal_correction_replacement);
        draftWritten.setSaveEnabled(false);
        draftWritten.setSingleLine(true);
        draftWritten.setFilters(new InputFilter[] {
                new InputFilter.LengthFilter(2 * PersonalCorrections.MAX_SIDE_CODE_POINTS)
        });
        draftWritten.setText(replacementValue);
        writtenLayout.addView(draftWritten);
        form.addView(writtenLayout);
        ScrollView scrollForm = new ScrollView(this);
        scrollForm.addView(form);
        correctionDialog = new MaterialAlertDialogBuilder(this)
                .setBackground(androidx.appcompat.content.res.AppCompatResources.getDrawable(
                        this, R.drawable.bg_dialog_outline))
                .setTitle(index < 0 ? R.string.dictionary_add_correction
                        : R.string.dictionary_edit_correction)
                .setView(scrollForm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.dictionary_save_correction, null)
                .setCancelable(false)
                .create();
        correctionDialog.show();
        correctionDialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
                .setOnClickListener(view -> {
            boolean changed = !savedHeard.equals(draftHeard.getText().toString())
                    || !savedWritten.equals(draftWritten.getText().toString());
            if (changed) {
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.dictionary_discard_title)
                        .setMessage(R.string.dictionary_discard_message)
                        .setNegativeButton(R.string.dictionary_keep_editing, null)
                        .setPositiveButton(R.string.dictionary_discard,
                                (dialog, which) -> correctionDialog.dismiss()).show();
            } else {
                correctionDialog.dismiss();
            }
        });
        correctionDialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
            if (correctionsLoadFailed) {
                heardLayout.setError(getString(R.string.dictionary_corrections_unreadable));
                return;
            }
            heardLayout.setError(null);
            writtenLayout.setError(null);
            try {
                List<PersonalCorrections.Rule> next = PersonalCorrections.editGroup(
                        correctionRules, saved == null ? null : saved.written,
                        draftHeard.getText().toString(), draftWritten.getText().toString());
                PersonalCorrections.Parsed parsed = PersonalCorrections.writePairs(
                        getFilesDir(), next);
                setCorrectionRows(parsed.rules);
                correctionDialog.dismiss();
                if (correctionsEnabledSwitch.isChecked()) {
                    snackbar(getString(R.string.personal_corrections_saved, parsed.rules.size()));
                } else {
                    Snackbar.make(findViewById(android.R.id.content),
                                    R.string.dictionary_corrections_saved_off, Snackbar.LENGTH_LONG)
                            .setAction(R.string.dictionary_corrections_turn_on,
                                    ignored -> correctionsEnabledSwitch.setChecked(true))
                            .show();
                }
            } catch (PersonalCorrections.InvalidCorrectionsException error) {
                String message = correctionsProblemMessage(error.problem);
                heardLayout.setError(message);
                snackbar(message);
            } catch (IOException error) {
                snackbar(getString(R.string.personal_corrections_save_failed));
            }
        });
    }

    private void confirmRemoveCorrection(PersonalCorrections.Group group) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.personal_corrections_remove)
                .setMessage(group.heard.size() == 1
                        ? getString(R.string.dictionary_correction_item, group.heard.get(0), group.written)
                        : getString(R.string.dictionary_correction_remove_group,
                                group.heard.size(), group.written))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.personal_corrections_remove, (dialog, which) -> {
                    List<PersonalCorrections.Rule> next = new ArrayList<>(correctionRules);
                    next.removeIf(rule -> rule.written.equals(group.written));
                    try {
                        PersonalCorrections.Parsed parsed = PersonalCorrections.writePairs(
                                getFilesDir(), next);
                        setCorrectionRows(parsed.rules);
                    } catch (PersonalCorrections.InvalidCorrectionsException | IOException error) {
                        snackbar(getString(R.string.personal_corrections_save_failed));
                    }
                }).show();
    }

    private void setCorrectionsSwitch(boolean checked) {
        updatingCorrectionsSwitch = true;
        correctionsEnabledSwitch.setChecked(checked);
        updatingCorrectionsSwitch = false;
    }

    private void showWordsCount(CustomTerms.Parsed parsed) {
        countText.setText(whisperPromptActive
                ? getString(R.string.custom_terms_count_whisper,
                        parsed.terms.size(), CustomTerms.MAX_TERMS,
                        parsed.prompt.getBytes(StandardCharsets.UTF_8).length,
                        CustomTerms.MAX_PROMPT_UTF8_BYTES)
                : getString(R.string.custom_terms_count,
                        parsed.terms.size(), CustomTerms.MAX_TERMS));
    }

    private void updateCorrectionsPausedNotice() {
        correctionsPausedNotice.setVisibility(
                !correctionsLoadFailed && !correctionsEnabledSwitch.isChecked()
                        ? View.VISIBLE : View.GONE);
    }

    private void updateCorrectionsValidation() {
        updateCorrectionsPausedNotice();
        correctionsLoadError.setText(correctionsLoadFailed
                ? R.string.dictionary_corrections_unreadable
                : R.string.dictionary_corrections_inactive_warning);
        boolean hasInactiveRules = correctionGroups.stream().anyMatch(group -> group.hasInactiveRules);
        correctionsLoadError.setVisibility(correctionsLoadFailed || hasInactiveRules
                ? View.VISIBLE : View.GONE);
        correctionsEnabledSwitch.setEnabled(!correctionsLoadFailed);
        correctionsAddButton.setEnabled(
                !correctionsLoadFailed && correctionRules.size() < PersonalCorrections.MAX_RULES);
    }

    private void updateSupport() {
        String active = readSmallFile(new File(getFilesDir(), "active_model"));
        ModelDescriptor descriptor = active.isEmpty()
                ? (BuildConfig.HAS_BUNDLED_MODEL ? ModelCatalog.verifiedDefault() : null)
                : ModelCatalog.findByFileName(active);
        if (!active.isEmpty() && descriptor != null && !VerifiedModelProvenance.isVerified(
                getFilesDir(), new File(new File(getFilesDir(), "models"), active), descriptor)) {
            descriptor = null;
        }
        if (descriptor != null && ModelCatalog.GRANITE_5_FILE.equals(descriptor.fileName)) {
            whisperPromptActive = false;
            supportText.setText(R.string.custom_terms_support_granite_5);
        } else if (descriptor != null && ModelCatalog.GRANITE_4_1_2B_FILE.equals(descriptor.fileName)) {
            whisperPromptActive = false;
            supportText.setText(R.string.custom_terms_support_granite_2b);
        } else if (descriptor == null || descriptor.prompt == ModelDescriptor.Capability.UNKNOWN) {
            whisperPromptActive = false;
            supportText.setText(R.string.custom_terms_support_unknown);
        } else if (descriptor.prompt == ModelDescriptor.Capability.SUPPORTED) {
            whisperPromptActive = true;
            supportText.setText(R.string.custom_terms_support_whisper);
        } else {
            whisperPromptActive = false;
            supportText.setText(R.string.custom_terms_support_unavailable);
        }
        try {
            showWordsCount(CustomTerms.parse(editor.getText().toString()));
        } catch (CustomTerms.InvalidTermsException error) {
            wordsInput.setError(problemMessage(error.problem));
        }
    }

    private String correctionsProblemMessage(PersonalCorrections.Problem problem) {
        switch (problem) {
            case TOO_MANY_RULES:
                return getString(R.string.personal_corrections_error_count,
                        PersonalCorrections.MAX_RULES);
            case MISSING_SEPARATOR:
                return getString(R.string.personal_corrections_error_separator);
            case EMPTY_SIDE:
                return getString(R.string.personal_corrections_error_empty);
            case SIDE_TOO_LONG:
                return getString(R.string.personal_corrections_error_length,
                        PersonalCorrections.MAX_SIDE_CODE_POINTS);
            case FILE_TOO_LARGE:
                return getString(R.string.dictionary_corrections_file_too_large);
            case INVALID_CONTROL:
                return getString(R.string.personal_corrections_error_unsafe);
            case AMBIGUOUS_SOURCE:
                return getString(R.string.personal_corrections_error_duplicate);
            case NUMBER_MISMATCH:
            default:
                return getString(R.string.personal_corrections_error_number);
        }
    }

    private String problemMessage(CustomTerms.Problem problem) {
        switch (problem) {
            case TOO_MANY_TERMS:
                return getString(R.string.custom_terms_error_count, CustomTerms.MAX_TERMS);
            case TERM_TOO_LONG:
                return getString(R.string.custom_terms_error_length,
                        CustomTerms.MAX_TERM_CODE_POINTS);
            case SPECIAL_TOKEN:
                return getString(R.string.custom_terms_error_special);
            case INVALID_CONTROL:
                return getString(R.string.custom_terms_error_control);
            case PROMPT_TOO_LONG:
            default:
                return getString(R.string.custom_terms_error_budget);
        }
    }

    private static String readSmallFile(File file) {
        try {
            if (!file.isFile() || file.length() > 4096) return "";
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException error) {
            return "";
        }
    }

    private void snackbar(String message) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG).show();
    }
}
