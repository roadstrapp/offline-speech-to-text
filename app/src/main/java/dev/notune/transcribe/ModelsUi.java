package dev.notune.transcribe;

import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import com.google.android.material.button.MaterialButton;

import java.util.function.Consumer;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Shared row, type and table treatments for the model browser. */
final class ModelsUi {
    private static final int TEXT = R.color.colorOnSurface;
    private static final int MUTED = R.color.colorOnSurfaceVariant;
    private static final int ACCENT = R.color.colorPrimary;

    private final ModelsActivity context;
    private final boolean narrow;

    ModelsUi(ModelsActivity context) {
        this.context = context;
        Configuration config = context.getResources().getConfiguration();
        narrow = config.screenWidthDp / config.fontScale < 340;
    }

    private int dp(int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    private LinearLayout group(int direction) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(direction);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private TextView text(String value, int sp, int color, boolean medium) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(context.getColor(color));
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(2), 1f);
        if (medium) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Drawable icon(int drawable, int size, int color) {
        Drawable result = context.getDrawable(drawable).mutate();
        result.setBounds(0, 0, dp(size), dp(size));
        result.setTint(context.getColor(color));
        return result;
    }

    private void clickable(View view, Runnable action) {
        TypedValue ripple = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
        view.setBackgroundResource(ripple.resourceId);
        view.setFocusable(true);
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
        view.setOnClickListener(v -> action.run());
    }

    private void startIcon(TextView view, int icon, int size, int color) {
        view.setCompoundDrawablesRelative(icon(icon, size, color), null, null, null);
        view.setCompoundDrawablePadding(dp(8));
    }

