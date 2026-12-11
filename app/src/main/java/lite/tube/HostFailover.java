package lite.tube;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Переключение видеосерверов YouTube. Ссылка на поток содержит запасные серверы:
 * mn=узел1,узел2 и номера mvi/fvip. Если сервер не отвечает (бывает за VPN/прокси, который
 * не может достучаться до конкретного узла), сразу пробуем запасной, а затем редиректор.
 * Неработающий сервер запоминается на 10 минут — следующие куски видео идут мимо него.
 * Подпись ссылки адрес сервера не включает, поэтому замена хоста законна.
 */
final class HostFailover implements DataSource {
    private static final String TAG = "LiteTube";
    private static final long BAD_FOR_MS = 10 * 60 * 1000L;
    private static final Map<String, Long> BAD = new ConcurrentHashMap<>();
    private static final Map<String, String> LOGGED = new ConcurrentHashMap<>();

    private final DataSource upstream;

    HostFailover(DataSource upstream) {
        this.upstream = upstream;
    }

    @Override
    public void addTransferListener(TransferListener l) {
        upstream.addTransferListener(l);
    }

    @Override
    public long open(DataSpec spec) throws IOException {
        Uri uri = spec.uri;
        String host = uri.getHost();
        if (host == null || !host.endsWith(".googlevideo.com")) return upstream.open(spec);

        List<String> hosts = new ArrayList<>();
        hosts.add(host);
        hosts.addAll(alternatives(uri, host));
        // Сначала серверы, которые не числятся неработающими; «плохие» — в самом конце.
        List<String> order = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        for (String h : hosts) (isBad(h) ? bad : order).add(h);
        // Все серверы недавно не отвечали (обычно их режет провайдер) — пробуем один основной,
        // а не всю цепочку заново: иначе каждый повтор плеера ждёт несколько TLS-обрывов подряд.
        if (order.isEmpty()) order.add(host);
        else order.addAll(bad);

        IOException last = null;
        for (String h : order) {
            DataSpec s = h.equals(host) ? spec
                    : spec.buildUpon().setUri(uri.buildUpon().encodedAuthority(h).build()).build();
            try {
                long n = upstream.open(s);
                allDownAt = 0;
                if (!h.equals(host) && LOGGED.put(host, h) == null) {
                    Log.i(TAG, "googlevideo: " + host + " -> " + h);
                }
                return n;
            } catch (HttpDataSource.HttpDataSourceException e) {
                if (!hostProblem(e)) throw e;
                Log.i(TAG, "googlevideo: " + h + " failed (type " + e.type + "): " + e.getMessage());
                last = e;
                BAD.put(h, SystemClock.elapsedRealtime() + BAD_FOR_MS);
                try {
                    upstream.close();
                } catch (IOException ignored) {
                }
            }
        }
        allDownAt = SystemClock.elapsedRealtime();
        throw last;
    }

    /** Когда в последний раз не ответил ни один сервер из ссылки (0 — не было). */
    static volatile long allDownAt;

    /** Недавно (за 2 минуты) были недоступны все серверы видео — дело в сети, а не в ссылке. */
    static boolean allDownRecently() {
        return allDownAt != 0 && SystemClock.elapsedRealtime() - allDownAt < 120_000;
    }

    /**
     * Ошибка соединения или 5xx — дело в сервере; 403/404 от смены сервера не исправятся.
     * Прерывание (плеер отменил загрузку: смена качества, перемотка, выход) — не ошибка
     * сервера: такой сервер нельзя помечать неработающим.
     */
    private static boolean hostProblem(HttpDataSource.HttpDataSourceException e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof java.io.InterruptedIOException
                    && !(c instanceof java.net.SocketTimeoutException)) return false;
            if (c.getCause() == c) break;
        }
        if (Thread.currentThread().isInterrupted()) return false;
        if (e instanceof HttpDataSource.InvalidResponseCodeException) {
            return ((HttpDataSource.InvalidResponseCodeException) e).responseCode >= 500;
        }
        return e.type == HttpDataSource.HttpDataSourceException.TYPE_OPEN;
    }

    private static boolean isBad(String host) {
        Long until = BAD.get(host);
        if (until == null) return false;
        if (until < SystemClock.elapsedRealtime()) {
            BAD.remove(host);
            return false;
        }
        return true;
    }

    /** rr{mvi}---{mn[0]}, rr{fvip}---{mn[1]}… и redirector.googlevideo.com. */
    static List<String> alternatives(Uri u, String host) {
        String mn = param(u, "mn");
        if (mn == null) return Collections.singletonList("redirector.googlevideo.com");
        String mvi = param(u, "mvi"), fvip = param(u, "fvip");
        List<String> out = new ArrayList<>();
        String[] nodes = mn.split(",");
        for (int i = 0; i < nodes.length; i++) {
            String num = i == 0 ? (mvi != null ? mvi : fvip) : (fvip != null ? fvip : mvi);
            if (num == null || nodes[i].isEmpty()) continue;
            String h = "rr" + num + "---" + nodes[i] + ".googlevideo.com";
            if (!h.equals(host) && !out.contains(h)) out.add(h);
        }
        out.add("redirector.googlevideo.com");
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
        return upstream.read(buffer, offset, length);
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
        upstream.close();
    }
}
