package lite.tube;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Отметка просмотра в истории YouTube — так же, как в SmartTube:
 * <ol>
 * <li>запрос player от ТВ-клиента <b>старой версии 5.x</b> со входом в аккаунт. Нынешний
 *     7.x без PoToken (подтверждения «не бот») отвечает «Необходимо перезагрузить страницу»,
 *     а 5.x работает со старым форматом штампа плеера и PoToken не требует;</li>
 * <li>из ссылки videostatsWatchtimeUrl берутся ei / vm / of;</li>
 * <li>/api/stats/playback создаёт запись в истории, /api/stats/watchtime — двигает позицию;
 *     если до конца осталось меньше 5% — видео отмечается просмотренным целиком.</li>
 * </ol>
 * Работает «по возможности»: любые ошибки только пишутся в лог.
 */
final class Tracking {
    private static final String TAG = "LiteTube";
    /** Клиент TV_DOWNGRADED из SmartTube (MediaServiceCore). */
    private static final String VERSION = "5.20260901";
    private static final String UA =
            "Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1";
    private static final String STATS = "https://www.youtube.com/api/stats/";
    /** С какой позиции просмотр считается «не с начала» (как в SmartTube). */
    private static final double START_THRESHOLD_SEC = 180;
    private static final String ABC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private final String id;
    private final String cpn;
    /** "&ei=…&vm=…&of=…" — появляется, когда YouTube отдал данные для истории. */
    private volatile String params;
    private volatile double lengthSec;
    private double lastSec;
    private boolean recorded, finished;
    private long lastReport;

    Tracking(String id) {
        this.id = id;
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) sb.append(ABC.charAt(r.nextInt(ABC.length())));
        cpn = sb.toString();
    }

    void start() {
        App.bg.execute(() -> {
            try {
                JSONObject cpc = new JSONObject();
                try {
                    // Штамп версии плеера в «веб-формате» (5 цифр) — его и ждёт клиент 5.x.
                    Integer sts = YoutubeJavaScriptPlayerManager.getSignatureTimestamp(id);
                    if (sts != null) cpc.put("signatureTimestamp", sts);
                } catch (Exception ignored) {
                }
                JSONObject r = Yt.call("player", Json.obj("videoId", id, "cpn", cpn,
                                "racyCheckOk", true, "contentCheckOk", true,
                                "playbackContext", Json.obj("contentPlaybackContext", cpc)),
                        VERSION, UA, Json.obj("clientScreen", "WATCH", "userAgent", UA));
                String watch = Json.path(r, "playbackTracking", "videostatsWatchtimeUrl")
                        .optString("baseUrl", "");
                Uri u = Uri.parse(watch);
                String ei = watch.isEmpty() ? null : u.getQueryParameter("ei");
                String vm = watch.isEmpty() ? null : u.getQueryParameter("vm");
                String of = watch.isEmpty() ? null : u.getQueryParameter("of");
                if (ei == null || vm == null || of == null) {
                    JSONObject ps = Json.path(r, "playabilityStatus");
                    Log.i(TAG, "history: нет данных для отметки — " + ps.optString("status")
                            + " " + ps.optString("reason"));
                    return;
                }
                lengthSec = Json.path(r, "videoDetails").optDouble("lengthSeconds", 0);
                params = "&ei=" + Uri.encode(ei) + "&vm=" + Uri.encode(vm) + "&of=" + Uri.encode(of);
                Log.i(TAG, "history: готово к отметке");
            } catch (Exception e) {
                Log.i(TAG, "history: " + e);
            }
        });
    }

    /** Вызывается раз в ~250 мс из плеера; реально шлёт не чаще раза в минуту. */
    void progress(long posMs, boolean force) {
        String p = params;
        if (p == null || finished) return;
        long now = SystemClock.uptimeMillis();
        if (!force && now - lastReport < 60000) return;
        lastReport = now;
        double pos = posMs / 1000.0, len = lengthSec;
        String base = "ns=yt&ver=2&docid=" + id + "&cpn=" + cpn + p;
        List<String> urls = new ArrayList<>(2);
        if (len > 0 && len - pos < len * 0.05) {
            // почти досмотрено — отметить просмотренным целиком
            urls.add(STATS + "playback?final=1&" + base);
            urls.add(STATS + "watchtime?final=1&" + base + "&st=" + fmt(len) + "&et=" + fmt(len));
            finished = true;
        } else {
            // после перемотки назад отрезок начинается с новой позиции: st не может быть больше et
            double st = recorded ? Math.min(lastSec, pos) : (pos < START_THRESHOLD_SEC ? 0 : pos);
            String l = len > 0 ? "&len=" + fmt(len) : "";
            if (!recorded) urls.add(STATS + "playback?" + base + l + "&cmt=" + fmt(st));
            urls.add(STATS + "watchtime?" + base + l + "&st=" + fmt(st) + "&et=" + fmt(pos)
                    + "&cmt=" + fmt(pos));
            recorded = true;
        }
        lastSec = pos;
        // по порядку: запись в истории должна появиться раньше, чем время просмотра
        App.bg.execute(() -> {
            for (String u : urls) ping(u);
        });
    }

    private static String fmt(double d) {
        return String.format(Locale.ROOT, "%.3f", d);
    }

    private static void ping(String url) {
        try {
            String token = Auth.token();
            if (token == null) return;
            Map<String, String> h = Auth.tvHeaders();
            h.put("User-Agent", UA);
            h.put("Authorization", "Bearer " + token);
            String page = Auth.pageId();
            if (page != null) h.put("X-Goog-PageId", page); // история выбранного канала
            Net.Resp r = Net.get(url, h);
            Log.i(TAG, "history " + url.substring(STATS.length(), url.indexOf('?'))
                    + ": HTTP " + r.code);
        } catch (Exception e) {
            Log.i(TAG, "history ping failed: " + e);
        }
    }
}
