package lite.tube;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import java.util.Collections;
import java.util.List;

/** Полоса прогресса с отметками сегментов SponsorBlock. */
public final class SegBar extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int accent;
    private long pos, buf, dur;
    private List<SponsorBlock.Segment> segs = Collections.emptyList();

    public SegBar(Context c, AttributeSet a) {
        super(c, a);
        accent = c.getColor(R.color.accent);
    }

    void setSegments(List<SponsorBlock.Segment> s) {
        segs = s;
        invalidate();
    }

    /** Начала глав (мс): на полосе — узкие разрывы, как на YouTube. */
    private long[] chapters = new long[0];

    void setChapters(long[] starts) {
        chapters = starts == null ? new long[0] : starts;
        invalidate();
    }

    void setProgress(long pos, long buf, long dur) {
        if (this.pos == pos && this.buf == buf && this.dur == dur) return;
        this.pos = pos;
        this.buf = buf;
        this.dur = dur;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float radius = getHeight() / 2f, half = radius * 0.36f;
        float top = radius - half, bottom = radius + half;
        float w = getWidth() - 2 * radius;
        if (w <= 0) return;
        c.save();
        c.translate(radius, 0);
        paint.setColor(0x50FFFFFF);
        c.drawRoundRect(0, top, w, bottom, half, half, paint);
        if (dur <= 0) {
            c.restore();
            return;
        }
        paint.setColor(0x77FFFFFF);
        c.drawRoundRect(0, top, x(buf, w), bottom, half, half, paint);
        paint.setColor(accent);
        c.drawRoundRect(0, top, x(pos, w), bottom, half, half, paint);
        for (SponsorBlock.Segment s : segs) {
            paint.setColor(s.color);
            float start = x(s.start, w);
            c.drawRect(start, top, Math.min(w, Math.max(x(s.end, w), start + 2)), bottom, paint);
        }
        if (chapters.length > 1) {
            paint.setColor(0xFF000000);
            for (long t : chapters) {
                if (t <= 0) continue;
                float cx = x(t, w);
                c.drawRect(cx - half * 0.55f, top, cx + half * 0.55f, bottom, paint);
            }
        }
        float px = x(pos, w);
        paint.setColor(0xFFFFFFFF);
        c.drawCircle(px, radius, radius * 0.9f, paint);
        c.restore();
    }

    private float x(long t, float w) {
        return Math.max(0, Math.min(w, (float) t / dur * w));
    }
}
