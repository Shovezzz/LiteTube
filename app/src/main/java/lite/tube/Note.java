package lite.tube;

import android.app.Activity;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Короткое сообщение внизу экрана. Замена Toast: на части ТВ-прошивок системные
 * текстовые Toast не рисуются вовсе (их показывает SystemUI). Здесь — обычный
 * TextView поверх окна активности: один на окно, переиспользуется.
 */
final class Note {
    private Note() {}

    static void show(Context c, CharSequence text, boolean longer) {
        if (!(c instanceof Activity)) {
            Toast.makeText(c, text, longer ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            return;
        }
        Activity a = (Activity) c;
        if (a.isFinishing() || a.isDestroyed()) return;
        View root = a.findViewById(android.R.id.content);
        if (!(root instanceof FrameLayout)) {
            Toast.makeText(a, text, longer ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            return;
        }
        FrameLayout host = (FrameLayout) root;
        TextView v = host.findViewWithTag(Note.class);
        if (v == null) {
            float d = a.getResources().getDisplayMetrics().density;
            v = new TextView(a);
            v.setTag(Note.class);
            v.setBackgroundResource(R.drawable.toast_bg);
            v.setTextColor(0xFFFFFFFF);
            v.setTextSize(16);
            v.setMaxWidth((int) (640 * d));
            v.setPadding((int) (18 * d), (int) (10 * d), (int) (18 * d), (int) (10 * d));
            v.setFocusable(false);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            lp.bottomMargin = (int) (40 * d);
            host.addView(v, lp);
        }
        final TextView tv = v;
        tv.setText(text);
        tv.setVisibility(View.VISIBLE);
        tv.bringToFront();
        Runnable hide = (Runnable) tv.getTag(R.id.note_hide);
        if (hide == null) {
            hide = () -> tv.setVisibility(View.GONE);
            tv.setTag(R.id.note_hide, hide);
        }
        App.ui.removeCallbacks(hide);
        App.ui.postDelayed(hide, longer ? 3500 : 2000);
    }
}
