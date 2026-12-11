package lite.tube;

import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Сетевой слой для NewPipeExtractor на голом HttpURLConnection, с повтором при обрыве. */
final class NpDownloader extends Downloader {

    @Override
    public Response execute(Request request) throws IOException, ReCaptchaException {
        IOException last = null;
        for (int i = 0; i < Net.TRIES; i++) {
            if (i > 0) Net.pause(i);
            try {
                return once(request);
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    private static Response once(Request request) throws IOException, ReCaptchaException {
        HttpURLConnection c = (HttpURLConnection) new URL(request.url()).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod(request.httpMethod());
        c.setRequestProperty("User-Agent", Net.UA_WEB);
        for (Map.Entry<String, List<String>> h : request.headers().entrySet()) {
            boolean first = true;
            for (String v : h.getValue()) {
                if (first) c.setRequestProperty(h.getKey(), v);
                else c.addRequestProperty(h.getKey(), v);
                first = false;
            }
        }
        byte[] data = request.dataToSend();
        if (data != null) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(data.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(data);
            }
        }
        int code = c.getResponseCode();
        if (code == 429) {
            c.disconnect();
            throw new ReCaptchaException("reCaptcha Challenge requested", request.url());
        }
        String body = "";
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in != null) {
            if ("HEAD".equals(request.httpMethod())) in.close();
            else body = Net.readString(in); // дочитали и закрыли — соединение пойдёт в пул
        }
        Map<String, List<String>> headers = new HashMap<>();
        for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
            if (h.getKey() != null) headers.put(h.getKey(), h.getValue());
        }
        return new Response(code, c.getResponseMessage(), headers, body, c.getURL().toString());
    }
}
