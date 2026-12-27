package lite.tube;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Крошечный загрузчик превью вместо Glide: память-кэш LRU, RGB_565 (вдвое меньше
 * памяти, чем ARGB_8888), декодирование сразу в размер карточки и LIFO-очередь —
 * при быстрой прокрутке сначала грузится то, что сейчас на экране.
 */
final class Thumbs {
    /** ~6 МБ — это 100+ превью, несколько экранов прокрутки. */
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>((int) Math.min(Runtime.getRuntime().maxMemory() / 16,
                    6L * 1024 * 1024)) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };

    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(3, 3, 20,
            TimeUnit.SECONDS, new LinkedBlockingDeque<Runnable>() {
                @Override
                public boolean offer(Runnable r) {
                    return super.offerFirst(r);
                }
            });

    static {
        POOL.allowCoreThreadTimeOut(true); // простаивающие потоки не держат память
    }

    /** Ширина карточки в пикселях; 0 — пока неизвестна. */
    private static volatile int targetWidth;

    private Thumbs() {}

    static void setTargetWidth(int px) {
        targetWidth = px;
    }

    static void load(ImageView iv, String url) {
        // Метка ставится до отправки задания. Прокрутка не должна ставить одну
        // и ту же обложку в очередь на каждом кадре, пока идёт первый запрос.
        if (url != null && url.equals(iv.getTag())) return;
        iv.setTag(url);
        if (url == null) {
            iv.setImageDrawable(null);
            return;
        }
        Bitmap b = CACHE.get(url);
        if (b != null) {
            iv.setImageBitmap(b);
            return;
        }
        iv.setImageDrawable(null);
        POOL.execute(() -> {
            if (!url.equals(iv.getTag())) return; // ячейку уже переиспользовали
            Bitmap bm = fetch(url, iv);
            if (bm == null) {
                App.ui.post(() -> {
                    if (url.equals(iv.getTag()) && iv.getDrawable() == null) iv.setTag(null);
                });
                return;
            }
            CACHE.put(url, bm);
            App.ui.post(() -> {
                if (url.equals(iv.getTag())) iv.setImageBitmap(bm);
            });
        });
    }

    private static Bitmap fetch(String url, ImageView iv) {
        for (int i = 0; i < Net.TRIES; i++) {
            try {
                if (i > 0) {
                    Net.pause(i);
                    if (!url.equals(iv.getTag())) return null; // уже не нужно
                }
                // повторы — через зеркала i1/i9.ytimg.com: другой адрес, тот же файл
                byte[] data = download(i == 0 ? url : mirror(url, i));
                return data == null ? null : decode(data);
            } catch (IOException ignored) {
                // обрыв соединения — пробуем ещё раз
            } catch (OutOfMemoryError e) {
                trim();
                return null;
            }
        }
        return null;
    }

    private static String mirror(String url, int attempt) {
        String m = attempt == 1 ? "://i1.ytimg.com/" : "://i9.ytimg.com/";
        return url.replace("://i.ytimg.com/", m);
    }

    private static byte[] download(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return null;
        byte[] data = Net.readBytes(in); // дочитали до конца — соединение вернётся в пул
        return code == 200 ? data : null;
    }

    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        int tw = targetWidth;
        if (tw > 0) {
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int w = o.outWidth;
            o.inJustDecodeBounds = false;
            if (w > tw) { // 320 px превью для карточки шириной ~230 px — уменьшаем сразу
                o.inScaled = true;
                o.inDensity = w;
                o.inTargetDensity = tw;
            }
        }
        Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (b != null) b.setDensity(Bitmap.DENSITY_NONE); // размер в пикселях как есть
        return b;
    }

    /** Выбросить из кэша всё, что не на экране (картинки в видимых карточках остаются). */
    static void trim() {
        CACHE.evictAll();
    }
}
