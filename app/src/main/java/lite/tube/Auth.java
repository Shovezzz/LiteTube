package lite.tube;

import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Вход как у официального приложения YouTube для ТВ: устройство получает короткий код,
 * пользователь вводит его на yt.be/activate с телефона. Пароль на ТВ не вводится и
 * приложением не видится — хранится только refresh-токен.
 */
final class Auth {
    private static final String TV_URL = "https://www.youtube.com/tv";
    private static final String CODE_URL = "https://www.youtube.com/o/oauth2/device/code";
    private static final String TOKEN_URL = "https://www.youtube.com/o/oauth2/token";
    private static final String SCOPE =
            "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content";

    // Запасные значения: публичный client_id веб-приложения YouTube TV. Обычно они
    // берутся на лету из base.js страницы youtube.com/tv (см. bootstrap()).
    private static final String FB_ID =
            "861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com";
    private static final String FB_SECRET = "SboVhoG9s0rNafixCSGGKXAT";
    static final String FB_VERSION = "7.20261202.16.00";

    static final class Expired extends Exception {}

    static final class DeviceCode {
        String device, user, url;
        int interval;
        long expiresAt;
    }

    private Auth() {}

    private static SharedPreferences sp() {
        return App.I.getSharedPreferences("auth", 0);
    }

    static boolean loggedIn() {
        return sp().getString("rt", null) != null;
    }

    static String clientVersion() {
        return sp().getString("ver", FB_VERSION);
    }

    static Map<String, String> tvHeaders() {
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", Net.UA_TV);
        h.put("Origin", "https://www.youtube.com");
        h.put("Referer", TV_URL);
        return h;
    }

    /** Свежие client_id/secret и версия ТВ-клиента со страницы youtube.com/tv. */
    static synchronized void bootstrap() {
        try {
            Map<String, String> h = tvHeaders();
            h.put("Accept-Language", "en-US");
            String html = Net.get(TV_URL, h).body;
            SharedPreferences.Editor e = sp().edit();
            Matcher m = Pattern.compile("\"INNERTUBE_CLIENT_VERSION\":\"([^\"]+)\"").matcher(html);
            if (m.find()) e.putString("ver", m.group(1));
            m = Pattern.compile("<script[^>]*\\bid=\"base-js\"[^>]*>").matcher(html);
            if (m.find()) {
                Matcher src = Pattern.compile("src=\"([^\"]+)\"").matcher(m.group());
                if (src.find()) {
                    String u = src.group(1);
                    if (u.startsWith("/")) u = "https://www.youtube.com" + u;
                    String js = Net.get(u, h).body.replace("\n", "");
                    Matcher c = Pattern.compile("clientId:\"([^\"]+)\",[^\"]*?:\"([^\"]+)\"")
                            .matcher(js);
                    if (c.find()) {
                        e.putString("cid", c.group(1));
                        e.putString("cs", c.group(2));
                    }
                }
            }
            e.apply();
        } catch (Exception ignored) {
            // остаёмся на запасных значениях
        }
    }

    private static String deviceId() {
        SharedPreferences s = sp();
        String id = s.getString("device_id", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            s.edit().putString("device_id", id).apply();
        }
        return id;
    }

    static DeviceCode requestCode() throws Exception {
        SharedPreferences s = sp();
        String cid = s.getString("cid", FB_ID);
        JSONObject body = Json.obj("client_id", cid, "scope", SCOPE,
                "device_id", deviceId(), "device_model", "ytlr::");
        Net.Resp r = Net.postJson(CODE_URL, body.toString(), tvHeaders());
        if (!r.ok()) throw new IOException("device/code: HTTP " + r.code);
        JSONObject j = new JSONObject(r.body);
        DeviceCode d = new DeviceCode();
        d.device = j.getString("device_code");
        d.user = j.getString("user_code");
        d.url = j.optString("verification_url", "https://www.google.com/device");
        d.interval = Math.max(3, j.optInt("interval", 5));
        d.expiresAt = System.currentTimeMillis() + j.optInt("expires_in", 1800) * 1000L;
        // этими же client_id/secret потом обновляется токен
        // (в pend_*: пока вход не завершён, текущий аккаунт остаётся как был)
        s.edit().putString("pend_cid", cid).putString("pend_cs", s.getString("cs", FB_SECRET))
                .apply();
        return d;
    }

