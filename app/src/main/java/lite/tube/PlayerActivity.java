package lite.tube;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.text.Html;
import android.view.Display;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.source.MediaSource;

import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.stream.Description;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamSegment;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@OptIn(markerClass = UnstableApi.class)
public final class PlayerActivity extends Activity implements Player.Listener {
    static final String EXTRA_ID = "id", EXTRA_TITLE = "title";
    /** Следующие видео плейлиста (id и названия) — для автовоспроизведения. */
    static final String EXTRA_QUEUE = "queue", EXTRA_QUEUE_TITLES = "queue_titles";
    /** Запущено автоматически после предыдущего видео — показать название. */
    private static final String EXTRA_AUTO = "auto";
    /** Видео из раздела «Детям» — сразу поток YouTube Kids, без попытки через NewPipe. */
    static final String EXTRA_KIDS = "kids";
    private static final float[] SPEEDS = {0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f};

    private ExoPlayer player;
    private AspectFrame frame;
    private View osd, spinner;
    private TextView title, time, remaining, chapter, playHint, info, toast, error;
    private SegBar bar;
    private TextView subView, meta, clock;
    private java.text.DateFormat timeFmt;
    private long shownSecond = -1, shownMinute = -1;
    private final Date clockTime = new Date();

    /** Субтитры: дорожки этого видео, выбранная и уже разобранная. */
    private List<Subs.Track> subTracks = Collections.emptyList();
    private Subs.Track subTrack;
    private Subs subs;
    private String shownSub;
    /** Главы: начало (мс) и название. */
    private long[] chapterAt = new long[0];
    private String[] chapterName = new String[0];
    /** Похожие видео — для меню и автовоспроизведения. */
    private final ArrayList<Yt.Item> related = new ArrayList<>();
    /** Видео, уже сыгранные подряд: автовоспроизведение не пойдёт по кругу. */
    private ArrayList<String> played;
    private static final String EXTRA_PLAYED = "played";
    /**
     * Таймер сна — общий для цепочки видео (плейлист, автовоспроизведение): момент остановки
     * по elapsedRealtime (0 — нет) или «после этого видео». Выход из плеера его сбрасывает.
     */
    private static long sleepAt;
    private static boolean sleepAfterThis, sleepWarned;
    private boolean chaining;
    /** Режим экрана, выбранный под частоту кадров: следующее видео цепочки берёт его сразу. */
    private static int afrMode;

    private static final String TAG = "LiteTube";

    private String id;
    private StreamInfo si;
    /** Запасной путь (детские видео): готовый HLS от YouTube Kids, si при этом null. */
    private Streams.Choice kids;
    private boolean kidsFirst;
    private Streams.Choice choice;
    private int maxHeight;
    /** Дорожка, выбранная в меню качества (0 — автоматически). */
    private int itag;
    /** Кодеки, которые на этом ТВ не смогли декодироваться, — больше их не берём. */
    private final Set<String> broken = new HashSet<>();
    private boolean useHls, triedHls, triedAlternative, useAac, released;
    /** Автоповторы после ошибки: сколько раз подряд перезапускали поток, обновляли ли ссылки. */
    private int retries;
    private boolean refreshed, loadingInfo;
    private Runnable retryInfo;
    private final Runnable resetRetries = () -> {
        retries = 0;
        refreshed = false;
        triedHls = useHls;
    };
    private final Runnable retry = () -> {
        if (player != null && !released) player.prepare(); // тот же поток с той же позиции
    };
    private List<SponsorBlock.Segment> segs = Collections.emptyList();
    private SponsorBlock.Segment lastSkipped;
    private long lastSkipAt;
    private boolean muted;
    private Tracking tracking;
    private ArrayList<String> queue, queueTitles;
    /** С какой позиции продолжили (0 — с начала) — для подсказки «▼ — с начала». */
    private long resumedAt;

