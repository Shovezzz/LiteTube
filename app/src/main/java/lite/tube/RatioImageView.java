package lite.tube;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.widget.ImageView;

/** ImageView 16:9 по ширине колонки; снизу — красная полоска «сколько просмотрено». */
public final class RatioImageView extends ImageView {
    private static final Paint TRACK = new Paint(), DONE = new Paint();

    static {
        TRACK.setColor(0x99000000);
        DONE.setColor(0xFFE53935);
    }

    private float progress;

    public RatioImageView(Context c, AttributeSet a) {
        super(c, a);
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
        if (progress <= 0) return;
        int w = getWidth(), h = getHeight();
        float bar = Math.max(3, h / 40f);
        c.drawRect(0, h - bar, w, h, TRACK);
        c.drawRect(0, h - bar, w * progress, h, DONE);
    }
}
