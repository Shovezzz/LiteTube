package lite.tube;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.widget.ImageView;

/** ImageView 16:9 по ширине колонки; снизу — красная полоска «сколько просмотрено». */
public final class RatioImageView extends ImageView {
    // У всех обложек одна геометрия. Рисуем только уголки, без копий Bitmap и слоёв.
    private static final Paint PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Path CORNERS = new Path();
    private static int maskWidth, maskHeight;
    private final int normal, selected, accent;
    private float progress;

    public RatioImageView(Context c, AttributeSet a) {
        super(c, a);
        normal = c.getColor(R.color.screen);
        selected = c.getColor(R.color.focus);
        accent = c.getColor(R.color.accent);
    }

    /** 0…1; 0 — без полоски. */
    void setProgress(float p) {
        if (p == progress) return;
        progress = p;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(w, w * 9 / 16);
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth(), h = getHeight();
        if (progress > 0) {
            float bar = Math.max(3, h / 28f);
            PAINT.setColor(0x99000000);
            c.drawRect(0, h - bar, w, h, PAINT);
            PAINT.setColor(accent);
            c.drawRect(0, h - bar, w * progress, h, PAINT);
        }
        if (maskWidth != w || maskHeight != h) {
            maskWidth = w;
            maskHeight = h;
            float r = h / 14f;
            CORNERS.rewind();
            CORNERS.setFillType(Path.FillType.EVEN_ODD);
            CORNERS.addRect(0, 0, w, h, Path.Direction.CW);
            CORNERS.addRoundRect(0, 0, w, h, r, r, Path.Direction.CW);
        }
        PAINT.setColor(isActivated() || isPressed() ? selected : normal);
        c.drawPath(CORNERS, PAINT);
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }
}