    private void image(LinearLayout parent, int drawable, int size, int color, int gap) {
        ImageView view = new ImageView(context);
        view.setImageResource(drawable);
        view.setImageTintList(ColorStateList.valueOf(context.getColor(color)));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(size), dp(size));
        params.setMarginEnd(dp(gap));
        parent.addView(view, params);
    }

    void back(LinearLayout parent, String label, Runnable action) {
        TextView button = text(label, 16, TEXT, true);
        startIcon(button, R.drawable.ic_arrow_back, 24, TEXT);
        button.setCompoundDrawablePadding(dp(18));
        button.setMinHeight(dp(48));
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.setContentDescription(context.getString(R.string.models_back) + ", " + label);
        clickable(button, action);
        parent.addView(button, WRAP_CONTENT, WRAP_CONTENT);
    }

    void title(LinearLayout parent, String title, Runnable compare) {
        title(parent, title, R.string.models_compare, R.id.models_compare, R.drawable.ostt_compare, true, compare);
    }

    void title(LinearLayout parent, String title, int actionLabel, int actionId, int actionIcon,
               boolean enabled, Runnable onAction) {
        LinearLayout row = group(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(onAction != null && actionId == R.id.models_compare ? 16 : 8), 0, dp(12));
        TextView view = titleText(title);
        if (narrow) row.addView(view, MATCH_PARENT, WRAP_CONTENT);
        else row.addView(view, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        if (onAction != null) {
            row.addView(titleAction(actionLabel, actionId, actionIcon, enabled, onAction), WRAP_CONTENT, WRAP_CONTENT);
        }
        parent.addView(row, MATCH_PARENT, WRAP_CONTENT);
    }

    private TextView titleAction(int label, int id, int icon, boolean enabled, Runnable onAction) {
        int color = enabled ? ACCENT : MUTED;
        TextView action = text(context.getString(label), 16, color, true);
        action.setId(id);
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.setMinHeight(dp(48));
        startIcon(action, icon, 20, color);
        clickable(action, onAction);
        action.setEnabled(enabled);
        return action;
    }

    private TextView titleText(String title) {
        TextView view = text(title, 33, TEXT, true);
        view.setLetterSpacing(-0.035f);
        view.setMinHeight(dp(48));
        view.setGravity(Gravity.CENTER_VERTICAL);
        ViewCompat.setAccessibilityHeading(view, true);
        return view;
    }

    EditText packTitle(LinearLayout parent, String title, String query, Runnable toggle,
                       Consumer<String> queryChanged, boolean setupEnabled, Runnable setup) {
        LinearLayout row = group(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(12));
        EditText input = null;
        TextView heading = titleText(title);
        TextView setupAction = setup == null ? null : titleAction(R.string.spoken_languages_button,
                R.id.models_tinyasr_language_setup, R.drawable.ostt_globe, setupEnabled, setup);
        boolean stackSetup = setupAction != null && packTitleNeedsStack(parent, heading, setupAction);
        if (query == null) {
            row.addView(heading, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        } else {
            input = new EditText(context);
            input.setId(R.id.models_pack_query);
            input.setMinHeight(dp(48));
            input.setTextSize(17);
            input.setTextColor(context.getColor(TEXT));
            input.setHintTextColor(context.getColor(MUTED));
            input.setHint(R.string.models_pack_find);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT);
            input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            input.setText(query);
            input.setSelection(query.length());
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                    queryChanged.accept(value.toString());
                }
                @Override public void afterTextChanged(Editable value) {}
            });
            row.addView(input, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        }
        if (setupAction != null && !stackSetup) row.addView(setupAction, WRAP_CONTENT, WRAP_CONTENT);
        ImageButton action = new ImageButton(context);
        action.setId(R.id.models_pack_find_action);
        action.setImageResource(query == null ? R.drawable.ostt_find : R.drawable.ic_close);
        action.setImageTintList(ColorStateList.valueOf(context.getColor(ACCENT)));
        action.setContentDescription(context.getString(
                query == null ? R.string.models_pack_find : android.R.string.cancel));
        action.setPadding(dp(12), dp(12), dp(12), dp(12));
        clickable(action, toggle);
        row.addView(action, dp(48), dp(48));
        if (stackSetup) {
            LinearLayout header = group(LinearLayout.VERTICAL);
            row.setPadding(0, dp(8), 0, 0);
            header.setPadding(0, 0, 0, dp(12));
            header.addView(row, MATCH_PARENT, WRAP_CONTENT);
            header.addView(setupAction, WRAP_CONTENT, WRAP_CONTENT);
            parent.addView(header, MATCH_PARENT, WRAP_CONTENT);
        } else {
            parent.addView(row, MATCH_PARENT, WRAP_CONTENT);
        }
        return input;
    }

    private boolean packTitleNeedsStack(LinearLayout parent, TextView heading, TextView action) {
        if (narrow) return true;
        int unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        heading.measure(unspecified, unspecified);
        action.measure(unspecified, unspecified);
        int width = parent.getWidth();
        if (width == 0) {
            View container = (View) parent.getParent();
            width = dp(context.getResources().getConfiguration().screenWidthDp)
                    - container.getPaddingStart() - container.getPaddingEnd();
        }
        return heading.getMeasuredWidth() + action.getMeasuredWidth() + dp(48) > width;
    }

    void section(LinearLayout parent, int label, boolean checked) {
        TextView view = text(context.getString(label), 13, ACCENT, true);
        view.setAllCaps(true);
        view.setLetterSpacing(0.10f);
        view.setPadding(0, dp(24), 0, dp(6));
        if (checked) startIcon(view, R.drawable.ostt_circle, 17, ACCENT);
        ViewCompat.setAccessibilityHeading(view, true);
        parent.addView(view, MATCH_PARENT, WRAP_CONTENT);
    }

    void divider(LinearLayout parent) {
        View divider = new View(context);
        divider.setBackgroundColor(context.getColor(R.color.ostt_divider));
        parent.addView(divider, MATCH_PARENT, dp(1));
    }

    void note(LinearLayout parent, int icon, String message) {
        LinearLayout row = group(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(14), 0, dp(6));
        row.setGravity(Gravity.TOP);
        if (icon != 0) image(row, icon, 19, ACCENT, 11);
        TextView view = text(message, icon == 0 ? 16 : 15, MUTED, false);
        view.setLineSpacing(dp(4), 1f);
        row.addView(view, MATCH_PARENT, WRAP_CONTENT);
        parent.addView(row, MATCH_PARENT, WRAP_CONTENT);
    }

    View row(LinearLayout parent, int icon, String label, String subtitle, String meta,
             boolean active, Runnable action) {
        LinearLayout row = group(LinearLayout.HORIZONTAL);
        if (icon != 0) image(row, icon, 23, ACCENT, 16);
        LinearLayout copy = group(LinearLayout.VERTICAL);
        copy.addView(text(label, active ? 22 : 17, TEXT, true), MATCH_PARENT, WRAP_CONTENT);
        if (subtitle != null) {
            TextView sub = text(subtitle, 14, MUTED, false);
            sub.setPadding(0, dp(5), 0, 0);
            sub.setLineSpacing(dp(3), 1f);
            copy.addView(sub, MATCH_PARENT, WRAP_CONTENT);
        }
        row.addView(copy, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        if (meta != null) {
            TextView size = text(meta, 14, MUTED, false);
            size.setPadding(dp(narrow ? 0 : 8), dp(narrow ? 6 : 0), 0, 0);
            (narrow ? copy : row).addView(size, WRAP_CONTENT, WRAP_CONTENT);
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(18), dp(18));
        params.setMarginStart(dp(14));
        ImageView arrow = new ImageView(context);
        arrow.setImageResource(R.drawable.ostt_chevron);
        arrow.setImageTintList(ColorStateList.valueOf(context.getColor(MUTED)));
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, params);
        row.setMinimumHeight(dp(active ? 92 : subtitle == null ? 60 : 83));
        clickable(row, action);
        row.setPadding(0, dp(13), 0, dp(active ? 24 : 13));
        parent.addView(row, MATCH_PARENT, WRAP_CONTENT);
        return row;
    }

    Button action(LinearLayout parent, boolean primary, String label, int icon, Runnable action) {
        MaterialButton button = (MaterialButton) context.getLayoutInflater().inflate(
                primary ? R.layout.models_primary : R.layout.models_action, parent, false);
        button.setText(label);
        if (icon != 0) {
            button.setIconResource(icon);
            button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        }
        button.setOnClickListener(v -> action.run());
        parent.addView(button);
        return button;
    }

    private void cell(LinearLayout row, View value, float weight) {
        row.addView(value, new LinearLayout.LayoutParams(0, WRAP_CONTENT, weight));
    }

    private TextView columnTitle(ModelDescriptor model, int id, Runnable change) {
        String name = ModelPresentation.shortName(model);
        TextView view = text(name, 15, ACCENT, true);
        view.setId(id);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(52));
        view.setCompoundDrawablesRelative(null, null,
                icon(R.drawable.ostt_down, 16, ACCENT), null);
        view.setContentDescription(context.getString(R.string.models_change_column, name));
        clickable(view, change);
        return view;
    }

    private TextView value(String label, boolean yes, boolean no) {
        TextView value = text(label, 15, no ? MUTED : TEXT, false);
        value.setGravity(Gravity.CENTER);
        if (yes || no) {
            startIcon(value, yes ? R.drawable.ostt_check : R.drawable.models_minus,
                    16, yes ? ACCENT : MUTED);
            value.setCompoundDrawablePadding(dp(3));
        }
        return value;
    }

    private String languages(ModelDescriptor model) {
        return ModelGuidance.isEnglishOnly(model) ? context.getString(R.string.guidance_english)
                : Integer.toString(model.languages.size());
    }

    private String flag(ModelDescriptor.Capability flag) {
        return context.getString(flag == ModelDescriptor.Capability.SUPPORTED
                ? R.string.models_compare_yes : flag == ModelDescriptor.Capability.UNSUPPORTED
                ? R.string.models_compare_no : R.string.models_compare_unknown);
    }

    /** Each row is a single, self-contained announcement, including both model names. */
    private void feature(LinearLayout parent, int key, ModelDescriptor first, String left,
                         ModelDescriptor second, String right) {
        String label = context.getString(key);
        LinearLayout group = group(LinearLayout.VERTICAL);
        LinearLayout cells = group(LinearLayout.HORIZONTAL);
        group.setPadding(0, dp(10), 0, dp(10));
        group.setMinimumHeight(dp(53));
        TextView title = text(label, 15, MUTED, false);
        if (narrow && second != null) {
            title.setPadding(0, 0, 0, dp(6));
            group.addView(title, MATCH_PARENT, WRAP_CONTENT);
        } else {
            cell(cells, title, second == null ? 1f : 1.18f);
        }
        for (String item : new String[]{left, right}) {
            if (item == null) break;
            boolean yes = item.equals(context.getString(R.string.models_compare_yes));
            boolean no = item.equals(context.getString(R.string.models_compare_no));
            LinearLayout container = group(LinearLayout.HORIZONTAL);
            container.setGravity(second == null ? Gravity.END : Gravity.CENTER);
            container.setPadding(dp(3), 0, dp(3), 0);
            container.addView(value(item, yes, no), WRAP_CONTENT, WRAP_CONTENT);
            cell(cells, container, 1f);
        }
        group.addView(cells, MATCH_PARENT, WRAP_CONTENT);
        group.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        group.setContentDescription(second == null ? label + ", " + left
                : context.getString(R.string.models_compare_row, label,
                        ModelPresentation.shortName(first), left,
                        ModelPresentation.shortName(second), right));
        group.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        cells.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (key == R.string.models_compare_speed) group.setId(R.id.models_speed);
        parent.addView(group, MATCH_PARENT, WRAP_CONTENT);
        divider(parent);
    }

    void features(LinearLayout parent, ModelDescriptor first, ModelDescriptor second,
                  Consumer<Boolean> changeColumn) {
        if (second != null) {
            LinearLayout row = group(LinearLayout.HORIZONTAL);
            // Reserve the label column horizontally only. A plain View with
            // wrap_content height takes the full viewport when the table fits.
            if (!narrow) {
                row.addView(new android.widget.Space(context),
                        new LinearLayout.LayoutParams(0, 0, 1.18f));
            }
            cell(row, columnTitle(first, R.id.models_left, () -> changeColumn.accept(true)), 1f);
            cell(row, columnTitle(second, R.id.models_right, () -> changeColumn.accept(false)), 1f);
            row.setPadding(0, 0, 0, dp(6));
            parent.addView(row, MATCH_PARENT, WRAP_CONTENT);
        }
        divider(parent);
        feature(parent, R.string.models_compare_download, first,
                Formatter.formatShortFileSize(context, first.byteSize), second,
                second == null ? null : Formatter.formatShortFileSize(context, second.byteSize));
        feature(parent, R.string.models_compare_speed, first,
                context.getString(ModelGuidanceText.speed(first)), second,
                second == null ? null : context.getString(ModelGuidanceText.speed(second)));
        feature(parent, R.string.ostt_language, first,
                languages(first), second, second == null ? null : languages(second));
        feature(parent, R.string.models_compare_auto, first, flag(ModelGuidance.detection(first)),
                second, second == null ? null : flag(ModelGuidance.detection(second)));
        feature(parent, R.string.models_compare_lock, first, flag(ModelGuidance.languageLock(first)),
                second, second == null ? null : flag(ModelGuidance.languageLock(second)));
        feature(parent, R.string.models_translate, first, flag(ModelGuidance.translation(first)),
                second, second == null ? null : flag(ModelGuidance.translation(second)));
        feature(parent, R.string.models_compare_words, first,
                context.getString(ModelGuidanceText.dictionary(first)), second,
                second == null ? null : context.getString(ModelGuidanceText.dictionary(second)));
        feature(parent, R.string.models_compare_corrections, first,
                context.getString(R.string.models_compare_yes), second,
                second == null ? null : context.getString(R.string.models_compare_yes));
    }
}
