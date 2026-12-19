package dev.notune.transcribe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/** Static contour artwork. Paths live in design coordinates and are reused on every draw. */
public final class SpeechLandscapeView extends View {
    private static final int WIDTH = 412;
    private static final int HEIGHT = 182;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path[] lines = new Path[35];

    public SpeechLandscapeView(Context context) { this(context, null); }
    public SpeechLandscapeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        ink.setColor(context.getColor(R.color.colorPrimary));
        ink.setStrokeWidth(1f);
        ink.setStyle(Paint.Style.STROKE);
    }

    @Override protected void onMeasure(int width, int height) {
        int w = MeasureSpec.getSize(width);
        int h = Math.min(w * HEIGHT / WIDTH, Math.round(200 * getResources().getDisplayMetrics().density));
        setMeasuredDimension(w, resolveSize(h, height));
    }

    private static double peak(double offset, double width) {
        return Math.exp(-offset * offset / (width * width));
    }

    private Path contour(double t) {
        Path path = new Path();
        for (int x = 0; x <= WIDTH; x += 2) {
            double ridge = 59 * peak(x - 88 - 85 * t, 41) + 109 * peak(x - 237 + 116 * t, 50)
                    + 62 * peak(x - 324 - 53 * t, 41) + 17 * peak(x - 420, 74);
            float y = (float) (132 + t * 34 - ridge * (1 - .82 * t)
                    + Math.cos(x / 27.0 + 4 * t) * 10 + Math.sin(x / 12.0 - t * 5) * 3);
            if (x == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        return path;
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.scale(getWidth() / (float) WIDTH, getHeight() / (float) HEIGHT);
        for (int i = 0; i < lines.length; i++) {
            double t = i / (double) (lines.length - 1);
            if (lines[i] == null) lines[i] = contour(t);
            ink.setAlpha((int) (255 * (1 - .69 * t)));
            canvas.drawPath(lines[i], ink);
        }
        canvas.restore();
    }
}
