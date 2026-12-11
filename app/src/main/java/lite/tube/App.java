package lite.tube;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;

import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class App extends Application {
    public static App I;
    public static SharedPreferences prefs;
    public static final Handler ui = new Handler(Looper.getMainLooper());
    /** Сеть и парсинг: два фоновых потока на всё приложение. */
    public static final ExecutorService bg = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "bg");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    @SuppressWarnings("deprecation")
    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        prefs = PreferenceManager.getDefaultSharedPreferences(this);
        NewPipe.init(new NpDownloader(), new Localization(lang(), country()),
                new ContentCountry(country()));
    }

    public static String lang() {
        String l = Locale.getDefault().getLanguage();
        return l == null || l.isEmpty() ? "ru" : l;
    }

    public static String country() {
        String c = Locale.getDefault().getCountry();
        return c == null || c.length() != 2 ? "RU" : c.toUpperCase(Locale.ROOT);
    }

    // ---- настройки ----
    public static int maxHeight() {
        try {
            String v = prefs.getString("max_height", null);
            if (v != null) return Integer.parseInt(v);
        } catch (NumberFormatException ignored) {
        }
        return defaultHeight();
    }

    /** По умолчанию — не выше разрешения экрана: на 720p-панели 1080p только грузит ТВ. */
    public static int defaultHeight() {
        try {
            android.view.Display d = ((android.hardware.display.DisplayManager)
                    I.getSystemService(DISPLAY_SERVICE)).getDisplay(android.view.Display.DEFAULT_DISPLAY);
            android.view.Display.Mode m = d.getMode();
            int h = Math.min(m.getPhysicalWidth(), m.getPhysicalHeight());
            return h >= 1080 ? 1080 : h >= 720 ? 720 : 480;
        } catch (Exception e) {
            return 720;
        }
    }

    /**
     * Предпочитаемый кодек ({@link Streams#AVC} / VP9 / AV1): при равном разрешении берётся он.
     * Меняется в настройках и при выборе дорожки в меню качества плеера.
     */
    public static String codec() { return prefs.getString("codec", Streams.AVC); }

    static void setCodec(String key) { prefs.edit().putString("codec", key).apply(); }

    public static boolean hideShorts() { return prefs.getBoolean("hide_shorts", true); }

    public static boolean sendHistory() { return prefs.getBoolean("history", true); }
}
