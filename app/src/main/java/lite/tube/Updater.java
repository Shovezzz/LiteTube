package lite.tube;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

/**
 * Обновление из релизов GitHub: раз в 12 часов (или по кнопке в настройках) спрашивает
 * последний релиз, и если он новее — предлагает скачать APK и поставить поверх. Установка —
 * системным PackageInstaller (без FileProvider и библиотек); подтверждает её сам пользователь.
 */
final class Updater {
    static final String REPO = "Shovezzz/LiteTube";
    private static final long PERIOD = 12 * 60 * 60 * 1000L;

    static final class Release {
        String version, notes, apkUrl;
        long size;
    }

    private Updater() {}

    /** Тихая проверка при запуске: не чаще раза в 12 часов, пропущенные версии не предлагаем. */
    static void checkAuto(Activity a) {
        cleanup(a);
        if (!App.checkUpdates()) return;
        long last = App.prefs.getLong("update_checked", 0);
        if (System.currentTimeMillis() - last < PERIOD) return;
        // отмечаем заранее: если GitHub недоступен, не стучимся при каждом запуске
        App.prefs.edit().putLong("update_checked", System.currentTimeMillis()).apply();
        check(a, false);
    }

    /** manual — по кнопке: сообщить и о том, что обновлений нет, и об ошибке. */
    static void check(Activity a, boolean manual) {
        if (manual) Note.show(a, "Проверяю обновления…", false);
        App.bg.execute(() -> {
            Release r = null;
            String err = null;
            try {
                r = latest();
            } catch (Exception e) {
                err = e.getMessage();
            }
            Release fr = r;
            String fe = err;
            App.ui.post(() -> {
                if (gone(a)) return;
                if (fr == null) {
                    if (manual) Note.show(a, "Не удалось проверить: " + fe, true);
                    return;
                }
                String cur = currentVersion(a);
                if (compare(fr.version, cur) <= 0) {
                    if (manual) {
                        Note.show(a, "У вас последняя версия (" + cur + ")", false);
                    }
                    return;
                }
                if (!manual && fr.version.equals(App.prefs.getString("update_skip", ""))) return;
                offer(a, fr, cur);
            });
        });
    }

    private static void offer(Activity a, Release r, String cur) {
        String notes = r.notes == null ? "" : r.notes
                .replaceAll("(?m)^#+\\s*", "")
                .replace("**", "")
                .replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                .trim();
        if (notes.length() > 1500) notes = notes.substring(0, 1500) + "…";
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Доступна LiteTube " + r.version + " (у вас " + cur + ")")
                .setMessage(notes.isEmpty() ? "Новая версия на GitHub." : notes)
                .setPositiveButton("Обновить", (d, w) -> download(a, r))
                .setNegativeButton("Позже", null)
                .setNeutralButton("Пропустить", (d, w) ->
                        App.prefs.edit().putString("update_skip", r.version).apply())
                .show();
    }

    private static boolean gone(Activity a) {
        return a.isFinishing() || a.isDestroyed();
    }

    static String currentVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** Последний релиз: тег «v2.2» → «2.2», первый приложенный .apk. */
    static Release latest() throws Exception {
        Map<String, String> h = new HashMap<>();
        h.put("Accept", "application/vnd.github+json");
        h.put("User-Agent", "LiteTube");
        Net.Resp resp = Net.get("https://api.github.com/repos/" + REPO + "/releases/latest", h);
        if (!resp.ok()) throw new IOException("GitHub: HTTP " + resp.code);
        JSONObject j = new JSONObject(resp.body);
        Release r = new Release();
        r.version = j.optString("tag_name").replaceFirst("^[vV]", "");
        r.notes = j.optString("body");
        JSONArray assets = j.optJSONArray("assets");
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject as = assets.optJSONObject(i);
            if (as != null && as.optString("name").endsWith(".apk")) {
                r.apkUrl = as.optString("browser_download_url");
                r.size = as.optLong("size");
                break;
            }
        }
        if (r.version.isEmpty() || r.apkUrl == null || r.apkUrl.isEmpty()) {
            throw new IOException("в релизе нет APK");
        }
        return r;
    }

    /** Сравнение версий «2.10» > «2.9»; нечисловые части считаются нулём. */
    static int compare(String a, String b) {
        String[] x = a.split("[.\\-]"), y = b.split("[.\\-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("\\D.*$", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static File file(Context c) {
        return new File(c.getCacheDir(), "update.apk");
    }

    /** Скачанный когда-то APK больше не нужен — место на ТВ дороже. */
    static void cleanup(Context c) {
        File f = file(c);
        if (f.exists() && System.currentTimeMillis() - f.lastModified() > 10 * 60 * 1000L) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static void download(Activity a, Release r) {
        final boolean[] cancelled = {false};
        AlertDialog progress = new AlertDialog.Builder(a,
                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Обновление до " + r.version)
                .setMessage("Скачиваю…")
                .setNegativeButton("Отмена", (d, w) -> cancelled[0] = true)
                .setCancelable(false)
                .show();
        App.bg.execute(() -> {
            File f = file(a);
            String err = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(r.apkUrl).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "LiteTube");
                if (c.getResponseCode() >= 400) throw new IOException("HTTP " + c.getResponseCode());
                long total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : r.size;
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                    byte[] buf = new byte[16 * 1024];
                    long done = 0, shown = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancelled[0]) throw new IOException("отменено");
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0 && done - shown > total / 50) {
                            shown = done;
                            int pct = (int) (done * 100 / total);
                            App.ui.post(() -> progress.setMessage("Скачиваю… " + pct + "%"));
                        }
                    }
                }
            } catch (Exception e) {
                err = "Не удалось скачать: " + e.getMessage();
            }
            // копирование в установщик — тоже здесь, в фоне: несколько МБ на медленную память ТВ
            if (err == null && !cancelled[0]) err = install(a.getApplicationContext(), f);
            String fe = err;
            App.ui.post(() -> {
                if (!a.isDestroyed() && progress.isShowing()) progress.dismiss();
                if (cancelled[0]) return;
                if (fe != null) Note.show(gone(a) ? a.getApplicationContext() : a, fe, true);
            });
        });
    }

    /**
     * Отдать APK системному установщику (в фоновом потоке); дальше — экран подтверждения
     * (UpdateReceiver). Возвращает текст ошибки или null.
     */
    private static String install(Context ctx, File f) {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        int id = -1;
        try {
            PackageInstaller.SessionParams p =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            p.setAppPackageName(ctx.getPackageName());
            p.setSize(f.length());
            id = pi.createSession(p);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                try (InputStream in = new FileInputStream(f);
                     OutputStream out = s.openWrite("LiteTube.apk", 0, f.length())) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    s.fsync(out);
                }
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pend = PendingIntent.getBroadcast(ctx, id,
                        new Intent(ctx, UpdateReceiver.class), flags);
                s.commit(pend.getIntentSender());
            }
            return null;
        } catch (Exception e) {
            if (id >= 0) {
                try {
                    pi.abandonSession(id);
                } catch (Exception ignored) {
                }
            }
            return "Не удалось установить: " + e.getMessage();
        }
    }
}
