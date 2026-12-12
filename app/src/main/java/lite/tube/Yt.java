package lite.tube;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * InnerTube-API клиента YouTube для ТВ (TVHTML5): лента, подписки, история, поиск.
 * Парсер не привязан к точной структуре ответа — он обходит JSON и собирает всё,
 * что похоже на карточку видео. Так он переживает большинство перестановок
 * в разметке, которые YouTube делает регулярно.
 */
final class Yt {
    static final int VIDEO = 0, SHORT = 1, PLAYLIST = 2, CHANNEL = 3;

    static final class Item {
        String id, title = "", meta = "", dur = "", thumb;
        int type;
        /** Канал видео (UC…) и его название — для «Открыть канал»; могут быть null. */
        String channelId, channel;
        /** Сколько процентов просмотрено по данным YouTube (со входом в аккаунт), −1 — неизвестно. */
        int watched = -1;
        /** Заголовок полки («Рекомендованные шоу», «Музыка»…), в которой пришла карточка. */
        String section;
        /** Видео из YouTube Kids — сразу играть через поток Kids. */
        boolean kids;
    }

    static final class Page {
        final ArrayList<Item> items = new ArrayList<>();
        String next, message;
        String vTok, hTok;
        /** Только у страницы канала: подписаны ли (null — неизвестно) и название канала. */
        Boolean subscribed;
        String title;
        /** Продолжение каждой полки (заголовок → токен): ещё карточки в этот же ряд. */
        final Map<String, String> shelfNext = new java.util.HashMap<>();

        /** На странице несколько полок с заголовками — показывать рядами, а не сеткой. */
        boolean sectioned() {
            String first = null;
            for (Item it : items) {
                if (it.section == null) continue;
                if (first == null) first = it.section;
                else if (!first.equals(it.section)) return true;
            }
            return false;
        }
    }

    private static final String API = "https://www.youtube.com/youtubei/v1/";
    private static final String[] LEGACY = {"videoRenderer", "gridVideoRenderer",
            "compactVideoRenderer", "playlistVideoRenderer", "playlistPanelVideoRenderer",
            "reelItemRenderer"};
    private static final Set<String> SKIP = new HashSet<>(Arrays.asList("responseContext",
            "frameworkUpdates", "menu", "loggingDirectives", "accessibility",
            "onLongPressCommand", "trackingParams"));

    private Yt() {}

    static Page browse(String browseId, String continuation) throws Exception {
        JSONObject b = continuation != null ? Json.obj("continuation", continuation)
                : Json.obj("browseId", browseId);
        return parse(call("browse", b));
    }

    /**
     * Ещё карточки одной полки (горизонтальное продолжение): в ответе только карточки без
     * заголовка, next — следующая порция этой же полки.
     */
    static Page shelfMore(String token) throws Exception {
        Page p = browse(null, token);
        for (Item it : p.items) it.section = null;
        p.next = p.hTok != null ? p.hTok : p.vTok;
        return p;
    }

    static Page search(String query, String continuation) throws Exception {
        JSONObject b = continuation != null ? Json.obj("continuation", continuation)
                : Json.obj("query", query);
        return parse(call("search", b));
    }

    /**
     * Микс (плейлист RD…). Через ТВ-клиент его не открыть: browse «VLRD…» отвечает HTTP 400,
     * а next отдаёт плейлист без видео. Веб-клиент отдаёт первые ~25 видео — их и берём.
     */
    static Page mix(String playlistId) throws Exception {
        String ver = org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
                .getClientVersion();
        JSONObject body = Json.obj("playlistId", playlistId,
                "context", Json.obj("client", Json.obj("clientName", "WEB", "clientVersion", ver,
                        "hl", App.lang(), "gl", App.country())));
        if (playlistId.startsWith("RD") && playlistId.length() == 13) {
            Json.put(body, "videoId", playlistId.substring(2)); // RD + id видео
        }
        Map<String, String> h = new java.util.HashMap<>();
        h.put("X-YouTube-Client-Name", "1");
        h.put("X-YouTube-Client-Version", ver);
        h.put("Origin", "https://www.youtube.com");
        Net.Resp r = Net.postJson(API + "next?prettyPrint=false", body.toString(), h);
        if (!r.ok()) throw new IOException("YouTube: HTTP " + r.code);
        Page p = parse(Json.path(new JSONObject(r.body),
                "contents", "twoColumnWatchNextResults", "playlist", "playlist"));
        p.next = null; // микс бесконечный — хватит первой порции
        return p;
    }

