package lite.tube;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** Вписывает видео в экран с сохранением пропорций (чёрные поля по краям). */
public final class AspectFrame extends FrameLayout {
    private float aspect;

    public AspectFrame(Context c, AttributeSet a) {
        super(c, a);
    }

    void setAspect(float a) {
        if (a > 0 && Math.abs(a - aspect) > 0.001f) {
            aspect = a;
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        if (aspect <= 0) return;
        int w = getMeasuredWidth(), h = getMeasuredHeight();
        if (w == 0 || h == 0) return;
        if (aspect > (float) w / h) h = Math.round(w / aspect);
        else w = Math.round(h * aspect);
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }
}
