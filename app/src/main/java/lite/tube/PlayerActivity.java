package lite.tube;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.source.MediaSource;

import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
    private TextView title, time, info, toast, error;
    private SegBar bar;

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
    private boolean useHls, triedHls, released;
    /** Автоповторы после ошибки: сколько раз подряд перезапускали поток, обновляли ли ссылки. */
    private int retries;
    private boolean refreshed, loadingInfo;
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
            }
            if (osd.getVisibility() == View.VISIBLE) updateOsd();
            App.ui.postDelayed(this, 250);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);
        frame = findViewById(R.id.frame);
        osd = findViewById(R.id.osd);
        spinner = findViewById(R.id.spinner);
        title = findViewById(R.id.title);
        time = findViewById(R.id.time);
        info = findViewById(R.id.info);
        toast = findViewById(R.id.toast);
        error = findViewById(R.id.error);
        bar = findViewById(R.id.bar);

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
        if (getIntent().getBooleanExtra(EXTRA_AUTO, false) && t != null && !t.isEmpty()) {
            toast("▶ " + t, 4000);
        }

        // Небольшие буферы: слабым ТВ не хватает оперативной памяти. 30 с хватает,
        // чтобы пережить обрыв соединения, а 20 МБ — потолок даже для 1080p.
        DefaultLoadControl lc = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 30000, 1500, 3000)
                .setTargetBufferBytes(20 * 1024 * 1024)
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
        if (loadingInfo) return;
        loadingInfo = true;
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
                play(pos);
            });
        });
    }

    private void play(long positionMs) {
        if ((si == null && kids == null) || released) return;
        error.setVisibility(View.GONE);
        try {
            choice = si != null ? Streams.choose(si, maxHeight, App.codec(), itag, broken) : kids;
            MediaSource src;
            if (useHls && !choice.hls.isEmpty()) {
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .setMaxVideoSize(Integer.MAX_VALUE, maxHeight)
                        .setPreferredVideoMimeType(MimeTypes.VIDEO_H264)
                        .build());
                src = Streams.hls(choice.hls);
            } else {
                src = Streams.build(choice, si != null ? si.getDuration() : choice.durationSec);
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
        spinner.setVisibility(View.GONE);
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
        spinner.setVisibility(state == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
        if (state == Player.STATE_READY) { // заиграло — счётчики повторов с нуля
            retries = 0;
            refreshed = false;
            if (resumedAt > 0 && !resumeHinted) {
                resumeHinted = true;
                toast("Продолжаем с " + fmt(resumedAt) + "   ▼ — смотреть с начала", 4500);
            }
        }
        if (state == Player.STATE_ENDED) {
            Resume.put(id, 0, 0);
            if (tracking != null) tracking.progress(player.getDuration(), true);
            // не изнутри обработчика плеера: playNext его освобождает
            App.ui.post(() -> {
                if (!released && !playNext()) finish();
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
        release(); // декодер и буфер — освободить до того, как следующий плеер их займёт
        startActivity(i);
        overridePendingTransition(0, 0);
        finish();
        return true;
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        if (!isPlaying && player.getPlaybackState() == Player.STATE_READY) showOsd(false);
        else if (isPlaying) scheduleHideOsd();
    }

    @Override
    public void onVideoSizeChanged(VideoSize vs) {
        if (vs.width > 0 && vs.height > 0) {
            frame.setAspect(vs.width * vs.pixelWidthHeightRatio / vs.height);
        }
    }

    /**
     * Ошибка — не сдаёмся сразу:
     * 1) сбой сети — до 2 раз перезапускаем поток с той же позиции (недоступный сервер
     *    к этому времени уже заменён запасным — см. HostFailover);
     * 2) берём свежие ссылки (ссылка устарела или сервер YouTube не отвечает);
     * 3) пробуем HLS — YouTube сам собирает поток;
     * и только потом показываем ошибку (OK — попробовать ещё раз).
     */
    @Override
    public void onPlayerError(PlaybackException e) {
        long pos = player.getCurrentPosition();
        int code = e.errorCode;
        boolean network = code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || code == PlaybackException.ERROR_CODE_TIMEOUT;
        // декодер ТВ не справился с VP9/AV1 — дальше в этом видео и до выхода только другие кодеки
        boolean decoder = code >= PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                && code <= PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED;
        String failed = !useHls && choice != null && choice.video != null
                ? Streams.codecKey(choice.video.getCodec()) : Streams.AVC;
        if (decoder && !Streams.AVC.equals(failed)) {
            broken.add(failed);
            itag = 0;
            toast(Streams.codecName(failed) + " не воспроизводится — переключаюсь на H.264", 3000);
            play(pos);
            return;
        }
        // Не ответил ни один сервер из ссылки — повторять ту же ссылку бессмысленно,
        // сразу берём свежие ссылки: YouTube может выдать другой, доступный узел.
        boolean allDown = network && HostFailover.allDownRecently();
        if (network && !allDown && retries < 2) {
            retries++;
            toast("Сбой сети — повтор " + retries + " из 2…", 2500);
            spinner.setVisibility(View.VISIBLE);
            App.ui.removeCallbacks(retry);
            App.ui.postDelayed(retry, 1000L * retries);
            return;
        }
        if (!refreshed) {
            refreshed = true;
            retries = 0;
            toast("Обновляю ссылки на видео…", 2500);
            loadInfo(true, pos);
            return;
        }
        if (!triedHls && choice != null && !choice.hls.isEmpty()) {
            triedHls = true;
            useHls = true;
            retries = 0;
            toast("Переключаюсь на HLS…", 2500);
            play(pos);
            return;
        }
        if (allDown) {
            fail("Видеосервер YouTube не отвечает — соединение обрывается ещё до загрузки.\n"
                    + "Обычно это сеть или провайдер; другие видео могут идти с других серверов.\n"
                    + message(e));
            return;
        }
        fail("Ошибка воспроизведения:\n" + e.getErrorCodeName() + "\n" + message(e));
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
        time.setText(fmt(pos) + (dur > 0 ? " / " + fmt(dur) : "")
                + (player.getPlayWhenReady() ? "" : "   ❚❚ пауза"));
    }

    private void updateInfo() {
        if (player == null) return;
        StringBuilder sb = new StringBuilder();
        if (choice != null) sb.append(useHls ? "HLS ≤" + maxHeight + "p" : choice.label);
        float sp = player.getPlaybackParameters().speed;
        if (sp != 1f) sb.append(" • ").append(speedName(sp));
        if (!segs.isEmpty()) sb.append(" • SponsorBlock: ").append(segs.size());
        info.setText(sb.toString());
    }

    private static String fmt(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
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
                    if (player.isPlaying()) player.pause();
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
        return new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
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
        if (!choice.live && player.getCurrentPosition() > 5000) {
            names.add("Смотреть с начала");
            acts.add(() -> {
                if (player == null) return;
                player.seekTo(0);
                showOsd(true);
            });
        }
        if (Auth.loggedIn()) {
            names.add("Добавить в плейлист…");
            acts.add(() -> PlaylistUi.menu(this, id, title.getText().toString()));
        }
        String author = si != null ? si.getUploaderName() : null;
        names.add(author != null && !author.isEmpty() ? "Канал: " + author : "Канал автора");
        acts.add(this::openChannel);
        if (queue != null && !queue.isEmpty()) {
            names.add("Следующее: " + nextTitle() + "   (⏭)");
            acts.add(this::playNext);
        }
        dialog().setItems(names.toArray(new String[0]), (d, w) -> acts.get(w).run()).show();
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
            updateInfo();
        }).show();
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
        App.ui.removeCallbacks(tick);
        App.ui.removeCallbacks(hideOsd);
        App.ui.removeCallbacks(hideToast);
        App.ui.removeCallbacks(retry);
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