    // ---------------- YouTube Kids ----------------

    private static final String KIDS_VERSION = "2.20251201.00.00";
    /** Категории главной YouTube Kids (params browse FEkids_home), если не удалось их прочитать. */
    private static final String[] KIDS_PARAMS = {"kgQCCAI=", "kgQCCAM=", "kgQCCAQ=", "kgQCCAU="};

    /**
     * Раздел «Детям»: главная YouTube Kids — полки «Шоу», «Музыка», «Обучение», «Навигатор».
     * Работает без входа (веб-клиент Kids), всё содержимое — с пометкой «для детей».
     */
    static Page kids() throws Exception {
        Page all = new Page();
        Set<String> seen = new HashSet<>();
        JSONObject home = kidsCall(null);
        java.util.List<String> params = new ArrayList<>();
        JSONArray secs = Json.findAll(home, "anchoredSectionRenderer");
        for (int i = 0; i < secs.length(); i++) {
            JSONObject be = Json.find(secs.optJSONObject(i).opt("navigationEndpoint"),
                    "browseEndpoint");
            String pr = be == null ? "" : java.net.URLDecoder.decode(be.optString("params"), "UTF-8");
            if (!pr.isEmpty()) params.add(pr);
        }
        if (params.isEmpty()) params.addAll(Arrays.asList(KIDS_PARAMS));
        for (int i = 0; i < params.size(); i++) {
            JSONObject r;
            try {
                r = i == 0 ? home : kidsCall(params.get(i)); // главная = первая категория
            } catch (Exception e) {
                if (all.items.isEmpty() && i == params.size() - 1) throw e;
                continue;
            }
            for (Item it : parse(r).items) {
                if (!seen.add(key(it))) continue;
                it.kids = true;
                all.items.add(it);
            }
        }
        if (all.items.isEmpty()) all.message = "YouTube Kids ничего не вернул";
        return all;
    }

    private static JSONObject kidsCall(String params) throws Exception {
        JSONObject body = Json.obj("browseId", "FEkids_home",
                "context", Json.obj("client", Json.obj("clientName", "WEB_KIDS",
                        "clientVersion", KIDS_VERSION, "hl", App.lang(), "gl", App.country(),
                        "kidsAppInfo", Json.obj("contentSettings", Json.obj(
                                "corpusPreference", "KIDS_CORPUS_PREFERENCE_YOUNGER",
                                "kidsNoSearchMode", "YT_KIDS_NO_SEARCH_MODE_OFF")))));
        if (params != null) body.put("params", params);
        Map<String, String> h = new java.util.HashMap<>();
        h.put("X-YouTube-Client-Name", "76");
        h.put("X-YouTube-Client-Version", KIDS_VERSION);
        h.put("Origin", "https://www.youtubekids.com");
        h.put("User-Agent", Net.UA_WEB);
        Net.Resp r = Net.postJson(API + "browse?prettyPrint=false", body.toString(), h);
        if (!r.ok()) throw new IOException("YouTube Kids: HTTP " + r.code);
        return new JSONObject(r.body);
    }

    // ---------------- плейлисты пользователя ----------------

    /** Плейлисты аккаунта («Плейлисты» в меню): сначала как в ТВ-приложении, затем библиотека. */
    static Page playlists(String continuation) throws Exception {
        if (continuation != null) return browse(null, continuation);
        Page p = null;
        for (String id : new String[]{"FEplaylist_aggregation", "FElibrary"}) {
            try {
                p = browse(id, null);
            } catch (Exception e) {
                if (id.equals("FElibrary")) throw e;
                continue;
            }
            // в библиотеке ещё история и т.п. — оставляем только плейлисты
            java.util.Iterator<Item> it = p.items.iterator();
            while (it.hasNext()) if (it.next().type != PLAYLIST) it.remove();
            for (Item x : p.items) x.section = null; // один список, без рядов
            if (!p.items.isEmpty()) return p;
        }
        if (p != null && p.message == null) p.message = "Плейлистов пока нет";
        return p;
    }