    /** true — вход выполнен; false — пользователь ещё не ввёл код. */
    static boolean poll(DeviceCode d) throws Exception {
        SharedPreferences s = sp();
        JSONObject body = Json.obj("client_id", s.getString("pend_cid", FB_ID),
                "client_secret", s.getString("pend_cs", FB_SECRET),
                "code", d.device, "grant_type", "http://oauth.net/grant_type/device/1.0");
        Net.Resp r = Net.postJson(TOKEN_URL, body.toString(), tvHeaders());
        JSONObject j = r.body.isEmpty() ? new JSONObject() : new JSONObject(r.body);
        if (j.has("access_token") && j.has("refresh_token")) {
            added(j);
            return true;
        }
        String err = j.optString("error", "");
        switch (err) {
            case "authorization_pending":
                return false;
            case "slow_down":
                d.interval += 2;
                return false;
            case "expired_token":
                throw new Expired();
            case "":
                if (r.ok()) return false;
                throw new IOException("token: HTTP " + r.code);
            default:
                throw new IOException(err);
        }
    }

    private static void save(JSONObject j) {
        SharedPreferences.Editor e = sp().edit();
        String rt = j.optString("refresh_token", null);
        if (rt != null) e.putString("rt", rt);
        e.putString("at", j.optString("access_token"));
        e.putLong("exp", System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 120) * 1000L);
        e.apply();
    }

    /** Действующий access-токен (обновляется при необходимости) или null без входа. */
    static synchronized String token() throws Exception {
        SharedPreferences s = sp();
        String rt = s.getString("rt", null);
        if (rt == null) return null;
        String at = s.getString("at", null);
        if (at != null && System.currentTimeMillis() < s.getLong("exp", 0)) return at;
        JSONObject body = Json.obj("client_id", s.getString("login_cid", FB_ID),
                "client_secret", s.getString("login_cs", FB_SECRET),
                "refresh_token", rt, "grant_type", "refresh_token");
        Net.Resp r = Net.postJson(TOKEN_URL, body.toString(), tvHeaders());
        JSONObject j = r.body.isEmpty() ? new JSONObject() : new JSONObject(r.body);
        if (j.has("access_token")) {
            save(j);
            return j.getString("access_token");
        }
        if ("invalid_grant".equals(j.optString("error"))) {
            logout(); // доступ отозван в аккаунте Google
            return null;
        }
        throw new IOException("Не удалось обновить токен: HTTP " + r.code);
    }

    static synchronized void invalidate() {
        sp().edit().remove("exp").apply();
    }

    // ---------------- несколько аккаунтов ----------------
    // Текущий аккаунт — в обычных ключах (rt, at, exp, login_cid, login_cs, page_id, page_name,
    // label), остальные — снимками этих же ключей в JSON-массиве «accounts».

    private static final String[] KEYS = {"rt", "at", "login_cid", "login_cs", "page_id",
            "page_name", "label"};

    /** Сохранённый (не текущий) аккаунт для меню «Аккаунт». */
    static final class Saved {
        String label, channel;
    }

    private static JSONObject snapshot() {
        SharedPreferences s = sp();
        JSONObject o = new JSONObject();
        for (String k : KEYS) {
            String v = s.getString(k, null);
            if (v != null) Json.put(o, k, v);
        }
        Json.put(o, "exp", s.getLong("exp", 0));
        return o;
    }

    private static void load(SharedPreferences.Editor e, JSONObject o) {
        for (String k : KEYS) {
            if (o != null && o.has(k)) e.putString(k, o.optString(k));
            else e.remove(k);
        }
        e.putLong("exp", o != null ? o.optLong("exp", 0) : 0);
    }

    private static org.json.JSONArray others() {
        try {
            return new org.json.JSONArray(sp().getString("accounts", "[]"));
        } catch (Exception e) {
            return new org.json.JSONArray();
        }
    }

    /** Номер «поколения» аккаунта: меняется при входе, выходе и переключении. */
    static int epoch() {
        return sp().getInt("epoch", 0);
    }

    private static void bump(SharedPreferences.Editor e) {
        e.putInt("epoch", epoch() + 1);
    }

    /** Вход завершён: прежний аккаунт (если был) уходит в сохранённые, новый — текущий. */
    private static synchronized void added(JSONObject j) {
        SharedPreferences s = sp();
        SharedPreferences.Editor e = s.edit();
        String newRt = j.optString("refresh_token");
        if (s.getString("rt", null) != null && !newRt.equals(s.getString("rt", null))) {
            org.json.JSONArray a = others();
            a.put(snapshot());
            e.putString("accounts", a.toString());
        }
        load(e, null);
        e.putString("login_cid", s.getString("pend_cid", FB_ID))
                .putString("login_cs", s.getString("pend_cs", FB_SECRET));
        bump(e);
        e.apply();
        save(j);
    }

    /** Сохранённые аккаунты (кроме текущего), по порядку для {@link #switchTo}. */
    static java.util.List<Saved> saved() {
        java.util.List<Saved> out = new java.util.ArrayList<>();
        org.json.JSONArray a = others();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            Saved sv = new Saved();
            sv.label = o == null ? "" : o.optString("label", "");
            sv.channel = o == null ? "" : o.optString("page_name", "");
            out.add(sv);
        }
        return out;
    }

    /** Сделать текущим сохранённый аккаунт i; нынешний уходит в сохранённые. */
    static synchronized void switchTo(int i) {
        org.json.JSONArray a = others(), rest = new org.json.JSONArray();
        JSONObject target = a.optJSONObject(i);
        if (target == null) return;
        for (int k = 0; k < a.length(); k++) if (k != i) rest.put(a.opt(k));
        if (loggedIn()) rest.put(snapshot());
        SharedPreferences.Editor e = sp().edit();
        load(e, target);
        e.putString("accounts", rest.toString());
        bump(e);
        e.apply();
    }

    /** Выйти из текущего аккаунта; если есть сохранённые — текущим становится первый из них. */
    static synchronized void logout() {
        org.json.JSONArray a = others(), rest = new org.json.JSONArray();
        for (int k = 1; k < a.length(); k++) rest.put(a.opt(k));
        SharedPreferences.Editor e = sp().edit();
        load(e, a.optJSONObject(0));
        e.putString("accounts", rest.toString());
        bump(e);
        e.apply();
    }

    /** Почта текущего аккаунта (для меню), null — ещё не знаем. */
    static String label() {
        return sp().getString("label", null);
    }

    /** Запомнить почту текущего аккаунта; тот же аккаунт, вошедший повторно, — убрать из сохранённых. */
    static synchronized void setLabel(String label) {
        if (label == null || label.isEmpty()) return;
        org.json.JSONArray a = others(), rest = new org.json.JSONArray();
        for (int k = 0; k < a.length(); k++) {
            JSONObject o = a.optJSONObject(k);
            if (o != null && !label.equalsIgnoreCase(o.optString("label"))) rest.put(o);
        }
        sp().edit().putString("label", label).putString("accounts", rest.toString()).apply();
    }

    /**
     * Выбранный канал аккаунта. У одного Google-аккаунта бывает несколько каналов (личный и
     * «бренд-аккаунты»); токен входа — от личного, а запросы от имени другого канала идут
     * с его pageId (context.user.onBehalfOfUser). null — личный канал.
     */
    static String pageId() {
        return sp().getString("page_id", null);
    }

    /** Название выбранного канала (null — ещё не выбирали). */
    static String channelName() {
        return sp().getString("page_name", null);
    }

    /** Выбрать канал; changed=false — только запомнить название уже выбранного. */
    static synchronized void setChannel(String pageId, String name, boolean changed) {
        SharedPreferences.Editor e = sp().edit();
        if (pageId == null) e.remove("page_id");
        else e.putString("page_id", pageId);
        e.putString("page_name", name);
        if (changed) bump(e);
        e.apply();
    }
}
