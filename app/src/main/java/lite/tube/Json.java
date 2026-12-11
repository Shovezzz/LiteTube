package lite.tube;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Короткие помощники для org.json (встроен в Android, отдельная библиотека не нужна). */
final class Json {
    private Json() {}

    static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return o;
    }

    static JSONObject put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return o;
    }

    /** Цепочка ключей; на любом отсутствующем шаге — пустой объект. */
    static JSONObject path(JSONObject o, String... keys) {
        JSONObject cur = o;
        for (String k : keys) {
            if (cur == null) return new JSONObject();
            cur = cur.optJSONObject(k);
        }
        return cur == null ? new JSONObject() : cur;
    }

    /** Первый объект с ключом key в глубину (DFS). */
    static JSONObject find(Object o, String key) {
        return find(o, key, 0);
    }

    private static JSONObject find(Object o, String key, int depth) {
        if (o == null || depth > 25) return null;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            JSONObject hit = j.optJSONObject(key);
            if (hit != null) return hit;
            java.util.Iterator<String> it = j.keys();
            while (it.hasNext()) {
                Object v = j.opt(it.next());
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    JSONObject r = find(v, key, depth + 1);
                    if (r != null) return r;
                }
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) {
                JSONObject r = find(a.opt(i), key, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** Все объекты с ключом key (без захода внутрь найденных), в порядке обхода. */
    static JSONArray findAll(Object o, String key) {
        JSONArray out = new JSONArray();
        findAll(o, key, out, 0);
        return out;
    }

    private static void findAll(Object o, String key, JSONArray out, int depth) {
        if (o == null || depth > 30) return;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            JSONObject hit = j.optJSONObject(key);
            if (hit != null) {
                out.put(hit);
                return;
            }
            java.util.Iterator<String> it = j.keys();
            while (it.hasNext()) {
                Object v = j.opt(it.next());
                if (v instanceof JSONObject || v instanceof JSONArray) findAll(v, key, out, depth + 1);
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) findAll(a.opt(i), key, out, depth + 1);
        }
    }

    /** Текст из любого формата YouTube: {content}, {simpleText}, {runs:[{text}]}. */
    static String text(JSONObject t) {
        if (t == null) return "";
        String s = t.optString("content", null);
        if (s != null) return s;
        s = t.optString("simpleText", null);
        if (s != null) return s;
        JSONArray runs = t.optJSONArray("runs");
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text"));
        }
        return sb.toString();
    }
}
