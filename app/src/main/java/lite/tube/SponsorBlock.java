package lite.tube;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * SponsorBlock (sponsor.ajay.app). Запрос идёт по первым 4 символам SHA-256 от id
 * видео — сервер не узнаёт, какое именно видео смотрится.
 */
final class SponsorBlock {
    static final String[] CATS = {"sponsor", "selfpromo", "interaction", "intro", "outro",
            "preview", "hook", "music_offtopic", "filler"};
    static final String[] NAMES = {"Спонсор", "Самореклама", "Призыв подписаться",
            "Заставка", "Концовка", "Анонс / повтор", "Зацепка / приветствие",
            "Немузыкальная часть", "Отступление"};
    private static final int[] COLORS = {0xFF00D400, 0xFFFFFF00, 0xFFCC00FF, 0xFF00FFFF,
            0xFF0202ED, 0xFF008FD6, 0xFF395699, 0xFFFF9900, 0xFF7300FF};
    static final Set<String> DEFAULT =
            new HashSet<>(Arrays.asList("sponsor", "selfpromo", "interaction", "music_offtopic"));

    static final class Segment {
        long start, end;
        String category, uuid;
        boolean mute, dismissed;
        int color;
    }

    private SponsorBlock() {}

    static boolean enabled() {
        return App.prefs.getBoolean("sb_enabled", true);
    }

    static Set<String> categories() {
        return App.prefs.getStringSet("sb_cats", DEFAULT);
    }

    static String name(String cat) {
        int i = Arrays.asList(CATS).indexOf(cat);
        return i >= 0 ? NAMES[i] : cat;
    }

    static List<Segment> fetch(String videoId) {
        if (!enabled()) return Collections.emptyList();
        Set<String> cats = categories();
        if (cats.isEmpty()) return Collections.emptyList();
        try {
            String prefix = sha256(videoId).substring(0, 4);
            String url = "https://sponsor.ajay.app/api/skipSegments/" + prefix
                    + "?categories=" + URLEncoder.encode(new JSONArray(cats).toString(), "UTF-8")
                    + "&actionTypes=" + URLEncoder.encode("[\"skip\",\"mute\"]", "UTF-8");
            Net.Resp r = Net.get(url, null);
            if (!r.ok()) return Collections.emptyList(); // 404 = сегментов нет
            JSONArray all = new JSONArray(r.body);
            List<Segment> out = new ArrayList<>();
            for (int i = 0; i < all.length(); i++) {
                JSONObject v = all.optJSONObject(i);
                if (v == null || !videoId.equals(v.optString("videoID"))) continue;
                JSONArray segs = v.optJSONArray("segments");
                if (segs == null) continue;
                for (int k = 0; k < segs.length(); k++) {
                    JSONObject s = segs.optJSONObject(k);
                    JSONArray t = s == null ? null : s.optJSONArray("segment");
                    if (t == null || t.length() < 2) continue;
                    String action = s.optString("actionType", "skip");
                    if (!action.equals("skip") && !action.equals("mute")) continue;
                    Segment seg = new Segment();
                    seg.start = (long) (t.optDouble(0) * 1000);
                    seg.end = (long) (t.optDouble(1) * 1000);
                    if (seg.end - seg.start < 500) continue;
                    seg.category = s.optString("category");
                    seg.uuid = s.optString("UUID");
                    seg.mute = action.equals("mute");
                    int ci = Arrays.asList(CATS).indexOf(seg.category);
                    seg.color = ci >= 0 ? COLORS[ci] : 0xFFFFFFFF;
                    out.add(seg);
                }
            }
            Collections.sort(out, (a, b) -> Long.compare(a.start, b.start));
            return out;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /** Счётчик просмотров сегмента — помогает сообществу SponsorBlock. */
    static void reportViewed(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        App.bg.execute(() -> {
            try {
                Net.request("POST", "https://sponsor.ajay.app/api/viewedVideoSponsorTime?UUID="
                        + URLEncoder.encode(uuid, "UTF-8"), null, new byte[0]);
            } catch (Exception ignored) {
            }
        });
    }

    private static String sha256(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }
}
