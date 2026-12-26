package lite.tube;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.DashManifestParser;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mp4.Mp4Extractor;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.services.youtube.ItagItem;
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper;
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Получение ссылок на потоки (NewPipeExtractor: расшифровка подписи и n-параметра)
 * и сборка источника для ExoPlayer: отдельные видео+аудио дорожки через
 * сгенерированный DASH-манифест (как в NewPipe), HLS — запасной вариант и для эфиров.
 * Детские видео NewPipe не получает — для них {@link #kids} (HLS от клиента YouTube Kids).
 */
@OptIn(markerClass = UnstableApi.class)
final class Streams {
    static final int BUFFER_BYTES = 20 * 1024 * 1024;
    static final int MIN_BUFFER_MS = 45_000;
    private static final long TTL = 60 * 60 * 1000L; // ссылки YouTube живут ~6 ч
    private static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(2, 2, 20,
            TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, "extract");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    static {
        EXEC.allowCoreThreadTimeOut(true); // без дела потоки не висят в памяти
    }
    private static final LinkedHashMap<String, Object[]> TASKS =
            new LinkedHashMap<String, Object[]>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object[]> e) {
                    if (size() <= 4) return false;
                    // Фокус уже ушёл с карточки, а её разбор ещё стоит в очереди — отменяем:
                    // слабому ТВ незачем тратить процессор и сеть на ненужное.
                    ((FutureTask<?>) e.getValue()[0]).cancel(false);
                    return true;
                }
            };

    private Streams() {}

    @SuppressWarnings("unchecked")
    private static synchronized FutureTask<StreamInfo> task(String id) {
        Object[] e = TASKS.get(id);
        if (e != null && System.currentTimeMillis() - (Long) e[1] < TTL
                && !((FutureTask<StreamInfo>) e[0]).isCancelled()) {
            return (FutureTask<StreamInfo>) e[0];
        }
        FutureTask<StreamInfo> t = new FutureTask<>(() -> StreamInfo.getInfo(
                ServiceList.YouTube, "https://www.youtube.com/watch?v=" + id));
        TASKS.put(id, new Object[]{t, System.currentTimeMillis()});
        EXEC.execute(t);
        return t;
    }

    /** Заранее разбирает видео, на котором задержался фокус, — старт будет мгновенным. */
    static void prefetch(String id) {
        task(id);
    }

    /** Разобрать видео заново, мимо кэша: свежие ссылки (и, возможно, другой сервер). */
    static StreamInfo refresh(String id) throws Exception {
        synchronized (Streams.class) {
            TASKS.remove(id);
        }
        return get(id);
    }

    static StreamInfo get(String id) throws Exception {
        try {
            return task(id).get();
        } catch (ExecutionException e) {
            synchronized (Streams.class) {
                TASKS.remove(id);
            }
            Throwable c = e.getCause();
            throw c instanceof Exception ? (Exception) c : e;
        }
    }

    /** Повторяем только короткий сетевой сбой, в том числе обрыв при установке TLS. */
    static boolean retryInfo(Throwable error, long elapsedMs) {
        if (elapsedMs >= 15_000) return false;
        for (Throwable c = error; c != null; c = c.getCause()) {
            if (c instanceof SocketException || c instanceof SocketTimeoutException
                    || c instanceof UnknownHostException || c instanceof EOFException) return true;
            if (c instanceof InterruptedIOException || c.getCause() == c) return false;
        }
        return false;
    }

    // ---------------- выбор дорожек ----------------

    static final class Choice {
        VideoStream video, muxed;
        AudioStream audio, aac;
        String hls = "", dash = "";
        boolean live;
        final TreeSet<Integer> heights = new TreeSet<>();
        /** Все дорожки, которые ТВ может показать, — для меню качества (выше — раньше). */
        final List<VideoStream> videos = new ArrayList<>();
        String label = "";
        /** Только HLS: запасной путь {@link #kids}, без StreamInfo — название и длина здесь. */
        boolean hlsOnly;
        String title = "";
        long durationSec;
    }

    // ---------------- запасной путь: клиент YouTube Kids ----------------

    private static final String KIDS_VER = "10.40.1";
    private static final String KIDS_UA = "com.google.ios.youtubekids/" + KIDS_VER
            + " (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";

    /**
     * Детские видео («Для детей») клиенты VISIONOS/ANDROID_VR, которыми пользуется NewPipe,
     * не отдают («Видео недоступно»). Приложение YouTube Kids для iOS отдаёт их — и вообще
     * любое видео — готовым HLS-потоком: без расшифровки подписи и без PoToken. Им же
     * подстраховываемся, если NewPipe не справился с видео по любой другой причине.
     */
    static Choice kids(String id) throws Exception {
        JSONObject client = Json.obj("clientName", "IOS_KIDS", "clientVersion", KIDS_VER,
                "deviceMake", "Apple", "deviceModel", "iPhone16,2",
                "osName", "iPhone", "osVersion", "18.3.2.22D82",
                "hl", App.lang(), "gl", App.country());
        JSONObject body = Json.obj("context", Json.obj("client", client), "videoId", id,
                "racyCheckOk", true, "contentCheckOk", true);
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", KIDS_UA);
        h.put("X-YouTube-Client-Name", "18");
        h.put("X-YouTube-Client-Version", KIDS_VER);
        Net.Resp r = Net.postJson("https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                body.toString(), h);
        JSONObject j = new JSONObject(r.body);
        JSONObject sd = Json.path(j, "streamingData");
        Choice c = new Choice();
        c.hls = sd.optString("hlsManifestUrl", "");
        if (c.hls.isEmpty()) {
            JSONObject ps = Json.path(j, "playabilityStatus");
            throw new IOException("YouTube Kids: " + ps.optString("status", "HTTP " + r.code)
                    + " " + ps.optString("reason"));
        }
        JSONObject vd = Json.path(j, "videoDetails");
        c.hlsOnly = true;
        c.live = vd.optBoolean("isLive");
        c.title = vd.optString("title");
        c.durationSec = vd.optLong("lengthSeconds");
        c.label = c.live ? "Эфир" : "HLS";
        // Высоты — для меню качества (в HLS те же H.264-варианты, что и в adaptiveFormats).
        JSONArray af = sd.optJSONArray("adaptiveFormats");
        for (int i = 0; af != null && i < af.length(); i++) {
            JSONObject f = af.optJSONObject(i);
            if (f != null && f.optString("mimeType").startsWith("video/mp4; codecs=\"avc1")
                    && f.optInt("height") > 0) {
                c.heights.add(f.optInt("height"));
            }
        }
        return c;
    }

    /**
     * Выбор дорожек.
     * @param pref кодек из настроек ({@link #AVC}, {@link #VP9}, {@link #AV1}): при равном
     *             разрешении берётся он, иначе H.264 → VP9 → AV1
     * @param itag конкретная дорожка, выбранная в меню (0 — автоматически)
     * @param skip кодеки, которые на этом ТВ уже не смогли декодироваться
     */
    static Choice choose(StreamInfo si, int maxH, String pref, int itag, Set<String> skip) {
        Choice c = new Choice();
        StreamType st = si.getStreamType();
        c.live = st == StreamType.LIVE_STREAM || st == StreamType.AUDIO_LIVE_STREAM;
        c.hls = si.getHlsUrl() == null ? "" : si.getHlsUrl();
        c.dash = si.getDashMpdUrl() == null ? "" : si.getDashMpdUrl();
        if (c.live) {
            c.label = "Эфир";
            return c;
        }
        for (VideoStream v : si.getVideoOnlyStreams()) {
            if (v.getItagItem() == null || !v.isUrl()
                    || v.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
            if (skip.contains(codecKey(v.getCodec())) || !canDecode(v)) continue;
            c.videos.add(v);
            c.heights.add(height(v));
        }
        // для меню: выше разрешение — раньше; внутри — больше кадров, затем H.264, VP9, AV1
        Collections.sort(c.videos, (a, b) -> {
            int d = height(b) - height(a);
            if (d == 0) d = b.getFps() - a.getFps();
            return d != 0 ? d : rank(a, null) - rank(b, null);
        });

        for (VideoStream v : c.videos) {
            if (v.getItag() == itag) c.video = v;
        }
        if (c.video == null) {
            for (VideoStream v : c.videos) {
                if (height(v) > maxH) continue;
                if (c.video == null || better(v, c.video, pref)) c.video = v;
            }
        }
        if (c.video == null) { // всё выше лимита — берём самое низкое
            for (VideoStream v : c.videos) {
                if (c.video == null || height(v) < height(c.video)) c.video = v;
            }
        }

        int bestScore = Integer.MIN_VALUE;
        for (AudioStream a : si.getAudioStreams()) {
            if (a.getItagItem() == null || !a.isUrl()
                    || a.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
            AudioTrackType tt = a.getAudioTrackType();
            if (tt == AudioTrackType.DESCRIPTIVE) continue;
            int score = (tt == null || tt == AudioTrackType.ORIGINAL ? 10000 : 0)
                    + (a.getCodec() != null && a.getCodec().startsWith("mp4a") ? 5000 : 0)
                    + Math.max(0, a.getAverageBitrate());
            if (score > bestScore) {
                bestScore = score;
                c.audio = a;
            }
        }

        if (c.video == null || c.audio == null) {
            c.video = null;
            c.audio = null;
            for (VideoStream v : si.getVideoStreams()) {
                if (!v.isUrl() || v.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
                if (height(v) > maxH && c.muxed != null) continue;
                if (c.muxed == null || height(v) > height(c.muxed)) c.muxed = v;
            }
        }

        if (c.video != null) {
            decoders();
            if (opusDecoder) {
                AudioStream opus = matchingOpus(c.audio, si.getAudioStreams());
                if (opus != null) {
                    c.aac = c.audio;
                    c.audio = opus;
                }
            }
            c.label = label(c.video);
        } else if (c.muxed != null) {
            c.label = height(c.muxed) + "p";
        } else if (!c.hls.isEmpty()) {
            c.label = "HLS";
        }
        return c;
    }

    private static boolean sameSoundtrack(AudioStream a, AudioStream b) {
        return a.getAudioTrackType() == b.getAudioTrackType()
                && Objects.equals(a.getAudioTrackId(), b.getAudioTrackId())
                && Objects.equals(a.getAudioLocale(), b.getAudioLocale());
    }

    /**
     * Иногда недоступен один и тот же диапазон AAC на всех узлах. У Opus свой файл
     * и индекс. Сохраняем исходную озвучку и не берём дорожку с меньшим битрейтом.
     */
    static AudioStream matchingOpus(AudioStream aac, List<AudioStream> tracks) {
        if (aac.getItagItem() == null || aac.getCodec() == null || !aac.getCodec().startsWith("mp4a")) {
            return null;
        }
        AudioStream best = null;
        for (AudioStream a : tracks) {
            if (a.getItagItem() == null || !a.isUrl() || !"opus".equals(a.getCodec())
                    || a.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP
                    || a.getAverageBitrate() < aac.getAverageBitrate()
                    || !sameSoundtrack(a, aac)
                    || a.getItagItem().getAudioChannels() < aac.getItagItem().getAudioChannels()) continue;
            if (best == null || a.getAverageBitrate() > best.getAverageBitrate()) best = a;
        }
        return best;
    }

    /** Сначала пробуем другой кодек того же разрешения. Если он потребует больше
     * трафика и в буфер не поместится обычный запас, ищем более лёгкую дорожку. */
    static VideoStream alternative(Choice c, boolean hls) {
        if (c.video == null || c.audio == null) return null;
        String current = hls ? AVC : codecKey(c.video.getCodec());
        int maxHeight = height(c.video);
        double rate = mbps(c.video);
        double bufferRate = BUFFER_BYTES * 8.0 / (1000 * MIN_BUFFER_MS);
        VideoStream lower = null;
        for (VideoStream v : c.videos) {
            int h = height(v);
            if (h > maxHeight) continue;
            double candidate = mbps(v);
            if (h == maxHeight) {
                if (current.equals(codecKey(v.getCodec()))) continue;
                if (rate > 0 && candidate > rate && candidate > bufferRate) continue;
                return v;
            }
            if (candidate > 0 && candidate < rate && (lower == null || h > height(lower)
                    || (h == height(lower) && candidate < mbps(lower)))) lower = v;
        }
        return lower;
    }

    private static boolean better(VideoStream a, VideoStream b, String pref) {
        int ha = height(a), hb = height(b);
        if (ha != hb) return ha > hb;
        int ca = rank(a, pref), cb = rank(b, pref);
        if (ca != cb) return ca < cb;
        return a.getFps() > b.getFps();
    }

    /** Порядок кодеков: сначала выбранный в настройках, затем H.264, VP9, AV1. */
    private static int rank(VideoStream v, String pref) {
        String k = codecKey(v.getCodec());
        if (k != null && k.equals(pref)) return 0;
        return AVC.equals(k) ? 1 : VP9.equals(k) ? 2 : 3;
    }

    /** «1080p60 · VP9 · 2,1 Мбит/с» — для меню качества и строки состояния. */
    static String label(VideoStream v) {
        StringBuilder sb = new StringBuilder().append(height(v)).append('p');
        if (v.getFps() > 30) sb.append(v.getFps());
        sb.append(" · ").append(codecName(codecKey(v.getCodec())));
        double mbps = mbps(v);
        if (mbps >= 1) sb.append(String.format(RU, " · %.1f Мбит/с", mbps));
        else if (mbps > 0) sb.append(" · ").append(Math.round(mbps * 1000)).append(" кбит/с");
        return sb.toString();
    }

    private static final Locale RU = Locale.forLanguageTag("ru");

    /**
     * Средний битрейт дорожки, Мбит/с: размер файла / длительность. Именно он решает,
     * сколько уйдёт трафика и сколько займёт буфер. Если размер неизвестен — пиковый.
     */
    static double mbps(VideoStream v) {
        ItagItem it = v.getItagItem();
        if (it != null && it.getContentLength() > 0 && it.getApproxDurationMs() > 0) {
            return it.getContentLength() * 8.0 / it.getApproxDurationMs() / 1000.0;
        }
        return v.getBitrate() > 0 ? v.getBitrate() / 1e6 : 0;
    }

    static int height(VideoStream v) {
        if (v.getHeight() > 0) return v.getHeight();
        String r = v.getResolution();
        int i = 0;
        while (r != null && i < r.length() && Character.isDigit(r.charAt(i))) i++;
        try {
            return Integer.parseInt(r.substring(0, i));
        } catch (Exception e) {
            return 0;
        }
    }

    // ---------------- кодеки ----------------

    /** Ключи кодеков — они же значения настройки «Кодек». */
    static final String AVC = "avc", VP9 = "vp9", AV1 = "av1";

    static String codecKey(String codec) {
        String c = codec == null ? "" : codec.toLowerCase(Locale.ROOT);
        if (c.startsWith("avc")) return AVC;
        if (c.startsWith("vp9") || c.startsWith("vp09")) return VP9;
        if (c.startsWith("av01")) return AV1;
        return "";
    }

    static String codecName(String key) {
        return AVC.equals(key) ? "H.264" : VP9.equals(key) ? "VP9" : AV1.equals(key) ? "AV1" : "?";
    }

    /** Аппаратные декодеры VP9 и AV1 этого ТВ (ищутся один раз). */
    private static Map<String, List<MediaCodecInfo.VideoCapabilities>> hw;
    private static boolean opusDecoder;

    /** Есть ли у ТВ аппаратный декодер этого кодека. H.264 есть всегда. */
    static boolean hasDecoder(String key) {
        return AVC.equals(key) || decoders().containsKey(key);
    }

    /**
     * Сможет ли ТВ показать дорожку: H.264 — всегда; VP9 и AV1 — только 8 бит (не HDR) и
     * если аппаратный декодер тянет такое разрешение и частоту кадров. Программно слабый
     * ТВ их не вытянет, поэтому таких дорожек нет ни в меню, ни в автовыборе.
     */
    static boolean canDecode(VideoStream v) {
        String codec = v.getCodec() == null ? "" : v.getCodec().toLowerCase(Locale.ROOT);
        String key = codecKey(codec);
        if (AVC.equals(key)) return true;
        if (codec.startsWith("vp09.") && !codec.startsWith("vp09.00")) return false; // 10 бит
        if (AV1.equals(key)) {
            String[] p = codec.split("\\.");
            if (p.length > 3 && !"08".equals(p[3])) return false; // 10 бит
        }
        List<MediaCodecInfo.VideoCapabilities> caps = decoders().get(key);
        if (caps == null) return false;
        int h = height(v), w = v.getWidth() > 0 ? v.getWidth() : h * 16 / 9;
        int fps = v.getFps() > 0 ? v.getFps() : 30;
        for (MediaCodecInfo.VideoCapabilities vc : caps) {
            try {
                if (vc.areSizeAndRateSupported(w, h, fps)) return true;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private static synchronized Map<String, List<MediaCodecInfo.VideoCapabilities>> decoders() {
        if (hw != null) return hw;
        Map<String, List<MediaCodecInfo.VideoCapabilities>> m = new HashMap<>();
        try {
            for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (i.isEncoder()) continue;
                boolean videoHw = hardware(i);
                for (String type : i.getSupportedTypes()) {
                    if ("audio/opus".equalsIgnoreCase(type)) opusDecoder = true;
                    if (!videoHw) continue;
                    String key = "video/x-vnd.on2.vp9".equalsIgnoreCase(type) ? VP9
                            : "video/av01".equalsIgnoreCase(type) ? AV1 : null;
                    if (key == null) continue;
                    try {
                        MediaCodecInfo.VideoCapabilities vc =
                                i.getCapabilitiesForType(type).getVideoCapabilities();
                        if (vc != null) m.computeIfAbsent(key, k -> new ArrayList<>()).add(vc);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        hw = m;
        return m;
    }

    private static boolean hardware(MediaCodecInfo i) {
        if (Build.VERSION.SDK_INT >= 29) return !i.isSoftwareOnly();
        String n = i.getName().toLowerCase(Locale.ROOT);
        return !n.startsWith("omx.google.") && !n.startsWith("c2.android.")
                && !n.startsWith("c2.google.") && !n.contains(".sw.");
    }

    // ---------------- источники ExoPlayer ----------------

    private static final int MEDIA_RETRIES = 17;

    /**
     * При запуске даём сети несколько коротких повторов. Во время просмотра не прерываем
     * дозагрузку раньше времени: пока есть буфер, плеер может продолжать показ.
     * Если даже свежая ссылка вернула 403/404/410, передаём ошибку плееру.
     */
    static final LoadErrorHandlingPolicy RETRY = new DefaultLoadErrorHandlingPolicy(4) {
        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            // Иначе при пустом буфере Media3 отдаст ошибку после четвёртого повтора,
            // даже если getRetryDelayMsFor уже запланировал следующую попытку.
            return dataType == C.DATA_TYPE_MEDIA ? MEDIA_RETRIES
                    : super.getMinimumLoadableRetryCount(dataType);
        }

        @Override
        public FallbackSelection getFallbackSelectionFor(FallbackOptions options, LoadErrorInfo info) {
            // Сначала пробуем догрузить оборванный фрагмент. Если несколько попыток
            // подряд не помогли, Media3 может взять тот же фрагмент HLS в другом
            // качестве. При потере связи не перебираем все качества подряд.
            int track = info.mediaLoadData.trackType;
            boolean stalled = info.loadEventInfo.bytesLoaded == 0
                    ? info.loadEventInfo.loadDurationMs >= 6000
                    : info.errorCount >= 2 && info.loadEventInfo.loadDurationMs >= 12_000;
            if (stalled && (info.exception instanceof HostFailover.AllHostsFailed
                    || HostFailover.interruptedRead(info.exception))
                    && info.mediaLoadData.dataType == C.DATA_TYPE_MEDIA
                    && (track == C.TRACK_TYPE_VIDEO || track == C.TRACK_TYPE_DEFAULT)
                    && options.numberOfExcludedTracks == 0
                    && options.isFallbackAvailable(FALLBACK_TYPE_TRACK)) {
                return new FallbackSelection(FALLBACK_TYPE_TRACK, 60_000);
            }
            return super.getFallbackSelectionFor(options, info);
        }

        @Override
        public long getRetryDelayMsFor(LoadErrorInfo info) {
            if (HostFailover.linkRejected(info.exception)) return C.TIME_UNSET;
            HostFailover.AllHostsFailed failure = info.exception instanceof HostFailover.AllHostsFailed
                    ? (HostFailover.AllHostsFailed) info.exception : null;
            // Один и тот же фрагмент может то обрываться при чтении, то не открываться.
            // У этих сбоев общий лимит, иначе пятый обрыв прекратит дозагрузку ещё до
            // того, как закончится буфер.
            boolean partial = info.loadEventInfo.bytesLoaded > 0
                    && HostFailover.interruptedRead(info.exception);
            if (info.mediaLoadData.dataType == C.DATA_TYPE_MEDIA && info.mediaLoadData.mediaStartTimeMs > 0
                    && (partial || (failure != null && failure.hadMedia))) {
                if (info.errorCount > MEDIA_RETRIES || info.loadEventInfo.loadDurationMs >= MIN_BUFFER_MS) {
                    return C.TIME_UNSET;
                }
                return Math.min(600L * info.errorCount, 3000L);
            }
            if (failure != null) {
                // Пока другой поток получает данные, не сбрасываем уже загруженный буфер.
                if (failure.recentlyWorked && info.errorCount == 1) return 400;
                // Без Wi-Fi все узлы могут отказать мгновенно. Даём сети время вернуться
                // (0,8 + 1,6 + 2,4 + 3,2 с), но не ждём заново после долгих таймаутов.
                if (info.errorCount > 4 || info.loadEventInfo.loadDurationMs >= 8000) {
                    return C.TIME_UNSET;
                }
                return 800L * info.errorCount;
            }
            if (info.errorCount > 4) return C.TIME_UNSET;
            long d = super.getRetryDelayMsFor(info);
            return d == C.TIME_UNSET ? d : Math.min(400L * info.errorCount, 2000L);
        }
    };

    private static final byte[] POST_BODY = {0x78, 0};
    private static final AtomicInteger RN = new AtomicInteger(1);
    private static DataSource.Factory plainFactory;

    /**
     * HTTP к googlevideo.com так же, как делает NewPipe: POST, правильный User-Agent для
     * клиента, выдавшего ссылку, и (для DASH) диапазон в параметре &range= вместо заголовка.
     */
    private static DataSource.Factory factory(HostFailover.Refresh refresh) {
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(null)
                // За время воспроизведения буфера должны успеть ответить несколько узлов.
                .setConnectTimeoutMs(4000)
                .setReadTimeoutMs(4500)
                .setAllowCrossProtocolRedirects(true)
                .setKeepPostFor302Redirects(true);
        return videoFactory(http, refresh);
    }

    static DataSource.Factory videoFactory(DataSource.Factory http, HostFailover.Refresh refresh) {
        boolean dash = refresh != null;
        DataSource.Factory resolved = new ResolvingDataSource.Factory(http, spec -> {
            Uri u = spec.uri;
            String host = u.getHost();
            if (host == null || !host.endsWith(".googlevideo.com")) return spec;
            String url = u.toString();
            DataSpec.Builder b = spec.buildUpon();
            String path = u.getPath();
            if (dash && path != null && path.startsWith("/videoplayback") && u.getQuery() != null) {
                if (!url.contains("&rn=")) url += "&rn=" + RN.getAndIncrement();
                if (spec.position != 0 || spec.length != C.LENGTH_UNSET) {
                    url += "&range=" + spec.position + "-" + (spec.length != C.LENGTH_UNSET
                            ? String.valueOf(spec.position + spec.length - 1) : "");
                    b.setPosition(0).setLength(C.LENGTH_UNSET);
                }
            }
            Map<String, String> h = new HashMap<>(spec.httpRequestHeaders);
            if (YoutubeParsingHelper.isWebStreamingUrl(url)) {
                h.put("Origin", "https://www.youtube.com");
                h.put("Referer", "https://www.youtube.com/");
                h.put("Sec-Fetch-Dest", "empty");
                h.put("Sec-Fetch-Mode", "cors");
                h.put("Sec-Fetch-Site", "cross-site");
            }
            h.put("User-Agent", YoutubeParsingHelper.isVisionOsStreamingUrl(url)
                    ? YoutubeParsingHelper.getVisionOsUserAgent(null) : Net.UA_WEB);
            return b.setUri(Uri.parse(url))
                    .setHttpRequestHeaders(h)
                    .setHttpMethod(DataSpec.HTTP_METHOD_POST)
                    .setHttpBody(POST_BODY)
                    .build();
        });
        // До переноса диапазона DASH в URL видны исходные позиция и длина фрагмента.
        return () -> new HostFailover(resolved.createDataSource(), refresh);
    }

    private static synchronized DataSource.Factory plain() {
        if (plainFactory == null) plainFactory = factory(null);
        return plainFactory;
    }

    /** YouTube отдаёт цельные файлы только в MP4 — остальные форматы в APK не нужны. */
    private static final ExtractorsFactory MP4 = () -> new Extractor[]{new Mp4Extractor()};

    /** Источник для цельного файла; он же — фабрика по умолчанию для ExoPlayer. */
    static MediaSource.Factory progressive() {
        return new ProgressiveMediaSource.Factory(plain(), MP4).setLoadErrorHandlingPolicy(RETRY);
    }

    static MediaSource hls(String url) {
        return new HlsMediaSource.Factory(plain()).setLoadErrorHandlingPolicy(RETRY)
                .createMediaSource(MediaItem.fromUri(url));
    }

    static MediaSource build(Choice c, long durationSec, String id) throws Exception {
        if (c.live) {
            if (!c.hls.isEmpty()) return hls(c.hls);
            if (!c.dash.isEmpty()) {
                return new DashMediaSource.Factory(plain()).setLoadErrorHandlingPolicy(RETRY)
                        .createMediaSource(MediaItem.fromUri(c.dash));
            }
            throw new IllegalStateException("Нет потока для эфира");
        }
        if (c.video != null && c.audio != null) {
            DashLinks links = new DashLinks(id);
            return new MergingMediaSource(dashOf(c.video, durationSec, links),
                    dashOf(c.audio, durationSec, links));
        }
        if (c.muxed != null) {
            return progressive().createMediaSource(MediaItem.fromUri(c.muxed.getContent()));
        }
        if (!c.hls.isEmpty()) return hls(c.hls);
        throw new IllegalStateException("Нет доступных потоков");
    }

    private static MediaSource dashOf(Stream track, long durationSec, DashLinks links) throws Exception {
        String url = track.getContent();
        String mpd = YoutubeProgressiveDashManifestCreator
                .fromProgressiveStreamingUrl(url, track.getItagItem(), durationSec);
        Uri uri = Uri.parse(url);
        DashManifest m = new DashManifestParser().parse(uri,
                new ByteArrayInputStream(mpd.getBytes(StandardCharsets.UTF_8)));
        return new DashMediaSource.Factory(factory(() -> links.refresh(track)))
                .setLoadErrorHandlingPolicy(RETRY)
                .createMediaSource(m, new MediaItem.Builder().setUri(uri).build());
    }

    /** Старый индекс DASH можно использовать только для того же файла и той же озвучки. */
    static boolean sameDashFile(Stream original, Stream track) {
        if (original instanceof AudioStream && (!(track instanceof AudioStream)
                || !sameSoundtrack((AudioStream) original, (AudioStream) track))) return false;
        ItagItem old = original.getItagItem(), it = track.getItagItem();
        return old != null && it != null && it.id == old.id && track.isUrl()
                && track.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP
                && old.getContentLength() > 0 && it.getContentLength() == old.getContentLength()
                && it.getLastModified() == old.getLastModified()
                && it.getInitStart() == old.getInitStart() && it.getInitEnd() == old.getInitEnd()
                && it.getIndexStart() == old.getIndexStart() && it.getIndexEnd() == old.getIndexEnd()
                && Objects.equals(it.getCodec(), old.getCodec())
                && Objects.equals(it.getAudioTrackId(), old.getAudioTrackId());
    }

    /** Один запрос к YouTube на обе дорожки. Ожидание только в потоке загрузчика Media3. */
    private static final class DashLinks {
        private final String id;
        private FutureTask<StreamInfo> update;
        private long started;

        DashLinks(String id) { this.id = id; }

        private synchronized FutureTask<StreamInfo> latest() {
            long now = SystemClock.elapsedRealtime();
            if (update == null || now - started >= 30_000) {
                synchronized (Streams.class) {
                    TASKS.remove(id);
                    update = task(id);
                }
                started = now;
            }
            return update;
        }

        Uri refresh(Stream original) throws InterruptedIOException {
            try {
                StreamInfo info = latest().get(6, TimeUnit.SECONDS);
                List<? extends Stream> tracks = original instanceof AudioStream
                        ? info.getAudioStreams() : info.getVideoOnlyStreams();
                for (Stream track : tracks) {
                    if (sameDashFile(original, track)) return Uri.parse(track.getContent());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            } catch (Exception ignored) {
                // Обычное восстановление плеером с пересборкой манифеста остаётся доступным.
            }
            return null;
        }
    }
}
