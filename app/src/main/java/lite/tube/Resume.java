package lite.tube;

import org.json.JSONObject;

import java.util.Iterator;

/**
 * Где остановились в каждом видео (последние 200). Хранится в настройках, а в памяти —
 * разобранная копия: карточки спрашивают позицию при каждой отрисовке полоски просмотра.
 */
final class Resume {
    private static final int MAX = 200;
    private static JSONObject cache;

    private Resume() {}

    private static synchronized JSONObject load() {
        if (cache == null) {
            try {
                cache = new JSONObject(App.prefs.getString("resume", "{}"));
            } catch (Exception e) {
                cache = new JSONObject();
            }
        }
        return cache;
    }

    static synchronized long get(String id) {
        return load().optLong(id, 0);
    }

    static synchronized void put(String id, long posMs, long durMs) {
        JSONObject o = load();
        o.remove(id);
        if (durMs > 0 && posMs > 15000 && posMs < durMs - 20000) {
            Json.put(o, id, posMs);
            Iterator<String> it = o.keys();
            int extra = o.length() - MAX;
            while (extra-- > 0 && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        App.prefs.edit().putString("resume", o.toString()).apply();
    }

    /**
     * Доля просмотренного для полоски на карточке: своя позиция (точнее и свежее), иначе —
     * процент от YouTube. 0 — полоски нет.
     */
    static float progress(Yt.Item it) {
        if (it.type != Yt.VIDEO) return 0;
        long pos = get(it.id);
        int dur = Yt.seconds(it.dur);
        if (pos > 0 && dur > 0) return Math.min(1f, pos / 1000f / dur);
        return it.watched > 0 ? Math.min(100, it.watched) / 100f : 0;
    }
}
