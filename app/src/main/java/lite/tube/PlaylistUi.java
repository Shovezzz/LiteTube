package lite.tube;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** Плейлисты аккаунта: «Добавить в плейлист…» — с карточки и из плеера. */
final class PlaylistUi {
    private PlaylistUi() {}

    /** Добавить/убрать видео в плейлисте в фоне и сказать, что вышло. */
    static void edit(Activity a, String playlistId, String name, String videoId, boolean add) {
        App.bg.execute(() -> {
            String msg;
            try {
                Yt.editPlaylist(playlistId, videoId, add);
                msg = (add ? "Добавлено в «" : "Убрано из «") + name + "»";
            } catch (Exception e) {
                msg = "Не получилось: " + e.getMessage();
            }
            String m = msg;
            App.ui.post(() -> Toast.makeText(a, m, Toast.LENGTH_SHORT).show());
        });
    }

    /**
     * «Добавить в плейлист…»: плейлисты аккаунта, ✓ — видео уже там (нажатие убирает),
     * внизу — «Новый плейлист…».
     */
    static void menu(Activity a, String videoId, String title) {
        Toast.makeText(a, "Загружаю плейлисты…", Toast.LENGTH_SHORT).show();
        App.bg.execute(() -> {
            List<Yt.PlaylistOption> opts = null;
            String err = null;
            try {
                opts = Yt.addToPlaylistOptions(videoId);
            } catch (Exception e) {
                err = e.getMessage();
            }
            if (opts == null || opts.isEmpty()) { // запасной путь — список из «Плейлистов»
                try {
                    opts = new ArrayList<>();
                    for (Yt.Item p : Yt.playlists(null).items) {
                        if (p.id.equals("LL") || p.id.equals("WL")) continue;
                        Yt.PlaylistOption o = new Yt.PlaylistOption();
                        o.id = p.id;
                        o.title = p.title;
                        opts.add(o);
                    }
                } catch (Exception e) {
                    if (err == null) err = e.getMessage();
                }
            }
            List<Yt.PlaylistOption> fo = opts;
            String fe = err;
            App.ui.post(() -> {
                if (a.isFinishing()) return;
                if (fo == null) {
                    Toast.makeText(a, "Не удалось получить плейлисты: " + fe,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                String[] names = new String[fo.size() + 1];
                for (int i = 0; i < fo.size(); i++) {
                    Yt.PlaylistOption o = fo.get(i);
                    names[i] = (o.contains ? "✓  " : "     ") + o.title;
                }
                names[fo.size()] = "＋  Новый плейлист…";
                new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Плейлист для «" + title + "»")
                        .setItems(names, (d, w) -> {
                            if (w == fo.size()) {
                                newPlaylist(a, videoId);
                                return;
                            }
                            Yt.PlaylistOption o = fo.get(w);
                            edit(a, o.id, o.title, videoId, !o.contains);
                        })
                        .show();
            });
        });
    }

    private static void newPlaylist(Activity a, String videoId) {
        EditText name = new EditText(a);
        name.setSingleLine(true);
        name.setHint("Название плейлиста");
        name.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        AlertDialog d = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Новый плейлист (приватный)")
                .setView(name)
                .setPositiveButton("Создать", (dlg, w) -> createPlaylist(a, name.getText().toString(), videoId))
                .setNegativeButton("Отмена", null)
                .create();
        name.setOnEditorActionListener((v, act, e) -> {
            if (e != null && e.getAction() != KeyEvent.ACTION_DOWN) return true;
            d.dismiss();
            createPlaylist(a, name.getText().toString(), videoId);
            return true;
        });
        d.show();
        name.requestFocus();
        name.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(name, InputMethodManager.SHOW_FORCED);
        }, 200);
    }

    private static void createPlaylist(Activity a, String title, String videoId) {
        String t = title.trim();
        if (t.isEmpty()) return;
        App.bg.execute(() -> {
            String msg;
            try {
                Yt.createPlaylist(t, videoId);
                msg = "Создан плейлист «" + t + "»";
            } catch (Exception e) {
                msg = "Не получилось: " + e.getMessage();
            }
            String m = msg;
            App.ui.post(() -> Toast.makeText(a, m, Toast.LENGTH_SHORT).show());
        });
    }
}