    private final Runnable hideOsd = () -> {
        if (player != null && player.isPlaying()) osd.setVisibility(View.GONE);
    };
    private final Runnable hideToast = () -> toast.setVisibility(View.GONE);
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (player == null) return;
            long pos = player.getCurrentPosition();
            if (player.getPlaybackState() == Player.STATE_READY && player.getPlayWhenReady()) {
                sponsor(pos);
                if (tracking != null) tracking.progress(pos, false);
                nearEnd(pos);
                checkSleep();
                if (player == null) return; // таймер сна закрыл плеер
            }
            if (subs != null || shownSub != null) showSub(pos);
            if (osd.getVisibility() == View.VISIBLE) updateOsd();
            App.ui.postDelayed(this, 250);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_player);
        frame = findViewById(R.id.frame);
        osd = findViewById(R.id.osd);
        spinner = findViewById(R.id.spinner);
        title = findViewById(R.id.title);
        time = findViewById(R.id.time);
        remaining = findViewById(R.id.remaining);
        chapter = findViewById(R.id.chapter);
        playHint = findViewById(R.id.play_hint);
        info = findViewById(R.id.info);
        toast = findViewById(R.id.toast);
        error = findViewById(R.id.error);
        bar = findViewById(R.id.bar);
        subView = findViewById(R.id.subs);
        subView.setTextSize(App.subsSize());
        meta = findViewById(R.id.meta);
        clock = findViewById(R.id.clock);
        timeFmt = android.text.format.DateFormat.getTimeFormat(this);

        id = getIntent().getStringExtra(EXTRA_ID);
        kidsFirst = getIntent().getBooleanExtra(EXTRA_KIDS, false);
        String t = getIntent().getStringExtra(EXTRA_TITLE);
        title.setText(t == null ? "" : t);
        maxHeight = App.maxHeight();
        queue = getIntent().getStringArrayListExtra(EXTRA_QUEUE);
        queueTitles = getIntent().getStringArrayListExtra(EXTRA_QUEUE_TITLES);
        if (queueTitles == null || queue == null || queueTitles.size() != queue.size()) {
            queueTitles = null;
        }
        played = getIntent().getStringArrayListExtra(EXTRA_PLAYED);
        if (played == null) played = new ArrayList<>();
        if (getIntent().getBooleanExtra(EXTRA_AUTO, false) && t != null && !t.isEmpty()) {
            toast("▶ " + t, 4000);
        }

        // Пополняем запас раньше, чтобы успеть сменить сервер до остановки картинки.
        // Целевой размер прежний: на слабых ТВ мало оперативной памяти.
        DefaultLoadControl lc = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(Streams.MIN_BUFFER_MS, 55000, 1500, 3000)
                .setTargetBufferBytes(Streams.BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build();
        // Только видео и звук: субтитров, картинок и метаданных в приложении нет, а их
        // декодеры занимали бы место в APK и в памяти.
        RenderersFactory renderers = (handler, videoListener, audioListener, text, meta) ->
                new Renderer[]{
                        new MediaCodecVideoRenderer(this, MediaCodecSelector.DEFAULT, 5000,
                                true, handler, videoListener, 50),
                        new MediaCodecAudioRenderer(this, MediaCodecSelector.DEFAULT, true,
                                handler, audioListener, new DefaultAudioSink.Builder(this).build())
                };
        player = new ExoPlayer.Builder(this, renderers, Streams.progressive())
                .setLoadControl(lc)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(), true)
                .build();
        player.setVideoSurfaceView((SurfaceView) findViewById(R.id.surface));
        player.addListener(this);
        // автопереход к следующему видео — экран остаётся в той же частоте, без пересинхронизации
        if (App.afr() && afrMode != 0 && getIntent().getBooleanExtra(EXTRA_AUTO, false)) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = afrMode;
            getWindow().setAttributes(lp);
        }
        float sp0 = App.speed();
        if (sp0 != 1f) player.setPlaybackParameters(new PlaybackParameters(sp0));

        resumedAt = Resume.get(id);
        loadInfo(false, resumedAt);
        final String vid = id;
        App.bg.execute(() -> {
            List<SponsorBlock.Segment> s = SponsorBlock.fetch(vid);
            App.ui.post(() -> {
                segs = s;
                bar.setSegments(s);
                updateInfo();
            });
        });
        if (Auth.loggedIn() && App.sendHistory()) {
            tracking = new Tracking(id);
            tracking.start();
        }
    }

    /** Получить ссылки на потоки (fresh — мимо кэша) и запустить с позиции pos. */
    private void loadInfo(boolean fresh, long pos) {
        loadInfo(fresh, pos, true);
    }

    private void loadInfo(boolean fresh, long pos, boolean allowRetry) {
        if (loadingInfo || released) return;
        cancelInfoRetry();
        loadingInfo = true;
        long start = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        error.setVisibility(View.GONE);
        spinner.setVisibility(View.VISIBLE);
        final String vid = id;
        App.bg.execute(() -> {
            Streams.hasDecoder(Streams.VP9); // список декодеров ТВ — заранее, не в UI-потоке
            StreamInfo info = null;
            Streams.Choice k = null;
            Exception err = null;
            if (kidsFirst) {
                try {
                    k = Streams.kids(vid);
                } catch (Exception e) {
                    Log.i(TAG, "YouTube Kids: " + message(e) + " — пробую NewPipe");
                }
            }
            if (k == null) try {
                info = fresh ? Streams.refresh(vid) : Streams.get(vid);
            } catch (Exception e) {
                // Детские видео NewPipe не получает — берём HLS у клиента YouTube Kids.
                try {
                    k = Streams.kids(vid);
                    Log.i(TAG, "YouTube Kids HLS вместо NewPipe: " + message(e));
                } catch (Exception e2) {
                    Log.i(TAG, "YouTube Kids: " + message(e2));
                    err = e;
                }
            }
            final StreamInfo fi = info;
            final Streams.Choice fk = k;
            final Exception fe = err;
            App.ui.post(() -> {
                loadingInfo = false;
                if (released) return;
                if (fe != null) {
                    if (allowRetry && Streams.retryInfo(fe, SystemClock.elapsedRealtime() - start)) {
                        toast("Сбой сети — повторяю загрузку видео…", 2500);
                        retryInfo = () -> loadInfo(true, pos, false);
                        App.ui.postDelayed(retryInfo, 2000);
                        return;
                    }
                    fail("Не удалось получить видео:\n" + message(fe));
                    return;
                }
                si = fi;
                kids = fk;
                if (fk != null) {
                    useHls = triedHls = true; // других потоков у этого пути нет
                    if (!fk.title.isEmpty()) title.setText(fk.title);
                } else {
                    title.setText(fi.getName());
                }
                onInfo();
                play(pos);
            });
        });
    }

    private void cancelInfoRetry() {
        if (retryInfo != null) App.ui.removeCallbacks(retryInfo);
        retryInfo = null;
    }

    private void play(long positionMs) {
        if ((si == null && kids == null) || released) return;
        cancelInfoRetry();
        App.ui.removeCallbacks(retry);
        error.setVisibility(View.GONE);
        try {
            choice = si != null ? Streams.choose(si, maxHeight, App.codec(), itag, broken) : kids;
            if (useAac && choice.aac != null) choice.audio = choice.aac;
            MediaSource src;
            if (useHls && !choice.hls.isEmpty()) {
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .setMaxVideoSize(Integer.MAX_VALUE, maxHeight)
                        .setPreferredVideoMimeType(MimeTypes.VIDEO_H264)
                        .build());
                src = Streams.hls(choice.hls);
            } else {
                src = Streams.build(choice, si != null ? si.getDuration() : choice.durationSec, id);
            }
            spinner.setVisibility(View.VISIBLE);
            player.setMediaSource(src, choice.live ? C.TIME_UNSET : positionMs);
            player.prepare();
            player.play();
            updateInfo();
        } catch (Exception e) {
            if (!useHls && !triedHls && choice != null && !choice.hls.isEmpty()) {
                useHls = triedHls = true;
                play(positionMs);
            } else {
                fail("Не удалось запустить видео:\n" + message(e));
            }
        }
    }

    private void fail(String msg) {
        if (released) return;
        // После последнего повтора разрешаем штатный таймер сна телевизора.
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        spinner.setVisibility(View.GONE);
        osd.setVisibility(View.GONE);
        error.setText(msg + "\n\nOK — попробовать ещё раз   •   Назад — к списку"
                + (queue != null && !queue.isEmpty() ? "   •   ⏭ — следующее видео" : ""));
        error.setVisibility(View.VISIBLE);
    }

    /** Повтор по кнопке OK на экране ошибки: всё с начала, со свежими ссылками. */
    private void manualRetry() {
        long pos = player.getCurrentPosition();
        if (pos <= 0) pos = Resume.get(id);
        retries = 0;
        refreshed = true;
        triedHls = false;
        useHls = false;
        if (triedAlternative) itag = 0;
        triedAlternative = false;
        loadInfo(true, pos);
    }

    private static String message(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        String m = c.getMessage();
        return c.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    // ---------------- события плеера ----------------

    @Override
    public void onPlaybackStateChanged(int state) {
        shownSecond = -1;
        spinner.setVisibility(state == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
        if (state == Player.STATE_READY) {
            if (resumedAt > 0 && !resumeHinted) {
                resumeHinted = true;
                toast("Продолжаем с " + fmt(resumedAt) + "   ▼ — смотреть с начала", 4500);
            }
        }
        if (state == Player.STATE_ENDED) {
            Resume.put(id, 0, 0);
            if (tracking != null) tracking.progress(player.getDuration(), true);
            boolean stop = sleepAfterThis; // таймер сна «после этого видео»
            sleepAfterThis = false;
            // не изнутри обработчика плеера: playNext его освобождает
            App.ui.post(() -> {
                if (released) return;
                if (stop) {
                    finish();
                } else if (!playNext()) {
                    finish();
                }
            });
        }
    }

    // ---------------- плейлист: следующее видео ----------------

    private boolean resumeHinted, nextHinted, nextPrefetched;

    /** За 40 с до конца — заранее разобрать следующее видео, за 10 с — показать, что дальше. */
    private void nearEnd(long pos) {
        if (queue == null || queue.isEmpty()) return;
        long dur = player.getDuration();
        if (dur == C.TIME_UNSET || dur <= 0) return;
        if (!nextPrefetched && dur - pos < 40000) {
            nextPrefetched = true;
            Streams.prefetch(queue.get(0));
        }
        if (!nextHinted && dur - pos < 10000) {
            nextHinted = true;
            toast("Далее: " + nextTitle(), 8000);
        }
    }

    private String nextTitle() {
        return queueTitles != null && !queueTitles.isEmpty() ? queueTitles.get(0) : "следующее видео";
    }

    /** Следующее видео плейлиста: новый экран плеера, этот закрывается (позиция сохранена). */
    private boolean playNext() {
        if (queue == null || queue.isEmpty()) return false;
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra(EXTRA_ID, queue.get(0));
        i.putExtra(EXTRA_TITLE, queueTitles != null ? queueTitles.get(0) : "");
        i.putStringArrayListExtra(EXTRA_QUEUE, new ArrayList<>(queue.subList(1, queue.size())));
        if (queueTitles != null) {
            i.putStringArrayListExtra(EXTRA_QUEUE_TITLES,
                    new ArrayList<>(queueTitles.subList(1, queueTitles.size())));
        }
        i.putExtra(EXTRA_AUTO, true);
        i.putExtra(EXTRA_KIDS, getIntent().getBooleanExtra(EXTRA_KIDS, false));
        ArrayList<String> pl = new ArrayList<>(played);
        pl.add(id);
        while (pl.size() > 50) pl.remove(0);
        i.putStringArrayListExtra(EXTRA_PLAYED, pl);
        chaining = true; // таймер сна продолжает считать в следующем видео
        release(); // декодер и буфер — освободить до того, как следующий плеер их займёт
        startActivity(i);
        overridePendingTransition(0, 0);
        finish();
        return true;
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        // Краткий выход из буферизации между обрывами не должен обнулять все повторы.
        App.ui.removeCallbacks(resetRetries);
        if (isPlaying) App.ui.postDelayed(resetRetries, 15_000);
        if (!isPlaying && player.getPlaybackState() == Player.STATE_READY) showOsd(false);
        else if (isPlaying) scheduleHideOsd();
    }

    @Override
    public void onVideoSizeChanged(VideoSize vs) {
        if (vs.width > 0 && vs.height > 0) {
            frame.setAspect(vs.width * vs.pixelWidthHeightRatio / vs.height);
        }
    }

    /** Пробуем восстановить отдельную дорожку, соединение или ссылки с текущей позиции. */
    @Override
    public void onPlayerError(PlaybackException e) {
        if (released) return;
        long pos = player.getCurrentPosition();
        int code = e.errorCode;
        boolean network = code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || code == PlaybackException.ERROR_CODE_TIMEOUT;
        boolean decoder = code >= PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                && code <= PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED;
        // Если все узлы недоступны с самого начала, нужны другие ссылки. При потере
        // сети во время просмотра сначала пробуем продолжить с уже известными адресами.
        HostFailover.AllHostsFailed allDown = null;
        boolean rejected = false;
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (HostFailover.linkRejected(cause)) rejected = true;
            if (cause instanceof HostFailover.AllHostsFailed) {
                allDown = (HostFailover.AllHostsFailed) cause;
                break;
            }
        }
        boolean disconnected = code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED;
        boolean reconnect = disconnected && allDown != null && !refreshed
                && (allDown.hadMedia || retries > 0);
        if (network && retries < 2 && (allDown == null || reconnect)) {
            retries++;
            toast("Сбой сети — повтор " + retries + " из 2…", 2500);
            spinner.setVisibility(View.VISIBLE);
            App.ui.removeCallbacks(retry);
            App.ui.postDelayed(retry, 1000L * retries);
            return;
        }
        Format format = e instanceof ExoPlaybackException ? ((ExoPlaybackException) e).rendererFormat : null;
        boolean audioDecoder = decoder && format != null && MimeTypes.isAudio(format.sampleMimeType);
        if (!reconnect && tryOtherTrack(pos, allDown, audioDecoder)) return;
        // Декодер ТВ не справился с VP9/AV1 — до выхода из этого видео берём другие кодеки.
        String failed = !useHls && choice != null && choice.video != null
                ? Streams.codecKey(choice.video.getCodec()) : Streams.AVC;
        if (decoder && !audioDecoder && !Streams.AVC.equals(failed)) {
            broken.add(failed);
            itag = 0;
            toast(Streams.codecName(failed) + " не воспроизводится — переключаюсь на H.264", 3000);
            play(pos);
            return;
        }
        // Если DASH уже запросил свежую ссылку, второй раз делать это перед HLS незачем.
        if (!useHls && !triedHls && choice != null && !choice.hls.isEmpty()
                && (refreshed || (rejected && choice.video != null))) {
            triedHls = true;
            useHls = true;
            retries = 0;
            toast("Переключаюсь на HLS…", 2500);
            play(pos);
            return;
        }
        if (!refreshed) {
            refreshed = true;
            retries = 0;
            toast("Обновляю ссылки на видео…", 2500);
            loadInfo(true, pos);
            return;
        }
        if (allDown != null) {
            fail("Не удалось подключиться к видеосерверам YouTube.\n"
                    + message(e));
            return;
        }
        fail("Ошибка воспроизведения:\n" + e.getErrorCodeName() + "\n" + message(e));
    }

    /** Меняем только проблемную дорожку и только для этого видео, без записи в настройки. */
    private boolean tryOtherTrack(long pos, HostFailover.AllHostsFailed failure, boolean audioDecoder) {
        if (choice == null || choice.video == null) return false;
        // Если с этих узлов не пришло вообще ничего, другой кодек на том же
        // сервере вряд ли поможет. Сначала запросим новые ссылки.
        if (failure != null && !failure.recentlyWorked && !failure.hadMedia && !refreshed) return false;
        if (!useHls && !useAac && choice.aac != null
                && (audioDecoder || (failure != null && failure.isTrack(choice.audio.getItag())))) {
            useAac = true;
            toast("Пробую другую звуковую дорожку…", 2500);
        } else {
            if (failure == null || triedAlternative
                    || (!useHls && !failure.isTrack(choice.video.getItag()))) return false;
            VideoStream other = Streams.alternative(choice, useHls);
            if (other == null) return false;
            triedAlternative = true;
            itag = other.getItag();
            useHls = false;
            toast("Сбой загрузки — пробую " + Streams.label(other), 3000);
        }
        play(pos);
        return true;
    }

    // ---------------- SponsorBlock ----------------

    private void sponsor(long pos) {
        boolean inMute = false;
        for (SponsorBlock.Segment s : segs) {
            if (s.dismissed || pos < s.start || pos >= s.end - 200) continue;
            if (s.mute) {
                inMute = true;
                continue;
            }
            long dur = player.getDuration();
            long target = s.end;
            if (dur != C.TIME_UNSET && target > dur - 500) target = dur;
            player.seekTo(target);
            lastSkipped = s;
            lastSkipAt = SystemClock.uptimeMillis();
            toast("Пропущено: " + SponsorBlock.name(s.category) + "   ◀ — вернуть", 4000);
            SponsorBlock.reportViewed(s.uuid);
            return;
        }
        if (inMute != muted) {
            muted = inMute;
            player.setVolume(inMute ? 0f : 1f);
            if (inMute) toast("Звук выключен: " + "сегмент SponsorBlock", 2500);
        }
    }

    /** «Влево» в первые 4 с после пропуска — вернуться к сегменту и больше его не трогать. */
    private boolean undoSkip() {
        if (lastSkipped == null || SystemClock.uptimeMillis() - lastSkipAt > 4000) return false;
        lastSkipped.dismissed = true;
        player.seekTo(lastSkipped.start);
        lastSkipped = null;
        toast("Сегмент не пропускается", 1500);
        return true;
    }

    private void toast(String text, long ms) {
        toast.setText(text);
        toast.setVisibility(View.VISIBLE);
        App.ui.removeCallbacks(hideToast);
        App.ui.postDelayed(hideToast, ms);
    }

    // ---------------- экранное меню ----------------

    private void showOsd(boolean autoHide) {
        shownSecond = -1;
        updateOsd();
        osd.setVisibility(View.VISIBLE);
        App.ui.removeCallbacks(hideOsd);
        if (autoHide) scheduleHideOsd();
    }

    private void scheduleHideOsd() {
        App.ui.removeCallbacks(hideOsd);
        App.ui.postDelayed(hideOsd, 4000);
    }

    private void updateOsd() {
        long pos = player.getCurrentPosition(), dur = player.getDuration();
        if (dur == C.TIME_UNSET) dur = 0;
        bar.setProgress(pos, player.getBufferedPosition(), dur);
        long now = System.currentTimeMillis();
        // Полоса обновляется плавно, но новые строки нужны лишь при смене секунды.
        if (shownSecond == pos / 1000 && shownMinute == now / 60000) return;
        if (shownMinute != now / 60000) {
            shownMinute = now / 60000;
            clockTime.setTime(now);
            clock.setText(timeFmt.format(clockTime));
        }
        shownSecond = pos / 1000;
        boolean paused = !player.getPlayWhenReady();
        String hint = getString(paused ? R.string.player_resume : R.string.player_pause);
        if (!hint.contentEquals(playHint.getText())) playHint.setText(hint);
        boolean live = choice != null && choice.live;
        String right = paused ? getString(R.string.player_pause) : "";
        if (dur > 0 && !live) {
            time.setText(fmt(pos) + " / " + fmt(dur));
            float sp = player.getPlaybackParameters().speed;
            long left = (long) (Math.max(0, dur - pos) / (sp > 0 ? sp : 1f));
            clockTime.setTime(now + left);
            right = "−" + fmt(left) + "   ·   " + (paused ? right : "до " + timeFmt.format(clockTime));
        } else {
            time.setText(live ? "●  В эфире" : fmt(pos));
        }
        remaining.setText(right);
        int ch = chapterIndex(pos);
        String name = ch >= 0 ? chapterName[ch] : "";
        if (!name.contentEquals(chapter.getText())) chapter.setText(name);
    }

    private void updateInfo() {
        if (player == null) return;
        shownSecond = -1;
        StringBuilder sb = new StringBuilder();
        if (choice != null) sb.append(useHls ? "HLS ≤" + maxHeight + "p" : choice.label);
        float sp = player.getPlaybackParameters().speed;
        if (sp != 1f) sb.append(" • ").append(speedName(sp));
        if (!segs.isEmpty()) sb.append(" • SponsorBlock ").append(segs.size());
        if (subTrack != null) sb.append(" • СС");
        if (player.getRepeatMode() == Player.REPEAT_MODE_ONE) sb.append(" • ↻");
        if (sleepAt > 0 || sleepAfterThis) sb.append(" • ☾");
        info.setText(sb.toString());
    }

    private static String fmt(long ms) {
        return App.duration(ms);
    }

    private void seekBy(long delta) {
        long dur = player.getDuration();
        long t = Math.max(0, player.getCurrentPosition() + delta);
        if (dur != C.TIME_UNSET && dur > 0) t = Math.min(t, dur - 1000);
        player.seekTo(t);
        showOsd(true);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        if (player == null) return super.onKeyDown(keyCode, e);
        if (error.getVisibility() == View.VISIBLE) {
            if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) && e.getRepeatCount() == 0) {
                manualRetry();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT && playNext()) return true;
            return super.onKeyDown(keyCode, e);
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (e.getRepeatCount() == 0) {
                    if (player.getPlayWhenReady()) player.pause();
                    else player.play();
                    showOsd(true);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                player.play();
                showOsd(true);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                player.pause();
                showOsd(false);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (e.getRepeatCount() == 0 && undoSkip()) return true;
                seekBy(-(e.getRepeatCount() < 6 ? 10000 : 30000));
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                seekBy(e.getRepeatCount() < 6 ? 10000 : 30000);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_INFO:
                showOsd(true);
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (e.getRepeatCount() == 0 && !playNext()) toast("Это последнее видео", 2000);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MENU:
                if (e.getRepeatCount() == 0) showMenu();
                return true;
            default:
                return super.onKeyDown(keyCode, e);
        }
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this);
    }

    private void showMenu() {
        if (choice == null) return;
        String q = useHls ? "авто (HLS)" : choice.label;
        List<String> names = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        names.add("Качество: " + q);
        acts.add(this::qualityMenu);
        names.add("Скорость: " + speedName(player.getPlaybackParameters().speed));
        acts.add(this::speedMenu);
        if (!subTracks.isEmpty()) {
            names.add("Субтитры: " + (subTrack == null ? "выкл" : subTrack.label()));
            acts.add(this::subsMenu);
        }
        if (chapterAt.length > 1) {
            int ch = chapterIndex(player.getCurrentPosition());
            names.add("Главы (" + chapterAt.length + ")" + (ch >= 0 ? ": " + chapterName[ch] : ""));
            acts.add(this::chaptersMenu);
        }
        if (!choice.live && player.getCurrentPosition() > 5000) {
            names.add("Смотреть с начала");
            acts.add(() -> {
                if (player == null) return;
                player.seekTo(0);
                showOsd(true);
            });
        }
        if (queue != null && !queue.isEmpty()) {
            names.add("Следующее: " + nextTitle() + "   (⏭)");
            acts.add(this::playNext);
        }
        if (!related.isEmpty()) {
            names.add("Похожие видео (" + related.size() + ")");
            acts.add(this::openRelated);
        }
        if (Auth.loggedIn()) {
            names.add("Оценить: нравится / не нравится");
            acts.add(this::rateMenu);
            names.add("Добавить в плейлист…");
            acts.add(() -> PlaylistUi.menu(this, id, title.getText().toString()));
        }
        String author = si != null ? si.getUploaderName() : null;
        names.add(author != null && !author.isEmpty() ? "Канал: " + author : "Канал автора");
        acts.add(this::openChannel);
        if (si != null) {
            names.add("Описание");
            acts.add(this::describe);
        }
        boolean rep = player.getRepeatMode() == Player.REPEAT_MODE_ONE;
        names.add("Повтор видео: " + (rep ? "вкл" : "выкл"));
        acts.add(() -> {
            if (player == null) return;
            boolean on = player.getRepeatMode() != Player.REPEAT_MODE_ONE;
            player.setRepeatMode(on ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
            toast(on ? "Видео будет повторяться" : "Повтор выключен", 2000);
            updateInfo();
        });
        names.add("Таймер сна: " + sleepState());
        acts.add(this::sleepMenu);
        dialog().setTitle("Воспроизведение")
                .setItems(names.toArray(new String[0]), (d, w) -> acts.get(w).run()).show();
    }

    /** Перейти на канал автора: плеер закрывается, канал открывается в списке («Назад» — обратно). */
    private void openChannel() {
        final String vid = id;
        final String url = si != null ? si.getUploaderUrl() : null;
        final String name0 = si != null ? si.getUploaderName() : null;
        App.bg.execute(() -> {
            String cid = null, name = name0;
            int i = url == null ? -1 : url.indexOf("/channel/");
            if (i >= 0) cid = url.substring(i + 9).split("[/?]")[0];
            if (cid == null || !cid.startsWith("UC")) { // детское видео (без NewPipe) и т.п.
                try {
                    org.json.JSONObject d = Json.path(Yt.call("player", Json.obj("videoId", vid,
                            "racyCheckOk", true, "contentCheckOk", true)), "videoDetails");
                    cid = d.optString("channelId", null);
                    if (name == null || name.isEmpty()) name = d.optString("author", null);
                } catch (Exception ignored) {
                }
            }
            final String fc = cid, fn = name;
            App.ui.post(() -> {
                if (released) return;
                if (fc == null || !fc.startsWith("UC")) {
                    toast("Не удалось найти канал", 2500);
                    return;
                }
                startActivity(new Intent(this, MainActivity.class)
                        .putExtra(MainActivity.EXTRA_CHANNEL, fc)
                        .putExtra(MainActivity.EXTRA_CHANNEL_NAME, fn)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                finish();
            });
        });
    }

    private static String speedName(float s) {
        return (s == (int) s ? String.valueOf((int) s) : String.valueOf(s)).replace('.', ',') + "×";
    }

    /**
     * Качество как в SmartTube: каждая дорожка отдельно — разрешение, кодек и средний
     * битрейт (у VP9 на том же разрешении он бывает в 2–3 раза ниже, чем у H.264).
     * Выбранный кодек запоминается и берётся в следующих видео.
     */
    private void qualityMenu() {
        final Streams.Choice ch = choice;
        List<String> names = new ArrayList<>();
        int checked = -1;
        if (ch.hlsOnly) {
            // Только HLS (детские видео): высота — потолок для HLS, выбирает сам плеер.
            final List<Integer> hs = new ArrayList<>(ch.heights.descendingSet());
            for (int h : hs) {
                if (h == maxHeight) checked = names.size();
                names.add(h + "p");
            }
            dialog().setTitle("Качество").setSingleChoiceItems(names.toArray(new String[0]),
                    checked, (d, w) -> {
                        d.dismiss();
                        if (player == null) return;
                        maxHeight = hs.get(w);
                        play(player.getCurrentPosition());
                    }).show();
            return;
        }
        final List<VideoStream> vs = new ArrayList<>(ch.videos);
        for (VideoStream v : vs) {
            if (!useHls && v == ch.video) checked = names.size();
            names.add(Streams.label(v));
        }
        if (!ch.hls.isEmpty()) {
            if (useHls) checked = names.size();
            names.add("Авто (HLS, подстраивается под скорость сети)");
        }
        if (names.size() < 2) {
            toast(ch.live ? "У эфира качество выбирается автоматически"
                    : "Другого качества у этого видео нет", 2500);
            return;
        }
        dialog().setTitle("Качество").setSingleChoiceItems(names.toArray(new String[0]),
                checked, (d, w) -> {
                    d.dismiss();
                    if (player == null) return;
                    long pos = player.getCurrentPosition();
                    triedAlternative = false;
                    if (w < vs.size()) {
                        VideoStream v = vs.get(w);
                        itag = v.getItag();
                        maxHeight = Streams.height(v);
                        useHls = false;
                        String key = Streams.codecKey(v.getCodec());
                        if (!key.equals(App.codec())) {
                            App.setCodec(key);
                            toast("Кодек " + Streams.codecName(key)
                                    + " будет выбираться и в следующих видео", 3000);
                        }
                    } else {
                        useHls = true;
                    }
                    play(pos);
                }).show();
    }

    private void speedMenu() {
        String[] names = new String[SPEEDS.length];
        float cur = player.getPlaybackParameters().speed;
        int checked = -1;
        for (int i = 0; i < SPEEDS.length; i++) {
            names[i] = speedName(SPEEDS[i]);
            if (SPEEDS[i] == cur) checked = i;
        }
        dialog().setTitle("Скорость").setSingleChoiceItems(names, checked, (d, w) -> {
            d.dismiss();
            if (player == null) return;
            player.setPlaybackParameters(new PlaybackParameters(SPEEDS[w]));
            App.setSpeed(SPEEDS[w]); // пригодится, если в настройках включено «запоминать скорость»
            updateInfo();
        }).show();
    }

    // ---------------- сведения о видео: подпись, главы, субтитры, похожие ----------------

    private void onInfo() {
        if (si == null) return;
        StringBuilder m = new StringBuilder();
        addPart(m, si.getUploaderName());
        if (si.getViewCount() >= 0) addPart(m, Yt.views(si.getViewCount()));
        addPart(m, uploadDate());
        meta.setText(m);
        meta.setVisibility(m.length() > 0 ? View.VISIBLE : View.GONE);

        List<StreamSegment> segsList = si.getStreamSegments();
        if (segsList != null && segsList.size() > 1) {
            int n = segsList.size();
            chapterAt = new long[n];
            chapterName = new String[n];
            for (int i = 0; i < n; i++) {
                chapterAt[i] = segsList.get(i).getStartTimeSeconds() * 1000L;
                String t = segsList.get(i).getTitle();
                chapterName[i] = t == null ? "Глава " + (i + 1) : t;
            }
            bar.setChapters(chapterAt);
        }

        try {
            subTracks = Subs.tracks(si.getSubtitles());
        } catch (Exception e) {
            subTracks = Collections.emptyList();
        }
        if (subTrack == null) {
            Subs.Track t = Subs.pick(subTracks, App.subsLang());
            if (t != null) loadSubs(t, false);
        }

        related.clear();
        try {
            for (InfoItem ii : si.getRelatedItems()) {
                if (!(ii instanceof StreamInfoItem)) continue;
                Yt.Item it = Yt.fromStream((StreamInfoItem) ii);
                if (it != null && !it.id.equals(id)
                        && !(it.type == Yt.SHORT && App.hideShorts())) related.add(it);
            }
        } catch (Exception ignored) {
        }
        // Плейлист кончился (или его не было) — дальше похожее, как в YouTube
        if ((queue == null || queue.isEmpty()) && App.autoplay()) {
            for (Yt.Item it : related) {
                if (it.type != Yt.VIDEO || played.contains(it.id)) continue;
                queue = new ArrayList<>();
                queue.add(it.id);
                queueTitles = new ArrayList<>();
                queueTitles.add(it.title);
                break;
            }
        }
        updateInfo();
    }

    private static void addPart(StringBuilder sb, String s) {
        if (s == null || s.trim().isEmpty()) return;
        if (sb.length() > 0) sb.append("  •  ");
        sb.append(s.trim());
    }

    /** «3 мая 2024» — дата публикации, если известна. */
    private String uploadDate() {
        try {
            if (si.getUploadDate() != null) {
                return si.getUploadDate().offsetDateTime().toLocalDate().format(
                        java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy",
                                Locale.forLanguageTag("ru")));
            }
        } catch (Exception ignored) {
        }
        String t = si.getTextualUploadDate();
        return t != null && t.length() >= 10 && t.charAt(4) == '-' ? t.substring(0, 10) : t;
    }

    // ---------------- субтитры ----------------

    private void subsMenu() {
        List<String> names = new ArrayList<>();
        names.add("Выключены");
        int checked = subTrack == null ? 0 : -1;
        for (Subs.Track t : subTracks) {
            if (t == subTrack) checked = names.size();
            names.add(t.label());
        }
        dialog().setTitle("Субтитры").setSingleChoiceItems(names.toArray(new String[0]), checked,
                (d, w) -> {
                    d.dismiss();
                    if (w == 0) {
                        subTrack = null;
                        subs = null;
                        App.setSubsLang("");
                        showSub(0);
                        updateInfo();
                    } else {
                        loadSubs(subTracks.get(w - 1), true);
                    }
                }).show();
    }

    /** Скачать дорожку в фоне; remember — запомнить язык для следующих видео. */
    private void loadSubs(Subs.Track t, boolean remember) {
        subTrack = t;
        subs = null;
        if (remember) App.setSubsLang(t.key());
        updateInfo();
        final String vid = id;
        App.bg.execute(() -> {
            Subs s = null;
            String err = null;
            try {
                s = Subs.load(t);
            } catch (Exception e) {
                err = message(e);
            }
            final Subs fs = s;
            final String fe = err;
            App.ui.post(() -> {
                if (released || !vid.equals(id) || subTrack != t) return;
                if (fs == null) {
                    subTrack = null;
                    updateInfo();
                    if (remember) toast("Субтитры недоступны: " + fe, 3500);
                    return;
                }
                subs = fs;
                if (remember) toast("Субтитры: " + t.label(), 2000);
                if (player != null) showSub(player.getCurrentPosition());
            });
        });
    }

    private void showSub(long pos) {
        String s = subs == null ? null : subs.at(pos);
        if (!java.util.Objects.equals(s, shownSub)) {
            shownSub = s;
            if (s == null) {
                subView.setVisibility(View.GONE);
            } else {
                subView.setText(s);
                subView.setVisibility(View.VISIBLE);
            }
        }
        // полоса прогресса на экране — субтитры над ней
        float ty = osd.getVisibility() == View.VISIBLE
                ? Math.min(0, -(osd.getHeight() - osd.getPaddingTop() - dp(30))) : 0;
        if (subView.getTranslationY() != ty) subView.setTranslationY(ty);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------------- главы ----------------

    private int chapterIndex(long pos) {
        int k = -1;
        for (int i = 0; i < chapterAt.length; i++) if (chapterAt[i] <= pos) k = i;
        return k;
    }

    private void chaptersMenu() {
        String[] names = new String[chapterAt.length];
        for (int i = 0; i < names.length; i++) names[i] = fmt(chapterAt[i]) + "   " + chapterName[i];
        int cur = player == null ? -1 : chapterIndex(player.getCurrentPosition());
        dialog().setTitle("Главы").setSingleChoiceItems(names, cur, (d, w) -> {
            d.dismiss();
            if (player == null) return;
            player.seekTo(chapterAt[w]);
            showOsd(true);
        }).show();
    }

    // ---------------- оценка, описание, похожие ----------------

    private void rateMenu() {
        final String[] names = {"Нравится", "Не нравится", "Убрать оценку"};
        final int[] rating = {Yt.LIKE, Yt.DISLIKE, Yt.NO_RATING};
        final String[] done = {"Добавлено в «Понравившиеся»", "Оценка «не нравится» учтена",
                "Оценка убрана"};
        dialog().setTitle("Оценка видео").setItems(names, (d, w) -> {
            final String vid = id;
            App.bg.execute(() -> {
                String err = null;
                try {
                    Yt.rate(vid, rating[w]);
                } catch (Exception e) {
                    err = message(e);
                }
                final String fe = err;
                App.ui.post(() -> {
                    if (!released) toast(fe == null ? done[w] : "Не удалось: " + fe, 2500);
                });
            });
        }).show();
    }

    /** Название, канал, просмотры, лайки, дата и описание — текст листается ▲▼. */
    private void describe() {
        if (si == null) return;
        StringBuilder head = new StringBuilder();
        addPart(head, si.getUploaderName());
        if (si.getUploaderSubscriberCount() > 0) {
            addPart(head, Yt.count(si.getUploaderSubscriberCount(),
                    "подписчик", "подписчика", "подписчиков"));
        }
        StringBuilder stats = new StringBuilder();
        if (si.getViewCount() >= 0) addPart(stats, Yt.views(si.getViewCount()));
        if (si.getLikeCount() >= 0) {
            addPart(stats, Yt.count(si.getLikeCount(), "лайк", "лайка", "лайков"));
        }
        addPart(stats, uploadDate());
        CharSequence body = "";
        Description desc = si.getDescription();
        if (desc != null && desc.content() != null) {
            String c = desc.content();
            if (c.length() > 8000) c = c.substring(0, 8000) + "…";
            body = desc.type() == Description.Type.HTML
                    ? Html.fromHtml(c, Html.FROM_HTML_MODE_LEGACY) : c;
        }
        android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder();
        text.append(head).append('\n').append(stats);
        if (body.length() > 0) text.append("\n\n").append(body);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFE0E0E0);
        tv.setTextSize(16);
        tv.setLineSpacing(0, 1.15f);
        int pad = dp(20);
        tv.setPadding(pad, dp(8), pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.setFocusable(true); // ▲▼ листают текст
        sv.addView(tv);
        dialog().setTitle(title.getText()).setView(sv).setPositiveButton("Закрыть", null).show();
    }

    /** Список похожих видео в главном экране; плеер закрывается («Назад» — к списку). */
    private void openRelated() {
        MainActivity.pendingRelated = new ArrayList<>(related);
        startActivity(new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_RELATED, title.getText().toString())
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    // ---------------- таймер сна ----------------

    private String sleepState() {
        if (sleepAfterThis) return "после этого видео";
        if (sleepAt <= 0) return "выкл";
        long min = Math.max(1, (sleepAt - SystemClock.elapsedRealtime() + 59999) / 60000);
        return "через " + min + " мин";
    }

    private void sleepMenu() {
        final String[] names = {"Выключен", "Через 15 минут", "Через 30 минут", "Через 45 минут",
                "Через 1 час", "Через 1,5 часа", "Через 2 часа", "После этого видео"};
        final int[] minutes = {0, 15, 30, 45, 60, 90, 120, -1};
        dialog().setTitle("Таймер сна: " + sleepState()).setItems(names, (d, w) -> {
            sleepAt = minutes[w] > 0 ? SystemClock.elapsedRealtime() + minutes[w] * 60000L : 0;
            sleepAfterThis = minutes[w] < 0;
            sleepWarned = false;
            // с повтором видео никогда не кончится
            if (sleepAfterThis && player != null) player.setRepeatMode(Player.REPEAT_MODE_OFF);
            toast(w == 0 ? "Таймер сна выключен" : minutes[w] < 0
                    ? "Остановлю после этого видео"
                    : "Остановлю " + names[w].toLowerCase(Locale.ROOT), 2500);
            updateInfo();
        }).show();
    }

    private void checkSleep() {
        if (sleepAt <= 0) return;
        long left = sleepAt - SystemClock.elapsedRealtime();
        if (left <= 60000 && !sleepWarned) {
            sleepWarned = true;
            toast("Таймер сна: остановка через минуту", 5000);
        }
        if (left <= 0) {
            sleepAt = 0;
            player.pause();
            release(); // позиция сохранится, экран сможет погаснуть
            finish();
        }
    }

    // ---------------- частота экрана ----------------

    @Override
    public void onRenderedFirstFrame() {
        if (!App.afr() || player == null) return;
        Format f = player.getVideoFormat();
        if (f != null && f.frameRate > 0) matchFrameRate(f.frameRate);
    }

    /**
     * Частота экрана, кратная частоте кадров (24 → 24 Гц, 25 → 50 Гц): без неё кадры
     * показываются неравномерно и движение «дёргается». Только среди режимов с тем же
     * разрешением; если текущий режим уже подходит — ничего не меняем.
     */
    private void matchFrameRate(float fps) {
        try {
            Display d = getWindowManager().getDefaultDisplay();
            Display.Mode cur = d.getMode();
            if (fits(cur.getRefreshRate(), fps) > 0) return;
            Display.Mode best = null;
            int bestK = Integer.MAX_VALUE;
            for (Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() != cur.getPhysicalWidth()
                        || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                int k = fits(m.getRefreshRate(), fps);
                if (k > 0 && k < bestK) {
                    best = m;
                    bestK = k;
                }
            }
            if (best == null) return;
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (lp.preferredDisplayModeId == best.getModeId()) return;
            lp.preferredDisplayModeId = best.getModeId();
            getWindow().setAttributes(lp);
            afrMode = best.getModeId();
            toast("Частота экрана: " + String.format(Locale.ROOT, "%.3f", best.getRefreshRate())
                    .replaceAll("\\.?0+$", "").replace('.', ',') + " Гц", 2500);
        } catch (Exception e) {
            Log.i(TAG, "AFR: " + message(e));
        }
    }

    /** Во сколько раз частота экрана rate больше fps (1–3), или 0 — не кратна. */
    private static int fits(float rate, float fps) {
        int k = Math.round(rate / fps);
        if (k < 1 || k > 3) return 0;
        return Math.abs(rate - k * fps) <= k * fps * 0.002f + 0.01f ? k : 0;
    }

    // ---------------- жизненный цикл ----------------

    @Override
    protected void onStart() {
        super.onStart();
        App.ui.post(tick);
    }

    @Override
    protected void onStop() {
        super.onStop();
        App.ui.removeCallbacks(tick);
        release();
        finish(); // ушли с экрана (Home и т.п.) — освобождаем декодер, позиция сохранена
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        release();
    }

    private void release() {
        if (released || player == null) return;
        released = true;
        if (!chaining) { // вышли из плеера сами — таймер сна больше не нужен
            sleepAt = 0;
            sleepAfterThis = false;
        }
        App.ui.removeCallbacks(tick);
        App.ui.removeCallbacks(hideOsd);
        App.ui.removeCallbacks(hideToast);
        cancelInfoRetry();
        App.ui.removeCallbacks(retry);
        App.ui.removeCallbacks(resetRetries);
        long pos = player.getCurrentPosition(), dur = player.getDuration();
        if ((si != null || kids != null) && !(choice != null && choice.live)
                && player.getPlaybackState() != Player.STATE_ENDED) {
            Resume.put(id, pos, dur == C.TIME_UNSET ? 0 : dur);
            if (tracking != null) tracking.progress(pos, true);
        }
        player.release();
        player = null;
    }
}
