package lite.tube;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException;
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException;
import androidx.media3.datasource.TransferListener;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Переключение видеосерверов YouTube. Ссылка на поток содержит запасные серверы:
 * mn=узел1,узел2 и номера mvi/fvip. Если сервер не отвечает (бывает за VPN/прокси, который
 * не может достучаться до конкретного узла), сразу пробуем запасной, а затем редиректор.
 * После обрыва чтения следующий запрос Media3 тоже пойдёт на запасной сервер.
 */
@OptIn(markerClass = UnstableApi.class)
final class HostFailover implements DataSource {
    private static final String TAG = "LiteTube";
    private static final String REDIRECTOR = "redirector.googlevideo.com";
    private static final long BAD_FOR_MS = 10 * 60 * 1000L;
    private static final long READ_FAILURE_MS = 60_000L;
    private static final long RECENT_MS = 90_000L;
    private static final History SHARED_HISTORY = new History();

    interface Refresh {
        /** Свежая ссылка на тот же файл с теми же диапазонами байтов. */
        Uri get() throws IOException;
    }

    private final DataSource upstream;
    private final Refresh refresh;
    private final History history;
    private Uri replacement;
    private DataSpec active;
    private long remaining;
    private long lastMediaAt = -RECENT_MS;
    private long rangeEnd = C.LENGTH_UNSET;
    private boolean interruptedRange;
    private String lastHost, connectedHost, interruptedHost;

    HostFailover(DataSource upstream, Refresh refresh) {
        this(upstream, refresh, SHARED_HISTORY);
    }

    HostFailover(DataSource upstream, Refresh refresh, History history) {
        this.upstream = upstream;
        this.refresh = refresh;
        this.history = history;
    }

    @Override
    public void addTransferListener(TransferListener l) {
        upstream.addTransferListener(l);
    }

    @Override
    public long open(DataSpec spec) throws IOException {
        active = null;
        if (refresh != null && spec.length != C.LENGTH_UNSET) {
            long end = spec.position + spec.length;
            if (end != rangeEnd) interruptedRange = false;
            // Соседний фрагмент начинается у прежней границы, а повторная дозагрузка
            // заканчивается там же. После перемотки старого запаса уже нет — не ждём
            // 45 секунд, прежде чем попробовать другую дорожку.
            if (rangeEnd != C.LENGTH_UNSET && spec.position != rangeEnd && end != rangeEnd) {
                lastMediaAt = -RECENT_MS;
            }
            rangeEnd = end;
        }
        // По одному источнику на дорожку DASH. Не ждём, пока плеер доиграет
        // буфер и остановится: запрашиваем тот же диапазон со свежей ссылкой.
        if (replacement != null) spec = spec.withUri(replacement);
        try {
            return openHosts(spec, false);
        } catch (HttpDataSourceException e) {
            if (refresh == null || Thread.currentThread().isInterrupted()) throw e;
            if (linkRejected(e)) {
                upstream.close();
            } else if (!interruptedRange || !(e instanceof AllHostsFailed) || offline(e)) {
                throw e;
            }
            // Если после обрыва ни один узел не отдал остаток, пока есть буфер
            // пробуем свежую ссылку. Повторно за теми же байтами её не запрашиваем.
            interruptedRange = false;
            Uri next = refresh.get();
            if (next == null || next.equals(spec.uri)) throw e;
            long length;
            try {
                length = openHosts(spec.withUri(next), true);
            } catch (HttpDataSourceException updatedError) {
                // Только новая ссылка получила отказ. Старая вернула временную ошибку,
                // и у Media3 ещё есть время на дозагрузку из исходного потока.
                if (e instanceof AllHostsFailed && linkRejected(updatedError)) throw e;
                throw updatedError;
            }
            replacement = next;
            Log.i(TAG, "DASH: обновлена ссылка на дорожку");
            return length;
        }
    }

