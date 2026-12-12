package lite.tube;

import org.json.JSONArray;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * Подсказки поиска YouTube — тот же сервис, что у строки поиска на сайте. Ответ — короткий
 * JSONP window.google.ac.h(["запрос", [["подсказка 1", 0, …], …]]); любая ошибка
 * означает просто «подсказок нет».
 */
final class Suggest {
    /**
     * Свой поток с очередью в один запрос: подсказки не занимают общие потоки приложения,
     * а устаревший запрос в очереди вытесняется новым.
     */
    static final java.util.concurrent.ThreadPoolExecutor EXEC =
            new java.util.concurrent.ThreadPoolExecutor(1, 1, 20, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(1), r -> new Thread(r, "suggest"),
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    static {
        EXEC.allowCoreThreadTimeOut(true);
    }

    private Suggest() {}

    static List<String> get(String q) {
        List<String> out = new ArrayList<>();
        try {
            String url = "https://suggestqueries-clients6.youtube.com/complete/search?client=youtube&oe=utf-8"
                    + "&ds=yt&hl=" + App.lang() + "&gl=" + App.country()
                    + "&q=" + URLEncoder.encode(q, "UTF-8");
            Net.Resp r = Net.quick(url, 4000);
            if (!r.ok()) return out;
            String b = r.body;
            int a = b.indexOf('['), z = b.lastIndexOf(']');
            if (a < 0 || z <= a) return out;
            JSONArray root = new JSONArray(b.substring(a, z + 1));
            JSONArray list = root.optJSONArray(1);
            if (list == null) return out;
            for (int i = 0; i < list.length() && out.size() < 12; i++) {
                Object o = list.opt(i);
                String s = o instanceof JSONArray ? ((JSONArray) o).optString(0) : String.valueOf(o);
                if (s != null && !s.trim().isEmpty()) out.add(s.trim());
            }
        } catch (Exception ignored) {
            // нет сети или формат сменился — без подсказок
        }
        return out;
    }
}
