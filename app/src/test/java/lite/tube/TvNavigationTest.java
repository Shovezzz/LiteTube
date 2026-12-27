package lite.tube;

import android.content.Intent;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridView;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Навигация на ТВ без аккаунта, сети и настоящего плеера. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 35}, qualifiers = "w960dp-h540dp-land-television-213dpi")
public class TvNavigationTest {
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private ShadowLooper main;

    @Before public void start() {
        main = shadowOf(Looper.getMainLooper());
        App.prefs.edit().clear().putBoolean("check_updates", false).commit();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        frame();
    }

    @After public void stop() {
        MainActivity.pendingRelated = null;
        if (controller != null) controller.pause().stop().destroy();
    }

    private void frame() {
        main.idleFor(64, TimeUnit.MILLISECONDS);
    }

    private void key(int code) {
        activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
    }

    private String text(int id) {
        return activity.<TextView>findViewById(id).getText().toString();
    }

    /** Тем же путём, что и при открытии списка похожих видео из плеера. */
    private void feed(int rows, int columns) throws InterruptedException {
        ArrayList<Yt.Item> list = new ArrayList<>();
        for (int i = 0; i < rows * columns; i++) {
            Yt.Item it = new Yt.Item();
            it.kids = true; // не запрашивать поток заранее
            it.type = Yt.VIDEO;
            it.id = "test" + i;
            it.title = "Видео " + i;
            it.dur = "40:05";
            if (rows > 1) it.section = "Ряд " + i / columns;
            list.add(it);
        }
        MainActivity.pendingRelated = list;
        activity.onNewIntent(new Intent().putExtra(MainActivity.EXTRA_RELATED, "тест"));
        View details = activity.findViewById(R.id.details);
        for (int i = 0; i < 100 && !details.isShown(); i++) {
            Thread.sleep(5);
            frame();
        }
        frame();
        assertTrue(details.isShown());
        assertEquals("Видео 0", text(R.id.details_title));
    }

    @Test public void guestSearchAndBack() {
        assertTrue(activity.findViewById(R.id.action).hasFocus());
        activity.findViewById(R.id.action).performClick();
        frame();
        assertTrue(activity.findViewById(R.id.search).hasFocus());
        assertFalse(activity.findViewById(R.id.status_box).isShown());
        activity.onBackPressed();
        assertTrue(activity.findViewById(R.id.m_search).hasFocus());
        assertFalse(activity.isFinishing());
    }

    @Test public void loginSectionHasAnExitToTheSelectedTab() {
        View subs = activity.findViewById(R.id.m_subs);
        subs.performClick();
        frame();
        assertTrue(activity.findViewById(R.id.login).hasFocus());
        assertFalse(activity.findViewById(R.id.action).isShown());
        activity.onBackPressed();
        assertTrue(subs.hasFocus());
        key(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertTrue(activity.findViewById(R.id.login).hasFocus());
    }

    @Test public void searchHistoryCanBeClearedWithTheRemote() {
        App.addSearch("первый запрос");
        App.addSearch("второй запрос");
        activity.findViewById(R.id.action).performClick();
        frame();
        ViewGroup chips = activity.findViewById(R.id.chips);
        key(KeyEvent.KEYCODE_DPAD_DOWN);
        assertTrue(chips.getChildAt(0).hasFocus());
        chips.getChildAt(chips.getChildCount() - 1).performClick();
        frame();
        assertTrue(App.searchHistory().isEmpty());
        assertTrue(activity.findViewById(R.id.search).hasFocus());
    }

    @Test public void gridShowsResumeForSelectedVideoOnly() throws Exception {
        Resume.put("test1", 65_000L, 2_405_000L);
        feed(1, 16);
        GridView grid = activity.findViewById(R.id.grid);
        assertTrue(grid.hasFocus());
        grid.setSelection(1);
        frame();
        assertTrue(grid.getSelectedView().isActivated());
        assertEquals("Видео 1", text(R.id.details_title));
        assertEquals("Продолжить с 1:05", text(R.id.details_meta));
        grid.setSelection(2);
        frame();
        assertFalse(activity.findViewById(R.id.details_meta).isShown());
    }

    @Test public void fastScrollingReusesCardsAndRestoresSelection() throws Exception {
        feed(6, 40);
        ViewGroup row = activity.findViewById(R.id.shelf_row);
        assertTrue(row.hasFocus());
        assertTrue(row.getChildCount() <= 12);
        for (int i = 0; i < 35; i++) key(KeyEvent.KEYCODE_DPAD_RIGHT);
        frame();
        assertEquals("Видео 35", text(R.id.details_title));
        assertTrue(row.getChildCount() <= 12);
        feed(1, 8);
        activity.onBackPressed();
        frame();
        assertEquals("Видео 35", text(R.id.details_title));
        assertTrue(activity.findViewById(R.id.shelves).hasFocus());
        for (int i = 0; i < 35; i++) key(KeyEvent.KEYCODE_DPAD_LEFT);
        frame();
        assertEquals("Видео 0", text(R.id.details_title));
        key(KeyEvent.KEYCODE_DPAD_LEFT);
        assertTrue(activity.findViewById(R.id.m_home).hasFocus());
    }

    @Test public void videoTimeHasNoLeadingZeroMinutesUntilAnHour() {
        assertEquals("0:00", App.duration(-1_000));
        assertEquals("0:09", App.duration(9_999));
        assertEquals("59:59", App.duration(3_599_999));
        assertEquals("1:00:00", App.duration(3_600_000));
        assertEquals("120:04:05", App.duration(432_245_000));
    }

    @Test public void aShortRowStopsAtItsLastItem() throws Exception {
        feed(3, 2);
        for (int i = 0; i < 10; i++) key(KeyEvent.KEYCODE_DPAD_RIGHT);
        frame();
        assertEquals("Видео 1", text(R.id.details_title));
        ViewGroup row = activity.findViewById(R.id.shelf_row);
        assertEquals(2, row.getChildCount());
        assertTrue(row.getChildAt(1).isActivated());
        assertFalse(row.getChildAt(0).isActivated());
    }

    @Test public void longChapterLeavesBothTimeLabelsVisible() {
        View player = LayoutInflater.from(activity).inflate(R.layout.activity_player, null);
        player.findViewById(R.id.osd).setVisibility(View.VISIBLE);
        TextView time = player.findViewById(R.id.time);
        TextView chapter = player.findViewById(R.id.chapter);
        TextView remaining = player.findViewById(R.id.remaining);
        time.setText("1:32:18 / 12:05:15");
        chapter.setText("Очень длинное название главы о путешествиях по Солнечной системе и за её пределы");
        remaining.setText("−10:32:57   ·   до 23:56");
        player.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
        player.layout(0, 0, 1280, 720);
        assertTrue(time.getRight() <= chapter.getLeft());
        assertTrue(chapter.getWidth() > 0);
        assertTrue(chapter.getRight() <= remaining.getLeft());
        assertTrue(remaining.getRight() <= ((View) remaining.getParent()).getWidth());
    }
}
