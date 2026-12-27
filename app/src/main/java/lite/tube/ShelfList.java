package lite.tube;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewParent;
import android.widget.AdapterView;
import android.widget.ListView;

import java.lang.reflect.Method;

/**
 * Список рядов на главной: одно нажатие ▲/▼ — сразу соседний ряд, а фокус не прыгает.
 * <p>
 * Обычный ListView за одно нажатие прокручивает не больше трети своей высоты, а ряд с
 * карточками выше — поэтому на ряд, видный не целиком, фокус переходил только со второго
 * нажатия. Здесь лимит — вся высота.
 * <p>
 * ListView переводит фокус только на ряд, который хоть краешком на экране, и докручивает лишь
 * до самой карточки — заголовок ряда оставался за краем, а ряд над ним не был виден вовсе, и
 * следующее ▲ уходило на докрутку. Поэтому после каждого перехода ряд с фокусом показывается
 * целиком (с заголовком), а сверху остаётся полоска предыдущего ряда.
 * <p>
 * При каждой раскладке (догрузились карточки в ряд, загрузилась обложка) ListView отдаёт фокус
 * первой видимой карточке «выбранного» ряда — курсор прыгал назад. Поэтому выбранный ряд всегда
 * тот, где фокус, а после раскладки фокус возвращается на ту же карточку.
 */
public final class ShelfList extends ListView {
    private final int peek;
    private static Method setSel, setNextSel;
    private static boolean reflectTried;

    public ShelfList(Context c, AttributeSet a) {
        super(c, a);
        peek = Math.round(32 * c.getResources().getDisplayMetrics().density);
    }

    @Override
    public int getMaxScrollAmount() {
        return Math.max(super.getMaxScrollAmount(), getHeight() - getPaddingTop() - getPaddingBottom());
    }

    @Override
    public void requestChildFocus(View child, View focused) {
        super.requestChildFocus(child, focused);
        // во время раскладки номера рядов ещё не пересчитаны — выбор сверим после неё
        if (!inLayout) syncSelection();
        // после того, как ListView сам докрутит до карточки
        removeCallbacks(reveal);
        post(reveal);
    }

    private boolean inLayout;

    /**
     * Перед раскладкой ListView «забирает фокус себе» (requestFocus), а раз сам он не
     * фокусируемый, фокус уходил первой карточке первого ряда — и тот ряд прокручивался в начало.
     * Во время раскладки фокус остаётся, где был.
     */
    @Override
    public boolean requestFocus(int direction, android.graphics.Rect previouslyFocusedRect) {
        if (inLayout && findFocus() != null) return true;
        return super.requestFocus(direction, previouslyFocusedRect);
    }

    @Override
    protected void layoutChildren() {
        View f = findFocus();
        View row = f != null ? getFocusedChild() : null;
        int rowPos = row != null ? getPositionForView(row) : INVALID_POSITION;
        inLayout = true;
        try {
            super.layoutChildren();
        } finally {
            inLayout = false;
        }
        View now = findFocus();
        if (now != null && directChild(now) == null) { // ряд с фокусом ушёл из списка
            View r = directChild(f);
            if (r == null) requestFocus();
        } else if (rowPos != INVALID_POSITION && now != f) {
            View r = directChild(f);
            if (r != null && getPositionForView(r) == rowPos) f.requestFocus();
        }
        syncSelection();
    }

    /** Выбранный ряд ListView — тот, где фокус. */
    private void syncSelection() {
        View row = getFocusedChild();
        int pos = row != null ? getPositionForView(row) : INVALID_POSITION;
        if (pos != INVALID_POSITION && pos != getSelectedItemPosition()) select(pos);
    }

    /** Ряд (прямой потомок списка), в котором лежит view; null — уже не в списке. */
    private View directChild(View v) {
        if (v == null) return null;
        View cur = v;
        for (ViewParent p = v.getParent(); p != null; p = p.getParent()) {
            if (p == this) return cur;
            if (!(p instanceof View)) return null;
            cur = (View) p;
        }
        return null;
    }

    /**
     * Сделать ряд pos выбранным, ничего не прокручивая и не перекладывая. Публичного способа нет
     * (setSelection раскладывает список заново и теряет фокус), поэтому — как это делает сам
     * ListView при переходе стрелками. Не вышло — остаётся страховка в layoutChildren.
     */
    private void select(int pos) {
        if (!reflectTried) {
            reflectTried = true;
            try {
                setSel = AdapterView.class.getDeclaredMethod("setSelectedPositionInt", int.class);
                setNextSel = AdapterView.class.getDeclaredMethod("setNextSelectedPositionInt", int.class);
                setSel.setAccessible(true);
                setNextSel.setAccessible(true);
            } catch (Throwable t) {
                setSel = setNextSel = null;
            }
        }
        if (setSel == null) return;
        try {
            setSel.invoke(this, pos);
            setNextSel.invoke(this, pos);
        } catch (Throwable ignored) {
        }
    }

    private final Runnable reveal = this::reveal;

    private void reveal() {
        View row = getFocusedChild();
        if (row == null) return;
        int pos = getPositionForView(row);
        int top = getPaddingTop() + (pos > 0 ? peek : 0);
        int bottom = getHeight() - getPaddingBottom();
        int dy = 0;
        if (row.getTop() < top) dy = row.getTop() - top;
        else if (row.getBottom() > bottom) dy = Math.min(row.getBottom() - bottom, row.getTop() - top);
        if (dy != 0) scrollListBy(dy);
    }
}