    private static boolean offline(IOException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof SocketException) return true;
            if (cause.getCause() == cause) break;
        }
        return false;
    }

    static boolean linkRejected(Throwable error) {
        if (!(error instanceof InvalidResponseCodeException)) return false;
        int code = ((InvalidResponseCodeException) error).responseCode;
        return code == 403 || code == 404 || code == 410;
    }

    static boolean interruptedRead(IOException error) {
        return error instanceof HttpDataSourceException
                && ((HttpDataSourceException) error).type == HttpDataSourceException.TYPE_READ
                && hostProblem(error);
    }

    private long openHosts(DataSpec spec, boolean fresh) throws IOException {
        Uri uri = spec.uri;
        String host = uri.getHost();
        // У плейлистов HLS тоже бывает параметр mn, но на видеосерверах самих
        // плейлистов нет. Подмена manifest.googlevideo.com даёт HTTP 404.
        if (host == null || !host.endsWith(".googlevideo.com")
                || uri.getPathSegments().isEmpty()
                || !"videoplayback".equals(uri.getPathSegments().get(0))) {
            return upstream.open(spec);
        }

        List<String> hosts = new ArrayList<>();
        hosts.add(host);
        hosts.addAll(alternatives(uri, host));
        List<String> order = history.order(hosts, SystemClock.elapsedRealtime());
        // Если отвалилось чтение конкретной дорожки, успех параллельной загрузки
        // другой дорожки не должен тут же вернуть нас на тот же сервер.
        if (fresh) {
            // Сначала проверяем адрес, который только что вернул YouTube. Запасной
            // узел предыдущей ссылки может отклонить запрос с новыми параметрами.
            order.remove(host);
            order.add(0, host);
        } else if (interruptedHost != null && hosts.contains(interruptedHost)) {
            for (String h : hosts) {
                if (h.equals(interruptedHost) || REDIRECTOR.equals(h)) continue;
                order.remove(h);
                order.add(0, h);
                break;
            }
        }
        interruptedHost = null;

        HttpDataSourceException last = null;
        for (String h : order) {
            DataSpec s = h.equals(host) ? spec
                    : spec.buildUpon().setUri(uri.buildUpon().encodedAuthority(h).build()).build();
            try {
                long n = upstream.open(s);
                active = s;
                Uri connected = upstream.getUri();
                // После 302 следующий фрагмент можно сразу запросить у конечного узла,
                // если он также указан в ссылке YouTube.
                String actual = connected != null ? connected.getHost() : null;
                connectedHost = hosts.contains(actual) ? actual : h;
                // Для DASH диапазон уходит в URL, поэтому HTTP может не знать его длину.
                remaining = s.length != C.LENGTH_UNSET ? s.length : n;
                if (!h.equals(host) && !h.equals(lastHost)) {
                    Log.i(TAG, "googlevideo: " + host + " -> " + h);
                }
                lastHost = h;
                return remaining;
            } catch (HttpDataSourceException e) {
                if (!hostProblem(e)) throw e;
                Log.i(TAG, "googlevideo: " + h + " failed (type " + e.type + "): " + e.getMessage());
                last = e;
                // Редиректор может направить на другой узел уже при следующем сбое.
                history.failed(h, SystemClock.elapsedRealtime(), REDIRECTOR.equals(h) ? 15_000 : BAD_FOR_MS);
                try {
                    upstream.close();
                } catch (IOException ignored) {
                }
            }
        }
        long now = SystemClock.elapsedRealtime();
        throw new AllHostsFailed(last, history.recentSuccess(hosts, now), now - lastMediaAt < RECENT_MS);
    }

    /** Отказ всех узлов относится только к этому запросу, даже если звук грузится параллельно. */
    static final class AllHostsFailed extends HttpDataSourceException {
        final boolean recentlyWorked, hadMedia;

        AllHostsFailed(HttpDataSourceException cause, boolean recentlyWorked, boolean hadMedia) {
            super(cause, cause.dataSpec, cause.reason, TYPE_OPEN);
            this.recentlyWorked = recentlyWorked;
            this.hadMedia = hadMedia;
        }

        boolean isTrack(int itag) {
            return String.valueOf(itag).equals(param(dataSpec.uri, "itag"));
        }
    }

    /**
     * Ошибка соединения или 5xx — дело в сервере; 403/404 от смены сервера не исправятся.
     * Прерывание (плеер отменил загрузку: смена качества, перемотка, выход) — не ошибка
     * сервера: такой сервер нельзя помечать неработающим.
     */
    private static boolean hostProblem(IOException e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof java.io.InterruptedIOException
                    && !(c instanceof java.net.SocketTimeoutException)) return false;
            if (c.getCause() == c) break;
        }
        if (Thread.currentThread().isInterrupted()) return false;
        if (e instanceof InvalidResponseCodeException) {
            return ((InvalidResponseCodeException) e).responseCode >= 500;
        }
        return true;
    }

    /** Аудио и видео загружаются параллельно. Учитываем только узлы из текущей ссылки. */
    static final class History {
        private static final class Node {
            long success = -RECENT_MS, failed, avoidUntil;
            int failures;
        }

        private final Map<String, Node> nodes = new LinkedHashMap<String, Node>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Node> eldest) {
                return size() > 64;
            }
        };

        synchronized void failed(String host, long now, long duration) {
            Node n = nodes.computeIfAbsent(host, h -> new Node());
            n.failed = now;
            n.failures++;
            n.avoidUntil = Math.max(n.avoidUntil, now + duration);
        }

        synchronized void success(String host, long now) {
            Node n = nodes.computeIfAbsent(host, h -> new Node());
            n.success = now;
            n.failures = 0;
            n.avoidUntil = 0;
        }

        synchronized boolean recentSuccess(List<String> hosts, long now) {
            for (String h : hosts) {
                Node n = nodes.get(h);
                if (n != null && now - n.success < RECENT_MS) return true;
            }
            return false;
        }

        synchronized List<String> order(List<String> hosts, long now) {
            List<String> order = new ArrayList<>();
            List<String> retry = new ArrayList<>();
            String fallback = null;
            long oldestFailure = Long.MAX_VALUE;
            boolean redirect = false;
            for (String h : hosts) {
                Node n = nodes.get(h);
                if (REDIRECTOR.equals(h)) {
                    redirect = n == null || n.avoidUntil <= now;
                } else if (n == null || n.avoidUntil <= now) {
                    // Остаёмся на рабочем узле, пока с него регулярно приходят данные.
                    if (n != null && now - n.success < RECENT_MS) order.add(0, h);
                    else order.add(h);
                } else if (now - n.success < RECENT_MS && n.failures == 1) {
                    // Одна дорожка могла получить обрыв TLS, пока другая успешно играла.
                    retry.add(h);
                } else if (n.failed < oldestFailure) {
                    oldestFailure = n.failed;
                    fallback = h;
                }
            }
            // Если не ответил никто, чередуем узлы вместо повтора только на основном.
            order.addAll(retry);
            if (order.isEmpty() && fallback != null) order.add(fallback);
            if (redirect || order.isEmpty()) order.add(REDIRECTOR);
            return order;
        }
    }

    /** rr{mvi}---{mn[0]}, rr{fvip}---{mn[1]}… и redirector.googlevideo.com. */
    static List<String> alternatives(Uri u, String host) {
        String mn = param(u, "mn");
        if (mn == null) return Collections.singletonList(REDIRECTOR);
        String mvi = param(u, "mvi"), fvip = param(u, "fvip");
        List<String> out = new ArrayList<>();
        String[] nodes = mn.split(",");
        for (int i = 0; i < nodes.length; i++) {
            String num = i == 0 ? (mvi != null ? mvi : fvip) : (fvip != null ? fvip : mvi);
            if (num == null || nodes[i].isEmpty()) continue;
            String h = "rr" + num + "---" + nodes[i] + ".googlevideo.com";
            if (!h.equals(host) && !out.contains(h)) out.add(h);
        }
        out.add(REDIRECTOR);
        return out;
    }

    /** Параметр из query (?mn=…) или из пути (/mn/…/), как в ссылках HLS. */
    private static String param(Uri u, String name) {
        try {
            String v = u.getQueryParameter(name);
            if (v != null) return v;
        } catch (UnsupportedOperationException ignored) {
        }
        List<String> seg = u.getPathSegments();
        for (int i = 0; i + 1 < seg.size(); i++) {
            if (seg.get(i).equals(name)) return seg.get(i + 1);
        }
        return null;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (active == null) return upstream.read(buffer, offset, length);
        if (length == 0) return 0;
        if (remaining == 0) return C.RESULT_END_OF_INPUT;
        if (remaining > 0) length = (int) Math.min(length, remaining);
        try {
            int n = upstream.read(buffer, offset, length);
            if (n == C.RESULT_END_OF_INPUT && remaining > 0) {
                throw HttpDataSourceException.createForIOException(
                        new EOFException("Не получено байт: " + remaining), active,
                        HttpDataSourceException.TYPE_READ);
            }
            if (n > 0 && remaining != C.LENGTH_UNSET) remaining -= n;
            if (remaining == 0 || n == C.RESULT_END_OF_INPUT) {
                long now = SystemClock.elapsedRealtime();
                interruptedRange = false;
                history.success(connectedHost, now);
                // Успех другой дорожки или заголовок DASH с нулевой позиции
                // ещё не означают, что в буфере есть что воспроизводить.
                if (refresh == null || active.position > 0) lastMediaAt = now;
            }
            return n;
        } catch (IOException e) {
            // Media3 сам повторит запрос с позиции, до которой дошёл разбор сегмента.
            // Вручную перематывать здесь нельзя: часть байтов ещё в буфере экстрактора.
            if (hostProblem(e)) {
                String host = active.uri.getHost();
                interruptedHost = connectedHost;
                if (refresh != null && remaining > 0 && remaining < active.length) interruptedRange = true;
                history.failed(host, SystemClock.elapsedRealtime(), READ_FAILURE_MS);
                Log.i(TAG, "googlevideo: " + host + " read failed");
            }
            throw e;
        }
    }

    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        active = null;
        upstream.close();
    }
}
