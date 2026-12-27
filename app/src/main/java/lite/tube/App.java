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

    /** Одна и та же отметка времени на карточке, в плеере и в меню глав. */
    static String duration(long ms) {
        long seconds = Math.max(0, ms / 1000);
        long minutes = seconds / 60;
        StringBuilder text = new StringBuilder(9);
        if (minutes >= 60) {
            text.append(minutes / 60).append(':');
            minutes %= 60;
            if (minutes < 10) text.append('0');
        }
        text.append(minutes).append(':');
        if (seconds % 60 < 10) text.append('0');
        return text.append(seconds % 60).toString();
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

    /** Субтитры: ключ дорожки из {@link Subs.Track#key()} («ru», «>ru»…), "" — выключены. */
    public static String subsLang() { return prefs.getString("subs_lang", ""); }

    static void setSubsLang(String key) { prefs.edit().putString("subs_lang", key).apply(); }

    /** Размер субтитров, sp. */
    public static int subsSize() {
        try {
            return Integer.parseInt(prefs.getString("subs_size", "24"));
        } catch (NumberFormatException e) {
            return 24;
        }
    }

    /** Когда плейлист кончился — играть похожее видео (как автовоспроизведение YouTube). */
    public static boolean autoplay() { return prefs.getBoolean("autoplay", false); }

    /** Переключать частоту экрана под частоту кадров видео (24/25/30/50/60 Гц). */
    public static boolean afr() { return prefs.getBoolean("afr", false); }

    /** Проверять обновления на GitHub (не чаще раза в 12 часов). */
    public static boolean checkUpdates() { return prefs.getBoolean("check_updates", true); }

    /** Запоминать скорость воспроизведения для следующих видео. */
    public static float speed() {
        return prefs.getBoolean("keep_speed", false) ? prefs.getFloat("speed", 1f) : 1f;
    }

    static void setSpeed(float s) { prefs.edit().putFloat("speed", s).apply(); }

    // ---- история поиска ----
    private static final int SEARCH_MAX = 20;

    /** Последние запросы, новые первыми. */
    static java.util.List<String> searchHistory() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(prefs.getString("search_history", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }

    static void addSearch(String q) {
        java.util.List<String> h = searchHistory();
        for (int i = h.size() - 1; i >= 0; i--) if (h.get(i).equalsIgnoreCase(q)) h.remove(i);
        h.add(0, q);
        while (h.size() > SEARCH_MAX) h.remove(h.size() - 1);
        prefs.edit().putString("search_history", new org.json.JSONArray(h).toString()).apply();
    }

    static void clearSearchHistory() { prefs.edit().remove("search_history").apply(); }
}