    /** Плейлист пользователя для диалога «Добавить в плейлист». */
    static final class PlaylistOption {
        String id, title;
        boolean contains;
    }

    /** Плейлисты аккаунта с отметкой, есть ли в них видео (playlist/get_add_to_playlist). */
    static java.util.List<PlaylistOption> addToPlaylistOptions(String videoId) throws Exception {
        JSONObject r = call("playlist/get_add_to_playlist",
                Json.obj("videoIds", new JSONArray().put(videoId)));
        java.util.List<PlaylistOption> out = new ArrayList<>();
        JSONArray opts = Json.findAll(r, "playlistAddToOptionRenderer");
        for (int i = 0; i < opts.length(); i++) {
            JSONObject o = opts.optJSONObject(i);
            PlaylistOption po = new PlaylistOption();
            po.id = o.optString("playlistId");
            po.title = Json.text(o.optJSONObject("title"));
            po.contains = "ALL".equals(o.optString("containsSelectedVideos"));
            if (!po.id.isEmpty()) out.add(po);
        }
        return out;
    }

    /** Добавить видео в плейлист (WL — «Смотреть позже») или убрать из него. */
    static void editPlaylist(String playlistId, String videoId, boolean add) throws Exception {
        JSONObject action = add
                ? Json.obj("action", "ACTION_ADD_VIDEO", "addedVideoId", videoId)
                : Json.obj("action", "ACTION_REMOVE_VIDEO_BY_VIDEO_ID", "removedVideoId", videoId);
        JSONObject r = call("browse/edit_playlist", Json.obj("playlistId", playlistId,
                "actions", new JSONArray().put(action)));
        String st = r.optString("status", "");
        if (!st.isEmpty() && !st.contains("SUCCEEDED")) throw new IOException("YouTube: " + st);
    }

    /** Новый приватный плейлист сразу с этим видео. */
    static void createPlaylist(String title, String videoId) throws Exception {
        JSONObject r = call("playlist/create", Json.obj("title", title,
                "privacyStatus", "PRIVATE", "videoIds", new JSONArray().put(videoId)));
        if (r.optString("playlistId", "").isEmpty()) {
            throw new IOException("YouTube не создал плейлист");
        }
    }

    // ---------------- оценки и подписки ----------------

    static final int LIKE = 1, DISLIKE = -1, NO_RATING = 0;

    /** Оценить видео: «нравится», «не нравится» или убрать оценку. */
    static void rate(String videoId, int rating) throws Exception {
        String ep = rating == LIKE ? "like/like" : rating == DISLIKE ? "like/dislike" : "like/removelike";
        call(ep, Json.obj("target", Json.obj("videoId", videoId)));
    }

    /** Подписаться на канал (UC…) или отписаться. */
    static void subscribe(String channelId, boolean on) throws Exception {
        call(on ? "subscription/subscribe" : "subscription/unsubscribe",
                Json.obj("channelIds", new JSONArray().put(channelId)));
    }

    /** Страница канала: как browse, плюс отметка «вы подписаны» из кнопки подписки. */
    static Page channel(String channelId, String continuation) throws Exception {
        if (continuation != null) return browse(null, continuation);
        JSONObject r = call("browse", Json.obj("browseId", channelId));
        Page p = parse(r);
        JSONObject sb = Json.find(r, "subscribeButtonRenderer");
        if (sb != null && sb.has("subscribed")) p.subscribed = sb.optBoolean("subscribed");
        JSONObject meta = Json.find(r, "channelMetadataRenderer");
        if (meta != null) p.title = meta.optString("title", null);
        return p;
    }

    /** visitorData из ответов YouTube — настоящий клиент отправляет её обратно. */
    private static volatile String visitorData;

