package dev.notune.transcribe;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.PixelFormat;
import android.graphics.ColorFilter;
import android.view.View;

import com.google.android.material.bottomnavigation.BottomNavigationView;

import java.util.function.Consumer;

/** MainActivity is the single-task root. Only one secondary tab is kept on the stack. */
final class OsttNavigation {
    static final String SETTINGS = "dev.notune.transcribe.OPEN_SETTINGS";

    private OsttNavigation() {}

    static void style(BottomNavigationView bar) {
        bar.setItemActiveIndicatorEnabled(false);
        bar.setForeground(new SelectionMark(bar));
    }

    static void bind(Activity activity, int current) {
        bind(activity, current, Runnable::run);
    }

    static void bind(Activity activity, int current, Consumer<Runnable> gate) {
        BottomNavigationView bar = activity.findViewById(R.id.main_navigation);
        style(bar);
        bar.setSelectedItemId(current);
        bar.setOnItemSelectedListener(item -> {
            int destination = item.getItemId();
            if (destination == current) return true;
            gate.accept(() -> open(activity, destination));
            return false;
        });
    }

    static void open(Activity activity, int destination) {
        Intent intent;
        if (destination == R.id.navigation_models) {
            intent = new Intent(activity, ModelsActivity.class);
        } else if (destination == R.id.navigation_dictionary) {
            intent = new Intent(activity, CustomTermsActivity.class);
        } else {
            intent = new Intent(activity, MainActivity.class);
            if (destination == R.id.navigation_settings) intent.setAction(SETTINGS);
        }
        activity.startActivity(intent);
        if (!(activity instanceof MainActivity)) activity.finish();
    }

    /** Draw a thin line over the selected tab without changing the Material hit target. */
    private static final class SelectionMark extends Drawable {
        private final BottomNavigationView bar;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float dp;
        SelectionMark(BottomNavigationView bar) {
            this.bar = bar;
            dp = bar.getResources().getDisplayMetrics().density;
        }
        @Override public void draw(Canvas canvas) {
            paint.setColor(bar.getContext().getColor(R.color.ostt_divider));
            canvas.drawRect(0, 0, bar.getWidth(), dp, paint);
            View item = bar.findViewById(bar.getSelectedItemId());
            if (item == null) return;
            float x = item.getWidth() / 2f;
            for (View node = item; node != bar && node.getParent() instanceof View;
                    node = (View) node.getParent()) x += node.getLeft();
            paint.setColor(bar.getContext().getColor(R.color.colorPrimary));
            canvas.drawRoundRect(x - 17 * dp, 0, x + 17 * dp, 3 * dp, dp, dp, paint);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
