package dev.notune.transcribe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import androidx.appcompat.widget.AppCompatImageButton;

/** Single accessible button. The central glyph reuses the app's microphone artwork. */
public final class DictationWaveView extends AppCompatImageButton {
    private static final int[] HEIGHTS = {
        5, 9, 16, 10, 24, 41, 20, 13, 28, 49, 78, 58, 32, 49, 65, 41, 19, 29, 18, 8
    };
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Drawable microphone;
    private final float dp;

    public DictationWaveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        dp = getResources().getDisplayMetrics().density;
        ink.setColor(context.getColor(R.color.colorPrimary));
        microphone = context.getDrawable(R.drawable.ic_mic).mutate();
        microphone.setTint(context.getColor(R.color.colorOnPrimary));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float x = getWidth() / 2f, y = getHeight() / 2f;
        float unit = Math.min(dp, getWidth() / 315f);
        float radius = (isPressed() ? 51 : 54) * unit;
        ink.setStyle(Paint.Style.FILL);
        ink.setAlpha(255);
        canvas.drawCircle(x, y, radius, ink);
        ink.setStyle(Paint.Style.STROKE);
        ink.setAlpha(155);
        ink.setStrokeWidth(unit);
        canvas.drawCircle(x, y, radius + 6 * unit, ink);
        int half = Math.round(25 * unit);
        microphone.setBounds((int) x - half, (int) y - half, (int) x + half, (int) y + half);
        microphone.draw(canvas);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeWidth(3.2f * unit);
        float start = Math.max(2 * unit, x - 182 * unit);
        for (int j = 0; j < HEIGHTS.length; j++) {
            float px = start + j * (x - 70 * unit - start) / (HEIGHTS.length - 1);
            float h = HEIGHTS[j] * unit / 2;
            ink.setAlpha(Math.min(255, 60 + 24 * j));
            canvas.drawLine(px, y - h, px, y + h, ink);
            canvas.drawLine(2 * x - px, y - h, 2 * x - px, y + h, ink);
        }
    }
}