    /** Сменился аккаунт — начать «сеанс» заново, без visitorData прежнего. */
    static void resetSession() {
        visitorData = null;
    }

    static JSONObject call(String endpoint, JSONObject body) throws Exception {
        return call(endpoint, body, Auth.clientVersion(), Net.UA_TV, null);
    }

    /**
     * Запрос к ТВ-API под заданной версией клиента и User-Agent; extra — дополнительные поля
     * context.client. Нужен для истории просмотров (см. {@link Tracking}).
     */
    static JSONObject call(String endpoint, JSONObject body, String version, String ua,
                           JSONObject extra) throws Exception {
        String clientId = "7";
        JSONObject c = Json.obj("clientName", "TVHTML5", "clientVersion", version,
                "hl", App.lang(), "gl", App.country());
        if (extra != null) {
            java.util.Iterator<String> it = extra.keys();
            while (it.hasNext()) {
                String k = it.next();
                c.put(k, extra.get(k));
            }
        }
        String vd = visitorData;
        if (vd != null) c.put("visitorData", vd);
        String token = Auth.token();
        JSONObject user = Json.obj("lockedSafetyMode", false);
        String page = token != null ? Auth.pageId() : null;
        if (page != null) user.put("onBehalfOfUser", page); // другой канал аккаунта
        Json.put(body, "context", Json.obj("client", c, "user", user));
        String url = API + endpoint + "?prettyPrint=false";
        Net.Resp r = Net.postJson(url, body.toString(), headers(token, clientId, version, ua));
        if (r.code == 401 && token != null) {
            Auth.invalidate();
            r = Net.postJson(url, body.toString(), headers(Auth.token(), clientId, version, ua));
        }
        if (!r.ok()) throw new IOException("YouTube: HTTP " + r.code);
        JSONObject res = new JSONObject(r.body);
        String nv = Json.path(res, "responseContext").optString("visitorData", "");
        if (!nv.isEmpty()) visitorData = nv;
        return res;
    }

    private static Map<String, String> headers(String token, String clientId, String version,
                                               String ua) {
        Map<String, String> h = Auth.tvHeaders();
        h.put("User-Agent", ua);
        h.put("X-YouTube-Client-Name", clientId);
        h.put("X-YouTube-Client-Version", version);
        String vd = visitorData;
        if (vd != null) h.put("X-Goog-Visitor-Id", vd);
        if (token != null) {
            h.put("Authorization", "Bearer " + token);
            String page = Auth.pageId();
            if (page != null) h.put("X-Goog-PageId", page);
        }
        return h;
    }

    /** Канал аккаунта для выбора в меню «Аккаунт». */
    static final class Channel {
        String name, handle, byline, pageId; // pageId == null — личный канал; byline — почта
        boolean selected;
    }

