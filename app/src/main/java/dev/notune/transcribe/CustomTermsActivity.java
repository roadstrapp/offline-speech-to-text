package dev.notune.transcribe;

import android.content.DialogInterface;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.BidiFormatter;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import androidx.core.view.ViewCompat;

import com.google.android.material.bottomnavigation.BottomNavigationView;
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
    private int supportText;
    private int wordsTip = R.string.dictionary_words_tip;
    private List<String> preferredWords = Collections.emptyList();
    private boolean bulkEditing;
    private View header;
    private View footer;
    private TextView countText;
    private boolean whisperPromptActive;
    private TextView loadError;
    private TextView correctionsPausedNotice;
    private Button correctionsAddButton;
    private MaterialSwitch correctionsEnabledSwitch;
    private ListView entries;
    private final EntryRows rows = new EntryRows();
    private boolean updatingCorrectionsSwitch;
    private List<PersonalCorrections.Rule> correctionRules = Collections.emptyList();
    private List<PersonalCorrections.Group> correctionGroups = Collections.emptyList();
    private String savedWordsText;
    private String storedWordsText;
    private int section;
    private AlertDialog entryDialog;
    private TextInputEditText draftHeard;
    private TextInputEditText draftWritten;
    private int draftIndex = -1;
    private boolean correctionsLoaded;
    private boolean correctionsLoadFailed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_custom_terms);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (bulkEditing) leaveBulkEditor(() -> showBulkEditor(false));
                else finish();
            }
        });
        OsttNavigation.bind(this, R.id.navigation_dictionary, this::leaveBulkEditor);
        entries = findViewById(R.id.personal_corrections_rows);
        header = getLayoutInflater().inflate(R.layout.personal_corrections_header, entries, false);
        footer = getLayoutInflater().inflate(R.layout.dictionary_footer, entries, false);
        entries.setItemsCanFocus(true);
        entries.addHeaderView(header, null, false);
        entries.addFooterView(footer, null, false);
        entries.setAdapter(rows);
        BottomNavigationView navigation = findViewById(R.id.main_navigation);
        // In very short windows the pinned actions and tabs can consume the whole list.
        View container = (View) entries.getParent();
        // A request from a view hidden during layout can be discarded. Recheck
        // the latest insets and size after this layout pass instead.
        Runnable fitNavigation = () -> {
            int height = container.getHeight() - container.getPaddingTop() - container.getPaddingBottom();
            int minimum = Math.round(250 * getResources().getDisplayMetrics().density);
            int visibility = height < minimum ? View.GONE : View.VISIBLE;
            if (navigation.getVisibility() != visibility) navigation.setVisibility(visibility);
        };
        container.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                view.post(fitNavigation));
        navigation.setOnItemReselectedListener(item -> leaveBulkEditor(() -> {
            if (bulkEditing) showBulkEditor(false);
            entries.setSelection(0);
        }));
        ViewCompat.setAccessibilityHeading(header.findViewById(R.id.dictionary_heading), true);
        View savedHeading = header.findViewById(R.id.dictionary_saved);
        ViewCompat.setAccessibilityHeading(savedHeading, true);
        Configuration config = getResources().getConfiguration();
        if (config.screenWidthDp < 320 * config.fontScale) {
            // Keep the action from squeezing a translated section heading into a few letters.
            LinearLayout controls = header.findViewById(R.id.dictionary_heading_row);
            controls.setOrientation(LinearLayout.VERTICAL);
            controls.setGravity(Gravity.START);
            savedHeading.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        header.findViewById(R.id.dictionary_tab_words).setOnClickListener(view -> showSection(0));
        header.findViewById(R.id.dictionary_tab_corrections).setOnClickListener(view -> showSection(1));
        header.findViewById(R.id.dictionary_preferred_section)
                .setOnClickListener(view -> showBulkEditor(true));
        footer.findViewById(R.id.dictionary_info).setOnClickListener(view -> showSectionInfo());
        footer.findViewById(R.id.personal_corrections_clear)
                .setOnClickListener(view -> confirmClearCorrections());
        findViewById(R.id.dictionary_add_word).setOnClickListener(view -> showEntryEditor(-1, "", ""));
        findViewById(R.id.dictionary_bulk_done).setOnClickListener(view -> {
            if (flushWords()) showBulkEditor(false);
            else editor.requestFocus();
        });
        editor = findViewById(R.id.custom_terms_editor);
        wordsInput = findViewById(R.id.custom_terms_input);
        countText = findViewById(R.id.custom_terms_count);
        findViewById(R.id.custom_terms_clear).setOnClickListener(view -> confirmClear());
        loadWords();
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (!bulkEditing) return;
                wordsHandler.removeCallbacks(saveWordsAfterTyping);
                wordsHandler.postDelayed(saveWordsAfterTyping, WORDS_SAVE_DELAY_MS);
            }
        });
        loadError = header.findViewById(R.id.personal_corrections_load_error);
        correctionsPausedNotice = header.findViewById(R.id.personal_corrections_paused);
        correctionsAddButton = findViewById(R.id.personal_corrections_add);
        correctionsEnabledSwitch = header.findViewById(R.id.personal_corrections_enabled);
        correctionsAddButton.setOnClickListener(view -> showEntryEditor(-1, "", ""));
        showSection(savedInstanceState == null ? 0 : savedInstanceState.getInt("dictionary_section", 0));
        if (savedInstanceState != null && savedInstanceState.getBoolean("dictionary_bulk")) {
            showBulkEditor(true);
        }
        boolean openCorrections = savedInstanceState == null
                && getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_OPEN_CORRECTIONS, false);
        if (openCorrections) {
            showSection(1);
        }
        if (savedInstanceState != null && savedInstanceState.getBoolean("dictionary_draft_open")) {
            int index = savedInstanceState.getInt("dictionary_draft_index", -1);
            String written = savedInstanceState.getString("dictionary_draft_written", "");
            showEntryEditor(index, savedInstanceState.getString("dictionary_draft_heard", ""),
                    written);
        } else if (openCorrections && !correctionsLoadFailed) {
            String prefill = getIntent().getStringExtra(EXTRA_HEARD_PREFILL);
            if (prefill == null) prefill = "";
            prefill = prefill.trim().replaceAll("\\s+", " ");
            if (prefill.codePointCount(0, prefill.length()) > PersonalCorrections.MAX_SIDE_CODE_POINTS) {
                prefill = "";
            }
            showEntryEditor(-1, prefill, "");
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
        if (correctionsLoaded) {
            loadCorrections();
            refreshEntries();
        }
    }

    @Override
    protected void onPause() {
        if (bulkEditing) flushWords();
        super.onPause();
    }

    private void loadWords() {
        try {
            CustomTerms.Parsed parsed = CustomTerms.read(getFilesDir());
            preferredWords = parsed.terms;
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
            correctionRules = parsed.rules;
            correctionGroups = PersonalCorrections.groups(correctionRules);
        } catch (IOException | PersonalCorrections.InvalidCorrectionsException error) {
            correctionsLoadFailed = true;
            snackbar(getString(R.string.dictionary_corrections_unreadable));
            // Preserve unreadable bytes until the explicit Clear confirmation.
            correctionRules = Collections.emptyList();
            correctionGroups = Collections.emptyList();
        }
    }

    private void showSection(int selected) {
        section = selected == 1 ? 1 : 0;
        if (section == 1 && !correctionsLoaded) {
            loadCorrections();
            correctionsLoaded = true;
        }
        boolean words = section == 0;
        header.findViewById(R.id.dictionary_tab_words).setSelected(words);
        header.findViewById(R.id.dictionary_tab_corrections).setSelected(!words);
        header.findViewById(R.id.dictionary_words_indicator).setVisibility(
                words ? View.VISIBLE : View.INVISIBLE);
        header.findViewById(R.id.dictionary_corrections_indicator).setVisibility(
                words ? View.INVISIBLE : View.VISIBLE);
        header.findViewById(R.id.dictionary_preferred_section).setVisibility(
                words ? View.VISIBLE : View.GONE);
        correctionsEnabledSwitch.setVisibility(words ? View.GONE : View.VISIBLE);
        ((TextView) header.findViewById(R.id.dictionary_intro)).setText(words
                ? R.string.dictionary_words_intro : R.string.dictionary_corrections_intro);
        ((TextView) header.findViewById(R.id.dictionary_saved)).setText(words
                ? R.string.dictionary_saved_words : R.string.dictionary_saved_corrections);
        showBulkEditor(false);
        entries.setSelection(0);
    }

    private void refreshEntries() {
        boolean words = section == 0;
        rows.notifyDataSetChanged();
        boolean unreadable = words ? storedWordsText == null : correctionsLoadFailed;
        TextView empty = header.findViewById(R.id.dictionary_empty);
        empty.setVisibility(rows.getCount() == 0 && !unreadable ? View.VISIBLE : View.GONE);
        empty.setText(words ? R.string.dictionary_empty_words : R.string.dictionary_empty_corrections);
        ((TextView) footer.findViewById(R.id.dictionary_tip)).setText(
                words ? wordsTip : R.string.dictionary_corrections_tip);
        footer.findViewById(R.id.personal_corrections_clear).setVisibility(
                !words && (unreadable || !correctionRules.isEmpty()) ? View.VISIBLE : View.GONE);
        entries.setFastScrollEnabled(rows.getCount() > 50);
        if (words) {
            correctionsPausedNotice.setVisibility(View.GONE);
            boolean full = preferredWords.size() >= CustomTerms.MAX_TERMS;
            loadError.setText(unreadable ? getString(R.string.custom_terms_load_failed)
                    : getString(R.string.dictionary_max_words, CustomTerms.MAX_TERMS));
            loadError.setVisibility(unreadable || full ? View.VISIBLE : View.GONE);
            findViewById(R.id.dictionary_add_word).setEnabled(!unreadable && !full);
        } else {
            updateCorrectionsValidation();
        }
    }

    private void showBulkEditor(boolean show) {
        if (bulkEditing && !show) {
            editor.clearFocus();
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(
                    editor.getWindowToken(), 0);
        }
        bulkEditing = show;
        entries.setVisibility(show ? View.GONE : View.VISIBLE);
        findViewById(R.id.dictionary_bulk_editor).setVisibility(show ? View.VISIBLE : View.GONE);
        findViewById(R.id.dictionary_bulk_done).setVisibility(show ? View.VISIBLE : View.GONE);
        findViewById(R.id.dictionary_add_word).setVisibility(
                !show && section == 0 ? View.VISIBLE : View.GONE);
        correctionsAddButton.setVisibility(section == 1 ? View.VISIBLE : View.GONE);
        if (!show) refreshEntries();
    }

    private void showSectionInfo() {
        String message = section == 0
                ? getString(R.string.dictionary_words_help) + "\n\n" + getString(supportText)
                : getString(R.string.dictionary_correction_explanation) + "\n\n"
                        + getString(R.string.personal_corrections_desc);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dictionary_how_it_works)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt("dictionary_section", section);
        outState.putBoolean("dictionary_bulk", bulkEditing);
        if (entryDialog != null && entryDialog.isShowing()) {
            outState.putBoolean("dictionary_draft_open", true);
            outState.putInt("dictionary_draft_index", draftIndex);
            if (section == 1) outState.putString("dictionary_draft_heard", draftHeard.getText().toString());
            outState.putString("dictionary_draft_written", draftWritten.getText().toString());
        }
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        wordsHandler.removeCallbacks(saveWordsAfterTyping);
        if (entryDialog != null) entryDialog.dismiss();
        super.onDestroy();
    }

    private void leaveBulkEditor(Runnable action) {
        if (!bulkEditing || flushWords()) {
            action.run();
        } else {
            confirmDiscard(() -> {
                editor.setText(savedWordsText);
                wordsHandler.removeCallbacks(saveWordsAfterTyping);
                wordsInput.setError(storedWordsText == null
                        ? getString(R.string.custom_terms_load_failed) : null);
                action.run();
            });
        }
    }

    private void confirmDiscard(Runnable discard) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dictionary_discard_title)
                .setMessage(R.string.dictionary_discard_message)
                .setNegativeButton(R.string.dictionary_keep_editing, null)
                .setPositiveButton(R.string.dictionary_discard, (dialog, which) -> discard.run())
                .show();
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
            preferredWords = parsed.terms;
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
                        preferredWords = Collections.emptyList();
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
        refreshEntries();
    }

    private final class EntryRows extends BaseAdapter {
        @Override public int getCount() {
            return section == 0 ? preferredWords.size() : correctionGroups.size();
        }

        @Override public Object getItem(int position) {
            return section == 0 ? preferredWords.get(position) : correctionGroups.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Button edit = (Button) (convertView == null ? getLayoutInflater().inflate(
                    R.layout.item_personal_correction, parent, false) : convertView);
            if (section == 0) {
                String word = preferredWords.get(position);
                edit.setText(word);
                edit.setContentDescription(getString(R.string.dictionary_edit_word_label, word));
                edit.setOnClickListener(view -> showEntryEditor(position, "", word));
            } else {
                PersonalCorrections.Group group = correctionGroups.get(position);
                int count = group.heard.size();
                CharSequence label;
                String spoken;
                if (count == 1 && !group.hasInactiveRules) {
                    String heard = group.heard.get(0);
                    BidiFormatter bidi = BidiFormatter.getInstance();
                    SpannableStringBuilder pair = new SpannableStringBuilder();
                    pair.append(bidi.unicodeWrap(heard), new ForegroundColorSpan(getColor(R.color.colorOnSurfaceVariant)),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    pair.setSpan(new TypefaceSpan("sans-serif"), 0, pair.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    pair.append(bidi.isRtlContext() ? "  ←  " : "  →  ", new ForegroundColorSpan(getColor(R.color.colorPrimary)),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    label = pair.append(bidi.unicodeWrap(group.written));
                    spoken = getString(R.string.dictionary_read_rule, heard, group.written);
                } else {
                    spoken = count == 1
                            ? getString(R.string.dictionary_correction_item, group.heard.get(0), group.written)
                            : getString(R.string.dictionary_correction_group, group.written, count);
                    if (group.hasInactiveRules) {
                        spoken = getString(R.string.dictionary_correction_inactive_group, spoken);
                    }
                    label = spoken;
                }
                edit.setText(label);
                edit.setContentDescription(getString(R.string.dictionary_edit_rule_label, spoken));
                edit.setOnClickListener(view -> showEntryEditor(
                        position, String.join("\n", group.heard), group.written));
            }
            return edit;
        }
    }

    private void showEntryEditor(int requestedIndex, String originalValue, String replacementValue) {
        boolean correction = section == 1;
        int index = requestedIndex >= 0 && requestedIndex < rows.getCount() ? requestedIndex : -1;
        draftIndex = index;
        PersonalCorrections.Group group = correction && index >= 0 ? correctionGroups.get(index) : null;
        String savedHeard = group == null ? "" : String.join("\n", group.heard);
        String savedWritten = index < 0 ? "" : correction ? group.written : preferredWords.get(index);

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, 0);
        TextInputLayout heardLayout = new TextInputLayout(this);
        if (correction) {
            heardLayout.setHint(getString(R.string.personal_corrections_original_hint));
            heardLayout.setHelperText(getString(R.string.dictionary_heard_hint));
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
        }
        TextInputLayout writtenLayout = new TextInputLayout(this);
        draftWritten = new TextInputEditText(writtenLayout.getContext());
        if (correction) {
            writtenLayout.setHint(getString(R.string.personal_corrections_replacement_hint));
            draftWritten.setId(R.id.personal_correction_replacement);
        } else {
            writtenLayout.setHint(getString(R.string.dictionary_word_hint));
            draftWritten.setId(R.id.dictionary_word);
        }
        draftWritten.setSaveEnabled(false);
        draftWritten.setSingleLine(true);
        draftWritten.setFilters(new InputFilter[] {
                new InputFilter.LengthFilter(2 * (correction
                        ? PersonalCorrections.MAX_SIDE_CODE_POINTS : CustomTerms.MAX_TERM_CODE_POINTS))
        });
        draftWritten.setText(replacementValue);
        draftWritten.setSelection(draftWritten.length());
        writtenLayout.addView(draftWritten);
        form.addView(writtenLayout);
        ScrollView scrollForm = new ScrollView(this);
        scrollForm.addView(form);
        int title = correction
                ? (index < 0 ? R.string.dictionary_add_correction : R.string.dictionary_edit_correction)
                : (index < 0 ? R.string.dictionary_add_word : R.string.dictionary_edit_word);
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setBackground(androidx.appcompat.content.res.AppCompatResources.getDrawable(
                        this, R.drawable.bg_dialog_outline))
                .setTitle(title)
                .setView(scrollForm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.dictionary_save, null)
                .setCancelable(false);
        if (index >= 0) builder.setNeutralButton(R.string.dictionary_remove, null);
        entryDialog = builder.create();
        entryDialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        entryDialog.show();
        if (correction && originalValue.isEmpty()) draftHeard.requestFocus();
        else draftWritten.requestFocus();

        if (index >= 0) {
            entryDialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(view -> {
                if (correction) confirmRemoveCorrection(group, writtenLayout);
                else confirmRemoveWord(index, writtenLayout);
            });
        }
        Runnable cancel = () -> {
            boolean changed = (correction && !savedHeard.equals(draftHeard.getText().toString()))
                    || !savedWritten.equals(draftWritten.getText().toString());
            if (changed) confirmDiscard(entryDialog::dismiss);
            else entryDialog.dismiss();
        };
        entryDialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener(view -> cancel.run());
        entryDialog.getOnBackPressedDispatcher().addCallback(new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { cancel.run(); }
        });
        entryDialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(view -> {
            writtenLayout.setError(null);
            if (correction) saveCorrection(group, heardLayout, writtenLayout);
            else saveWord(index, draftWritten.getText().toString(), writtenLayout);
        });
    }

    private void confirmRemoveWord(int index, TextInputLayout input) {
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.dictionary_remove_word, preferredWords.get(index)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.dictionary_remove,
                        (dialog, which) -> saveWord(index, null, input))
                .show();
    }

    private void saveWord(int index, String value, TextInputLayout input) {
        if (storedWordsText == null) {
            input.setError(getString(R.string.custom_terms_load_failed));
            return;
        }
        List<String> next = new ArrayList<>(preferredWords);
        if (value == null) {
            next.remove(index);
        } else {
            String word = DictionaryText.normalize(value);
            if (word.codePoints().allMatch(Character::isSpaceChar)) {
                input.setError(getString(R.string.dictionary_empty_word));
                return;
            }
            if (index < 0) next.add(word);
            else next.set(index, word);
        }
        try {
            CustomTerms.Parsed parsed = CustomTerms.parse(String.join("\n", next));
            // Bulk paste accepts duplicates, but a single edit must never silently drop another row.
            if (parsed.terms.size() != next.size()) {
                input.setError(getString(R.string.dictionary_duplicate_word));
                return;
            }
            CustomTerms.writeParsed(getFilesDir(), parsed);
            preferredWords = parsed.terms;
            savedWordsText = storedWordsText = parsed.storedText;
            editor.setText(savedWordsText);
            editor.setSelection(editor.length());
            showWordsCount(parsed);
            refreshEntries();
            entryDialog.dismiss();
            if (index < 0) entries.setSelection(preferredWords.size());
        } catch (CustomTerms.InvalidTermsException error) {
            input.setError(problemMessage(error.problem));
        } catch (IOException error) {
            input.setError(getString(R.string.custom_terms_save_failed));
        }
    }

    private void saveCorrection(PersonalCorrections.Group saved, TextInputLayout heardLayout,
            TextInputLayout writtenLayout) {
        if (correctionsLoadFailed) {
            heardLayout.setError(getString(R.string.dictionary_corrections_unreadable));
            return;
        }
        heardLayout.setError(null);
        String heard = draftHeard.getText().toString();
        String written = draftWritten.getText().toString();
        try {
            List<PersonalCorrections.Rule> next = PersonalCorrections.editGroup(
                    currentCorrectionRules(saved), saved == null ? null : saved.written, heard, written);
            PersonalCorrections.Parsed parsed = PersonalCorrections.writePairs(getFilesDir(), next);
            setCorrectionRows(parsed.rules);
            entryDialog.dismiss();
            if (correctionsEnabledSwitch.isChecked()) {
                snackbar(getString(R.string.personal_corrections_saved, parsed.rules.size()));
            } else {
                Snackbar.make(findViewById(android.R.id.content),
                                R.string.dictionary_corrections_saved_off, Snackbar.LENGTH_LONG)
                        .setAnchorView(correctionsAddButton)
                        .setAction(R.string.dictionary_corrections_turn_on,
                                ignored -> correctionsEnabledSwitch.setChecked(true))
                        .show();
            }
        } catch (PersonalCorrections.InvalidCorrectionsException error) {
            boolean replacementInvalid = written.codePoints().allMatch(Character::isSpaceChar)
                    || written.codePointCount(0, written.length()) > PersonalCorrections.MAX_SIDE_CODE_POINTS
                    || error.problem == PersonalCorrections.Problem.NUMBER_MISMATCH;
            TextInputLayout input = replacementInvalid ? writtenLayout : heardLayout;
            input.setError(correctionsProblemMessage(error.problem));
            input.getEditText().requestFocus();
        } catch (IOException error) {
            writtenLayout.setError(getString(R.string.personal_corrections_save_failed));
        }
    }

    private void confirmRemoveCorrection(PersonalCorrections.Group group, TextInputLayout input) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.personal_corrections_remove)
                .setMessage(group.heard.size() == 1
                        ? getString(R.string.dictionary_correction_item, group.heard.get(0), group.written)
                        : getString(R.string.dictionary_correction_remove_group,
                                group.heard.size(), group.written))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.personal_corrections_remove, (dialog, which) -> {
                    try {
                        List<PersonalCorrections.Rule> next = new ArrayList<>(currentCorrectionRules(group));
                        next.removeIf(rule -> rule.written.equals(group.written));
                        PersonalCorrections.Parsed parsed = PersonalCorrections.writePairs(
                                getFilesDir(), next);
                        setCorrectionRows(parsed.rules);
                        entryDialog.dismiss();
                    } catch (PersonalCorrections.InvalidCorrectionsException | IOException error) {
                        input.setError(getString(R.string.personal_corrections_save_failed));
                    }
                }).show();
    }

    private List<PersonalCorrections.Rule> currentCorrectionRules(PersonalCorrections.Group opened)
            throws IOException, PersonalCorrections.InvalidCorrectionsException {
        List<PersonalCorrections.Rule> current = PersonalCorrections.read(getFilesDir()).rules;
        if (opened != null) {
            List<String> heard = new ArrayList<>();
            for (PersonalCorrections.Rule rule : current) {
                if (rule.written.equals(opened.written)) heard.add(rule.heard);
            }
            if (!heard.equals(opened.heard)) {
                throw new IOException("Correction changed while its editor was open");
            }
        }
        return current;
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
        boolean full = correctionRules.size() >= PersonalCorrections.MAX_RULES;
        loadError.setText(correctionsLoadFailed
                ? R.string.dictionary_corrections_unreadable
                : R.string.dictionary_corrections_inactive_warning);
        boolean hasInactiveRules = correctionGroups.stream().anyMatch(group -> group.hasInactiveRules);
        if (full && !hasInactiveRules) loadError.setText(
                getString(R.string.dictionary_max_corrections, PersonalCorrections.MAX_RULES));
        loadError.setVisibility(correctionsLoadFailed || hasInactiveRules || full
                ? View.VISIBLE : View.GONE);
        correctionsEnabledSwitch.setEnabled(!correctionsLoadFailed);
        correctionsAddButton.setEnabled(!correctionsLoadFailed && !full);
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
        ModelGuidance.PreferredWords method = descriptor == null
                ? ModelGuidance.PreferredWords.UNKNOWN : ModelGuidance.preferredWords(descriptor);
        whisperPromptActive = method == ModelGuidance.PreferredWords.TEXT_HINTS;
        wordsTip = R.string.dictionary_words_tip;
        switch (method) {
            case AUDIO_CHECK:
                boolean granite = ModelCatalog.GRANITE_5_FILE.equals(descriptor.fileName);
                supportText = granite ? R.string.custom_terms_support_granite_5 : R.string.dictionary_words_support;
                wordsTip = granite ? R.string.dictionary_words_tip_granite : R.string.dictionary_words_tip_audio;
                break;
            case WORD_BOOST:
                supportText = ModelGuidance.isLanguagePack(descriptor)
                        ? R.string.dictionary_words_support : R.string.custom_terms_support_unavailable;
                wordsTip = R.string.dictionary_words_tip_boost;
                break;
            case TEXT_HINTS:
                supportText = R.string.custom_terms_support_whisper;
                wordsTip = R.string.dictionary_words_tip_whisper;
                break;
            case TEXT_ONLY:
                supportText = ModelCatalog.GRANITE_4_1_2B_FILE.equals(descriptor.fileName)
                        ? R.string.custom_terms_support_granite_2b : R.string.dictionary_words_support;
                break;
            default:
                supportText = R.string.custom_terms_support_unknown;
        }
        if (section == 0) {
            ((TextView) footer.findViewById(R.id.dictionary_tip)).setText(wordsTip);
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
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG)
                .setAnchorView(findViewById(R.id.main_navigation)).show();
    }
}
