package lite.tube;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Минимальный HTTP-клиент на HttpURLConnection — без OkHttp и прочих зависимостей.
 * Соединения не закрываются принудительно (keep-alive): меньше TLS-рукопожатий — быстрее
 * и надёжнее через VPN/прокси, которые иногда обрывают новые подключения.
 */
final class Net {
    static final String UA_TV = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold"
            + " (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)";
    static final String UA_WEB =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";

    /** Сколько раз пробовать запрос при обрыве соединения. */
    static final int TRIES = 3;

    static final class Resp {
        final int code;
        final String body;

        Resp(int code, String body) {
            this.code = code;
            this.body = body;
        }

        boolean ok() { return code >= 200 && code < 300; }
    }

    private Net() {}

    static Resp request(String method, String url, Map<String, String> headers, byte[] body)
            throws IOException {
        IOException last = null;
        for (int i = 0; i < TRIES; i++) {
            if (i > 0) pause(i);
            try {
                return once(method, url, headers, body);
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    /** Пауза перед повтором: 0,4 с, 0,8 с… */
    static void pause(int attempt) throws InterruptedIOException {
        try {
            Thread.sleep(400L * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    private static Resp once(String method, String url, Map<String, String> headers, byte[] body)
            throws IOException {
        return once(method, url, headers, body, 15000, 30000);
    }

    /** Один быстрый GET без повторов — для необязательного (подсказки поиска). */
    static Resp quick(String url, int timeoutMs) throws IOException {
        return once("GET", url, null, null, timeoutMs, timeoutMs);
    }

    private static Resp once(String method, String url, Map<String, String> headers, byte[] body,
                             int connectMs, int readMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setRequestMethod(method);
        c.setRequestProperty("User-Agent", UA_WEB);
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                c.setRequestProperty(h.getKey(), h.getValue());
            }
        }
        if (body != null) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        // Тело читается до конца и поток закрывается — соединение вернётся в пул.
        return new Resp(code, in == null ? "" : readString(in));
    }

    static Resp get(String url, Map<String, String> headers) throws IOException {
        return request("GET", url, headers, null);
    }

    static Resp postJson(String url, String json, Map<String, String> headers) throws IOException {
        Map<String, String> h = new java.util.HashMap<>();
        if (headers != null) h.putAll(headers);
        h.put("Content-Type", "application/json");
        return request("POST", url, h, json.getBytes(StandardCharsets.UTF_8));
    }

    static String readString(InputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    static byte[] readBytes(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            byte[] buf = new byte[8 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }
}