    /** Каналы аккаунта (account/accounts_list): личный и бренд-аккаунты. */
    static java.util.List<Channel> channels() throws Exception {
        JSONObject r = call("account/accounts_list", Json.obj("accountReadMask", Json.obj(
                "returnOwner", true, "returnBrandAccounts", true, "returnPersonaAccounts", false)));
        java.util.List<Channel> out = new ArrayList<>();
        JSONArray a = Json.findAll(r, "accountItem");
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            Channel ch = new Channel();
            ch.name = Json.text(o.optJSONObject("accountName"));
            ch.handle = Json.text(o.optJSONObject("channelHandle"));
            ch.byline = Json.text(o.optJSONObject("accountByline"));
            JSONObject pt = Json.find(o.opt("serviceEndpoint"), "pageIdToken");
            String pid = pt == null ? "" : pt.optString("pageId");
            ch.pageId = pid.isEmpty() ? null : pid;
            ch.selected = o.optBoolean("isSelected");
            if (!ch.name.isEmpty()) out.add(ch);
        }
        return out;
    }

    // ---------------- разбор ответа ----------------

    static Page parse(JSONObject root) {
        Page p = new Page();
        walk(root, false, null, p, new HashSet<>(), 0);
        // На полках горизонтальное продолжение — это ещё карточки первой полки без заголовка;
        // для рядов берём только вертикальное (следующие полки).
        p.next = p.vTok != null ? p.vTok : p.sectioned() ? null : p.hTok;
        if (p.items.isEmpty()) p.message = message(root);
        return p;
    }

    /** Контейнеры-полки: их заголовок становится названием раздела для карточек внутри. */
    private static final String[] SHELVES = {"shelfRenderer", "richShelfRenderer",
            "reelShelfRenderer", "anchoredSectionRenderer", "gridRenderer"};

    private static void walk(Object o, boolean horizontal, String section, Page p, Set<String> seen,
                             int depth) {
        if (depth > 64) return;
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) {
                walk(a.opt(i), horizontal, section, p, seen, depth + 1);
            }
            return;
        }
        if (!(o instanceof JSONObject)) return;
        JSONObject j = (JSONObject) o;
        JSONObject x;
        if ((x = j.optJSONObject("lockupViewModel")) != null) {
            add(p, seen, lockup(x), section);
            return;
        }
        if ((x = j.optJSONObject("tileRenderer")) != null) {
            add(p, seen, tile(x), section);
            return;
        }
        for (String k : LEGACY) {
            if ((x = j.optJSONObject(k)) != null) {
                add(p, seen, legacy(x, k), section);
                return;
            }
        }
        for (String k : SHELVES) {
            if ((x = j.optJSONObject(k)) != null) {
                String t = shelfTitle(x);
                if (t != null) section = t;
                break;
            }
        }
        if ((x = j.optJSONObject("nextContinuationData")) != null) {
            token(p, x.optString("continuation"), horizontal, section);
        }
        if ((x = j.optJSONObject("continuationCommand")) != null) {
            token(p, x.optString("token"), horizontal, section);
        }
        Iterator<String> it = j.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (SKIP.contains(k)) continue;
            Object v = j.opt(k);
            if (v instanceof JSONObject || v instanceof JSONArray) {
                walk(v, horizontal || k.startsWith("horizontal"), section, p, seen, depth + 1);
            }
        }
    }

    /** Вертикальное продолжение (новая порция ленты) важнее горизонтального (ещё одна полка). */
    private static void token(Page p, String t, boolean horizontal, String section) {
        if (t == null || t.isEmpty()) return;
        if (horizontal) {
            if (p.hTok == null) p.hTok = t;
            if (section != null && !p.shelfNext.containsKey(section)) p.shelfNext.put(section, t);
        } else if (p.vTok == null) {
            p.vTok = t;
        }
    }

    /** Заголовок полки: title, headerRenderer/header (в т.ч. avatarLockup на каналах). */
    private static String shelfTitle(JSONObject shelf) {
        Object raw = shelf.opt("title");
        String t = raw instanceof String ? (String) raw : Json.text(shelf.optJSONObject("title"));
        if (t.isEmpty()) {
            for (String k : new String[]{"headerRenderer", "header"}) {
                JSONObject h = shelf.optJSONObject(k);
                if (h == null) continue;
                JSONObject title = findTitle(h, 0);
                if (title != null) t = Json.text(title);
                if (!t.isEmpty()) break;
            }
        }
        t = t.trim();
        return t.isEmpty() ? null : t;
    }

    private static JSONObject findTitle(Object o, int depth) {
        if (depth > 8) return null;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            JSONObject t = j.optJSONObject("title");
            if (t != null) return t;
            Iterator<String> it = j.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (SKIP.contains(k)) continue;
                JSONObject r = findTitle(j.opt(k), depth + 1);
                if (r != null) return r;
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) {
                JSONObject r = findTitle(a.opt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void add(Page p, Set<String> seen, Item it, String section) {
        if (it == null || it.id == null || it.id.isEmpty()) return;
        it.section = section;
        if (it.type == SHORT && App.hideShorts()) return;
        if (!seen.add(key(it))) return;
        if (it.thumb == null && (it.type == VIDEO || it.type == SHORT)) {
            it.thumb = "https://i.ytimg.com/vi/" + it.id + "/mqdefault.jpg";
        }
        if (it.thumb != null && it.thumb.startsWith("//")) it.thumb = "https:" + it.thumb;
        if (it.channel == null && it.channelId != null) {
            int dot = it.meta.indexOf(" • ");
            it.channel = dot > 0 ? it.meta.substring(0, dot) : it.meta;
        }
        p.items.add(it);
    }

    /** Ключ для отсева дублей: одно видео может стоять на разных полках — это не дубль. */
    static String key(Item it) {
        return it.section == null ? it.id : it.section + "|" + it.id;
    }

    private static int type(String contentType) {
        if (contentType.endsWith("_VIDEO")) return VIDEO;
        if (contentType.endsWith("_SHORT") || contentType.endsWith("_SHORTS")) return SHORT;
        if (contentType.endsWith("_PLAYLIST") || contentType.endsWith("_ALBUM")) return PLAYLIST;
        if (contentType.endsWith("_CHANNEL")) return CHANNEL;
        return -1;
    }

    /** id канала (UC…) из ссылок внутри карточки: строка «канал», меню по долгому нажатию. */
    private static String channelId(Object o, int depth) {
        if (o == null || depth > 30) return null;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            JSONObject be = j.optJSONObject("browseEndpoint");
            if (be != null && be.optString("browseId").startsWith("UC")) {
                return be.optString("browseId");
            }
            Iterator<String> it = j.keys();
            while (it.hasNext()) {
                String r = channelId(j.opt(it.next()), depth + 1);
                if (r != null) return r;
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) {
                String r = channelId(a.opt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** Процент просмотра из полоски на превью (её YouTube рисует только со входом в аккаунт). */
    private static int watched(Object thumbArea) {
        JSONObject r = Json.find(thumbArea, "thumbnailOverlayResumePlaybackRenderer");
        if (r != null) return r.optInt("percentDurationWatched", -1);
        r = Json.find(thumbArea, "thumbnailOverlayProgressBarViewModel");
        if (r != null) return r.optInt("startPercent", -1);
        return -1;
    }

    /** Последняя (самая крупная) картинка из {thumbnails:[…]} или {sources:[…]}. */
    private static String lastUrl(JSONObject o) {
        if (o == null) return null;
        JSONArray a = o.optJSONArray("thumbnails");
        if (a == null) a = o.optJSONArray("sources");
        if (a == null || a.length() == 0) return null;
        String u = a.optJSONObject(a.length() - 1).optString("url");
        return u.isEmpty() ? null : u;
    }

    /** Новый формат (2025+): lockupViewModel. */
    private static Item lockup(JSONObject x) {
        int t = type(x.optString("contentType"));
        if (t < 0) return null;
        Item it = new Item();
        it.type = t;
        it.id = x.optString("contentId");
        JSONObject md = Json.path(x, "metadata", "lockupMetadataViewModel");
        it.title = Json.text(md.optJSONObject("title"));
        JSONArray rows = Json.path(md, "metadata", "contentMetadataViewModel")
                .optJSONArray("metadataRows");
        StringBuilder meta = new StringBuilder();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONArray parts = Json.path(rows.optJSONObject(i)).optJSONArray("metadataParts");
                if (parts == null) continue;
                for (int k = 0; k < parts.length(); k++) {
                    JSONObject part = parts.optJSONObject(k);
                    if (part == null) continue;
                    addMeta(meta, Json.text(part.optJSONObject("text")));
                }
            }
        }
        it.meta = meta.toString();
        JSONObject badge = Json.find(x.opt("contentImage"), "thumbnailBadgeViewModel");
        if (badge != null) it.dur = badge.optString("text");
        if (t == PLAYLIST || t == CHANNEL) {
            JSONObject img = Json.find(x.opt("contentImage"), "image");
            JSONArray src = img == null ? null : img.optJSONArray("sources");
            if (src != null && src.length() > 0) it.thumb = src.optJSONObject(0).optString("url");
            if (it.thumb != null && it.thumb.isEmpty()) it.thumb = null;
        }
        if (t == VIDEO || t == SHORT) {
            it.channelId = channelId(x, 0);
            it.watched = watched(x.opt("contentImage"));
        }
        return it;
    }

    /** Формат ТВ-интерфейса 2020–2024: tileRenderer. */
    private static Item tile(JSONObject x) {
        String ct = x.optString("contentType");
        int t = ct.contains("PLAYLIST") ? PLAYLIST : ct.contains("SHORT") ? SHORT
                : ct.contains("VIDEO") ? VIDEO : ct.contains("CHANNEL") ? CHANNEL : -1;
        if (t < 0) return null;
        Item it = new Item();
        it.type = t;
        it.id = x.optString("contentId");
        if (it.id.isEmpty()) {
            JSONObject we = Json.find(x.opt("onSelectCommand"), "watchEndpoint");
            if (we != null) it.id = we.optString("videoId");
        }
        if (t == CHANNEL) {
            if (!it.id.startsWith("UC")) it.id = channelId(x.opt("onSelectCommand"), 0);
            it.thumb = lastUrl(Json.path(x, "header", "tileHeaderRenderer", "thumbnail"));
        } else if (t == PLAYLIST) {
            it.thumb = lastUrl(Json.path(x, "header", "tileHeaderRenderer", "thumbnail"));
        } else {
            it.channelId = channelId(x, 0);
            it.watched = watched(x.opt("header"));
        }
        JSONObject md = Json.path(x, "metadata", "tileMetadataRenderer");
        it.title = Json.text(md.optJSONObject("title"));
        StringBuilder meta = new StringBuilder();
        JSONArray lines = md.optJSONArray("lines");
        if (lines != null) {
            for (int i = 0; i < lines.length(); i++) {
                JSONArray items = Json.path(lines.optJSONObject(i), "lineRenderer")
                        .optJSONArray("items");
                if (items == null) continue;
                for (int k = 0; k < items.length(); k++) {
                    addMeta(meta, Json.text(Json.path(items.optJSONObject(k), "lineItemRenderer")
                            .optJSONObject("text")));
                }
            }
        }
        it.meta = meta.toString();
        JSONObject ts = Json.find(x.opt("header"), "thumbnailOverlayTimeStatusRenderer");
        if (ts != null) it.dur = Json.text(ts.optJSONObject("text"));
        return it;
    }

    /**
     * Добавляет кусок строки «канал • просмотры • дата». YouTube иногда присылает разделители
     * отдельными кусками или с неразрывными пробелами — такие куски отбрасываются.
     */
    private static void addMeta(StringBuilder sb, String s) {
        if (s == null) return;
        int a = 0, b = s.length();
        while (a < b && junkChar(s.charAt(a))) a++;
        while (b > a && junkChar(s.charAt(b - 1))) b--;
        if (a == b) return;
        if (sb.length() > 0) sb.append(" • ");
        sb.append(s, a, b);
    }

    private static boolean junkChar(char c) {
        return c == '•' || c == '·' || c == '​' || Character.isWhitespace(c)
                || Character.isSpaceChar(c);
    }

    /** Классические *Renderer с videoId. */
    private static Item legacy(JSONObject x, String kind) {
        String id = x.optString("videoId");
        if (id.isEmpty()) return null;
        Item it = new Item();
        it.id = id;
        it.type = "reelItemRenderer".equals(kind) ? SHORT : VIDEO;
        it.title = Json.text(x.optJSONObject("title"));
        if (it.title.isEmpty()) it.title = Json.text(x.optJSONObject("headline"));
        StringBuilder meta = new StringBuilder();
        for (String k : new String[]{"shortBylineText", "longBylineText", "ownerText"}) {
            String s = Json.text(x.optJSONObject(k));
            if (!s.isEmpty()) {
                meta.append(s);
                break;
            }
        }
        for (String k : new String[]{"shortViewCountText", "publishedTimeText"}) {
            addMeta(meta, Json.text(x.optJSONObject(k)));
        }
        it.meta = meta.toString();
        it.dur = Json.text(x.optJSONObject("lengthText"));
        if (it.dur.isEmpty()) {
            JSONObject ts = Json.find(x.opt("thumbnailOverlays"),
                    "thumbnailOverlayTimeStatusRenderer");
            if (ts != null) it.dur = Json.text(ts.optJSONObject("text"));
        }
        for (String k : new String[]{"shortBylineText", "longBylineText", "ownerText"}) {
            if (it.channelId == null) it.channelId = channelId(x.opt(k), 0);
        }
        it.watched = watched(x.opt("thumbnailOverlays"));
        return it;
    }

    private static final java.util.regex.Pattern VIDEO_ID =
            java.util.regex.Pattern.compile("[?&]v=([\\w-]{11})");

    /** Карточка из похожего видео NewPipe (список «Похожие видео» в плеере). */
    static Item fromStream(org.schabi.newpipe.extractor.stream.StreamInfoItem s) {
        String url = s.getUrl();
        java.util.regex.Matcher vm = url == null ? null : VIDEO_ID.matcher(url);
        if (vm == null || !vm.find()) return null;
        Item it = new Item();
        it.id = vm.group(1);
        it.type = s.isShortFormContent() ? SHORT : VIDEO;
        it.title = s.getName() == null ? "" : s.getName();
        it.channel = s.getUploaderName();
        String up = s.getUploaderUrl();
        int c = up == null ? -1 : up.indexOf("/channel/");
        if (c >= 0) it.channelId = up.substring(c + 9).split("[/?]")[0];
        StringBuilder meta = new StringBuilder();
        addMeta(meta, it.channel);
        if (s.getViewCount() >= 0) addMeta(meta, views(s.getViewCount()));
        addMeta(meta, s.getTextualUploadDate());
        it.meta = meta.toString();
        long d = s.getDuration();
        it.dur = d > 0 ? (d >= 3600 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d",
                d / 3600, d / 60 % 60, d % 60) : String.format(java.util.Locale.ROOT, "%d:%02d",
                d / 60, d % 60)) : "";
        it.thumb = "https://i.ytimg.com/vi/" + it.id + "/mqdefault.jpg";
        return it;
    }

    /** «1,2 млн просмотров», «345 тыс. просмотров», «17 просмотров». */
    static String views(long n) {
        return count(n, "просмотр", "просмотра", "просмотров");
    }

    /** Число с сокращением и словом в нужной форме: «1,2 млн подписчиков», «3 лайка». */
    static String count(long n, String one, String few, String many) {
        if (n >= 1_000_000_000L) return short1(n / 1e9) + " млрд " + many;
        if (n >= 1_000_000L) return short1(n / 1e6) + " млн " + many;
        if (n >= 10_000L) return (n / 1000) + " тыс. " + many;
        return n + " " + plural(n, one, few, many);
    }

    private static String short1(double x) {
        return (x >= 10 ? String.valueOf(Math.round(x))
                : String.format(java.util.Locale.ROOT, "%.1f", x)).replace(".0", "").replace('.', ',');
    }

    /** Русское множественное число: 1 просмотр, 2 просмотра, 5 просмотров. */
    static String plural(long n, String one, String few, String many) {
        long m10 = n % 10, m100 = n % 100;
        if (m10 == 1 && m100 != 11) return one;
        if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) return few;
        return many;
    }

    /** Длительность «1:02:03» / «12:34» в секундах; 0 — не разобрать (эфир, Shorts…). */
    static int seconds(String dur) {
        if (dur == null || dur.isEmpty()) return 0;
        int s = 0;
        for (String part : dur.trim().split(":")) {
            try {
                s = s * 60 + Integer.parseInt(part.trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return s;
    }

    /** Подпись для пустой ленты («Начните смотреть…» и т.п.). */
    private static String message(JSONObject root) {
        for (String k : new String[]{"feedNudgeRenderer", "backgroundPromoRenderer",
                "messageRenderer"}) {
            JSONObject m = Json.find(root, k);
            if (m == null) continue;
            String s = (Json.text(m.optJSONObject("title")) + "\n"
                    + Json.text(m.optJSONObject("subtitle")) + Json.text(m.optJSONObject("text")))
                    .trim();
            if (!s.isEmpty()) return s;
        }
        return null;
    }
}
