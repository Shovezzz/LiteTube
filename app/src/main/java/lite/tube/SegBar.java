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
    private final Paint paint = new Paint();
    private long pos, buf, dur;
    private List<SponsorBlock.Segment> segs = Collections.emptyList();

    public SegBar(Context c, AttributeSet a) {
        super(c, a);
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
        this.pos = pos;
        this.buf = buf;
        this.dur = dur;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        paint.setColor(0x44FFFFFF);
        c.drawRect(0, 0, w, h, paint);
        if (dur <= 0) return;
        paint.setColor(0x77FFFFFF);
        c.drawRect(0, 0, x(buf, w), h, paint);
        paint.setColor(0xFFE53935);
        c.drawRect(0, 0, x(pos, w), h, paint);
        for (SponsorBlock.Segment s : segs) {
            paint.setColor(s.color);
            c.drawRect(x(s.start, w), 0, Math.max(x(s.end, w), x(s.start, w) + 2), h, paint);
        }
        if (chapters.length > 1) {
            paint.setColor(0xFF000000);
            for (long t : chapters) {
                if (t <= 0) continue;
                float cx = x(t, w);
                c.drawRect(cx - 1.5f, 0, cx + 1.5f, h, paint);
            }
        }
        paint.setColor(0xFFFFFFFF);
        float px = x(pos, w);
        c.drawRect(px - 2, -h, px + 2, h * 2, paint);
    }

    private float x(long t, int w) {
        return Math.max(0, Math.min(w, (float) t / dur * w));
    }
}
