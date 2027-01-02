package dev.notune.transcribe;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** One button with a label that can wrap independently from its supporting text. */
public final class HomeAction extends LinearLayout {
    private final TextView label;
    private final TextView detail;

    public HomeAction(Context context, AttributeSet attributes) {
        super(context, attributes);
        setGravity(Gravity.CENTER_VERTICAL);
        TypedArray a = context.obtainStyledAttributes(attributes, R.styleable.HomeAction);
        try {
            addView(icon(a.getResourceId(R.styleable.HomeAction_homeIcon, 0), R.color.colorPrimary),
                    dp(24), dp(24));
            LinearLayout words = new LinearLayout(context);
            words.setOrientation(VERTICAL);
            words.setPaddingRelative(dp(15), 0, dp(10), 0);
            label = new TextView(context);
            label.setTextSize(17);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setTextColor(context.getColor(R.color.colorOnSurface));
            label.setText(a.getText(R.styleable.HomeAction_homeLabel));
            words.addView(label);
            detail = new TextView(context);
            detail.setTextColor(context.getColor(R.color.colorOnSurfaceVariant));
            detail.setTextSize(14);
            detail.setPadding(0, dp(3), 0, 0);
            setDetail(a.getText(R.styleable.HomeAction_homeDetail));
            words.addView(detail);
            addView(words, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            addView(icon(R.drawable.ostt_chevron, R.color.colorOnSurfaceVariant), dp(18), dp(18));
        } finally {
            a.recycle();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private ImageView icon(int resource, int color) {
        ImageView view = new ImageView(getContext());
        view.setImageResource(resource);
        view.setColorFilter(getContext().getColor(color));
        view.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    void setLabel(CharSequence text) { label.setText(text); }

    void setDetail(CharSequence text) {
        detail.setText(text);
        detail.setVisibility(text == null || text.length() == 0 ? GONE : VISIBLE);
    }

    @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
}
