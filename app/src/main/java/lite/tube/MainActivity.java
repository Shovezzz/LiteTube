package lite.tube;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.util.SparseIntArray;
import android.widget.ImageView;
import android.widget.TextView;

import android.app.AlertDialog;
import android.widget.ImageView.ScaleType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class MainActivity extends Activity {

    private interface Source {
        Yt.Page load(String continuation) throws Exception;
    }

    private static final int REQ_LOGIN = 1, REQ_VOICE = 2;
    /** Открыть канал (из плеера: «Канал автора»). */
    static final String EXTRA_CHANNEL = "channel_id", EXTRA_CHANNEL_NAME = "channel_name";
    /** Открыть «Похожие видео» из плеера: значение — название видео, список — pendingRelated. */
    static final String EXTRA_RELATED = "related";
    static ArrayList<Yt.Item> pendingRelated;

    /** Открытая страница канала (UC…) и подписаны ли на него (null — неизвестно). */
    private String channelId;
    private Boolean subscribed;
    private String channelTitle;

    private TextView clock;
    private LinearLayout chips;
    private View chipsScroll;
    /** Номер запроса подсказок: ответы на устаревшие запросы отбрасываются. */
    private int suggestGen;
    /** Текст поиска меняет само приложение (чип, голос) — подсказки не нужны. */
    private boolean quietText;
    /** В сетке — результаты поиска (а не список другой вкладки). */
    private boolean searchResults;

    private TextView header, status, mAccount, activeTab;
    private TextView[] tabs;
    private EditText search;
    private GridView grid;
    private final Adapter adapter = new Adapter();

    private final ArrayList<Yt.Item> items = new ArrayList<>();
    private final HashSet<String> ids = new HashSet<>();

    /** Полка (раздел) в режиме рядов: заголовок и номера карточек из items. */
    private static final class Shelf {
        String title;
        final ArrayList<Integer> idx = new ArrayList<>();
    }

    /** Режим рядов: страница пришла полками (главная, канал, «Детям») — вместо сетки ряды. */
    private boolean rows;
    private ListView shelvesList;
    private final ShelfAdapter shelfAdapter = new ShelfAdapter();
    private final ArrayList<Shelf> shelves = new ArrayList<>();
    /** Прокрутка каждого ряда — чтобы переиспользованный ряд вернулся на то же место. */
    private final SparseIntArray rowScroll = new SparseIntArray();
    private int cardWidth, focusedPos = -1;
    /** Продолжение каждого ряда (заголовок → токен) и ряды, которые сейчас догружаются. */
    private final java.util.HashMap<String, String> shelfNext = new java.util.HashMap<>();
    private final HashSet<String> shelfLoading = new HashSet<>();
    private Source source;
    private String next;
    private boolean loading;
    private int gen, emptyStreak;
    /** Текущий список — плейлист или микс: видео из него идут подряд (автовоспроизведение). */
    private boolean queueMode;

    /** Экран, куда вернёт «Назад» из канала или плейлиста — вместе с карточками и позицией. */
    private static final class Screen {
        Source source;
        TextView tab;
        String title, next;
        boolean queue, rows;
        ArrayList<Yt.Item> items;
        java.util.HashMap<String, String> shelfNext;
        int pos;
        String channelId, channelTitle;
        Boolean subscribed;
        boolean search;
    }

    private final ArrayDeque<Screen> back = new ArrayDeque<>();

    private Yt.Item pendingPrefetch;
    private final Runnable prefetch = () -> {
        Yt.Item it = pendingPrefetch;
        // детские видео NewPipe не отдаёт — их плеер берёт у YouTube Kids, готовить нечего
        if (it != null && !it.kids && (it.type == Yt.VIDEO || it.type == Yt.SHORT)) {
            Streams.prefetch(it.id);
        }
    };
    private boolean focusGridOnLoad;
    /** {@link Auth#epoch()} на момент загрузки списков: изменился — сменился аккаунт. */
    private int lastEpoch;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 16-битное окно: буферы экрана вдвое меньше; превью и так в RGB_565
        getWindow().setFormat(PixelFormat.RGB_565);
        setContentView(R.layout.activity_main);
        header = findViewById(R.id.header);
        status = findViewById(R.id.status);
        search = findViewById(R.id.search);
        grid = findViewById(R.id.grid);
        clock = findViewById(R.id.clock);
        chips = findViewById(R.id.chips);
        chipsScroll = findViewById(R.id.chips_scroll);
        mAccount = findViewById(R.id.m_account);
        mAccount.setSingleLine(true); // там название канала — может быть длинным
        mAccount.setEllipsize(android.text.TextUtils.TruncateAt.END);

        TextView home = findViewById(R.id.m_home), subs = findViewById(R.id.m_subs),
                hist = findViewById(R.id.m_history), wl = findViewById(R.id.m_wl),
                liked = findViewById(R.id.m_liked), find = findViewById(R.id.m_search),
                lists = findViewById(R.id.m_playlists), kidsTab = findViewById(R.id.m_kids);
        tabs = new TextView[]{home, subs, find, hist, wl, liked, lists, kidsTab};
        lists.setOnClickListener(v -> openSource(lists, "Плейлисты", Yt::playlists, true));
        kidsTab.setOnClickListener(v -> openSource(kidsTab, "Детям", c -> Yt.kids(), false));

        home.setOnClickListener(v -> openFeed(home, "Главная", "FEwhat_to_watch"));
        subs.setOnClickListener(v -> openFeed(subs, "Подписки", "FEsubscriptions"));
        hist.setOnClickListener(v -> openFeed(hist, "История", "FEhistory"));
        wl.setOnClickListener(v -> openFeed(wl, "Смотреть позже", "VLWL"));
        liked.setOnClickListener(v -> openFeed(liked, "Понравившиеся", "VLLL"));
        find.setOnClickListener(v -> showSearch(find));
        findViewById(R.id.m_settings).setOnClickListener(
                v -> startActivity(new Intent(this, SettingsActivity.class)));
        mAccount.setOnClickListener(v -> {
            if (Auth.loggedIn()) accountMenu(false);
            else startActivityForResult(new Intent(this, LoginActivity.class), REQ_LOGIN);
        });

        grid.setAdapter(adapter);
        // превью декодируются сразу под ширину колонки
        grid.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) ->
                Thumbs.setTargetWidth(grid.getColumnWidth()));
        grid.setOnItemClickListener((p, v, pos, id) -> open(pos));
        // долгое OK (или Menu) на карточке — меню: канал, с начала
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            cardMenu(pos);
            return true;
        });
        grid.setOnKeyListener((v, keyCode, e) -> cardKey(grid.getSelectedItemPosition(), keyCode, e));

        shelvesList = findViewById(R.id.shelves);
        shelvesList.setItemsCanFocus(true);
        shelvesList.setAdapter(shelfAdapter);
        grid.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                pendingPrefetch = pos < items.size() ? items.get(pos) : null;
                App.ui.removeCallbacks(prefetch);
                App.ui.postDelayed(prefetch, 900);
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
                App.ui.removeCallbacks(prefetch);
            }
        });

        // Клавиатура ТВ выскакивает при любом фокусе на поле ввода, поэтому поле
        // получает фокус только по пункту «Поиск» и отдаёт его после запроса.
        search.setShowSoftInputOnFocus(false);
        search.setOnClickListener(v -> showKeyboard());
        search.setOnFocusChangeListener((v, has) -> {
            if (!has) setSearchFocusable(false);
        });
        search.setOnEditorActionListener((v, actionId, e) -> {
            if (e != null && e.getAction() != KeyEvent.ACTION_DOWN) return true;
            if (actionId == EditorInfo.IME_ACTION_NEXT
                    || actionId == EditorInfo.IME_ACTION_PREVIOUS) return false;
            runSearch(search.getText().toString().trim());
            return true;
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(Editable e) {
                if (search.getVisibility() != View.VISIBLE || quietText) return;
                App.ui.removeCallbacks(suggest);
                App.ui.postDelayed(suggest, 300); // не на каждую букву
            }
        });

        lastEpoch = Auth.epoch();
        updateAccount();
        if (Auth.loggedIn()) {
            home.performClick();
            home.requestFocus();
        } else {
            setActive(null);
            header.setText("Добро пожаловать");
            showStatus("Вы не вошли в аккаунт.\n\nНажмите «Войти» слева, чтобы видеть свои "
                    + "рекомендации и подписки.\nПоиск работает и без входа.");
            mAccount.requestFocus();
        }
        // обновление с GitHub — чуть позже, когда главная уже загрузилась
        App.ui.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) Updater.checkAuto(this);
        }, 6000);
        // система выгрузила главный экран, пока шёл плеер, — «Канал»/«Похожие» пришли сюда
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handleIntent(i);
    }

    /** Переходы из плеера: канал автора или «Похожие видео». */
    private void handleIntent(Intent i) {
        if (i == null) return;
        String ch = i.getStringExtra(EXTRA_CHANNEL);
        if (ch != null) openChannel(ch, i.getStringExtra(EXTRA_CHANNEL_NAME));
        String rel = i.getStringExtra(EXTRA_RELATED);
        ArrayList<Yt.Item> list = pendingRelated;
        pendingRelated = null;
        if (rel != null && list != null && !list.isEmpty()) {
            push("Похожие: " + rel, c -> {
                Yt.Page p = new Yt.Page();
                p.items.addAll(list);
                return p;
            }, false);
        }
    }

    /** Часы в заголовке: обновляются в начале каждой минуты, пока экран на виду. */
    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            clock.setText(android.text.format.DateFormat.getTimeFormat(MainActivity.this)
                    .format(new java.util.Date()));
            long now = System.currentTimeMillis();
            App.ui.postDelayed(this, 60000 - now % 60000 + 50);
        }
    };

    @Override
    protected void onPause() {
        super.onPause();
        App.ui.removeCallbacks(clockTick);
    }

    @Override
    protected void onResume() {
        super.onResume();
        App.ui.removeCallbacks(clockTick);
        clockTick.run();
        updateAccount();
        if (Auth.epoch() != lastEpoch) { // вошли, вышли или сменили аккаунт в настройках
            accountChanged();
            return;
        }
        // вернулись из плеера — обновить полоски просмотра на видимых карточках
        if (rows) {
            for (int i = 0; i < shelvesList.getChildCount(); i++) {
                Object rt = shelvesList.getChildAt(i).getTag();
                if (!(rt instanceof RowHolder)) continue;
                LinearLayout row = ((RowHolder) rt).row;
                for (int k = 0; k < row.getChildCount(); k++) refreshProgress(row.getChildAt(k));
            }
        } else {
            for (int i = 0; i < grid.getChildCount(); i++) refreshProgress(grid.getChildAt(i));
        }
    }

    private void refreshProgress(View card) {
        Object tag = card.getTag();
        if (!(tag instanceof Holder)) return;
        Holder h = (Holder) tag;
        if (h.pos >= 0 && h.pos < items.size()) h.thumb.setProgress(Resume.progress(items.get(h.pos)));
    }

    /**
     * Клавиши на карточке (сетка и ряды). Удержание OK: на некоторых пультах (и через adb)
     * приходит только событие с флагом long press, без паузы — его надо поймать самим.
     */
    private boolean cardKey(int pos, int keyCode, KeyEvent e) {
        boolean ok = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER;
        if (ok && e.getAction() == KeyEvent.ACTION_DOWN && e.isLongPress()) {
            swallowOkUp = true;
            cardMenu(pos);
            return true;
        }
        if (ok && e.getAction() == KeyEvent.ACTION_UP && swallowOkUp) {
            swallowOkUp = false;
            return true;
        }
        if (keyCode != KeyEvent.KEYCODE_MENU || e.getAction() != KeyEvent.ACTION_DOWN) return false;
        cardMenu(pos);
        return true;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_VOICE && res == RESULT_OK && data != null) {
            ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (r != null && !r.isEmpty()) {
                setSearchText(r.get(0));
                runSearch(r.get(0).trim());
            }
            return;
        }
        if (req == REQ_LOGIN && res == RESULT_OK) {
            Note.show(this, "Вход выполнен", false);
            accountChanged();
            accountMenu(true); // несколько каналов — сразу предложить выбрать
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Пока смотрим видео, память нужнее плееру: из кэша уходят превью, которых нет на
        // экране (видимые карточки свои картинки сохраняют).
        Thumbs.trim();
        App.ui.removeCallbacks(prefetch);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) Thumbs.trim();
    }

    private void updateAccount() {
        String ch = Auth.channelName();
        mAccount.setText(!Auth.loggedIn() ? "Войти" : ch != null ? ch + " ✓" : "Аккаунт ✓");
    }

    /** Аккаунт или канал сменился — всё заново с главной. */
    private void accountChanged() {
        lastEpoch = Auth.epoch();
        Yt.resetSession();
        updateAccount();
        tabs[0].performClick();
        tabs[0].requestFocus();
    }

    /**
     * Меню «Аккаунт»: каналы текущего аккаунта (✓ — выбранный), другие добавленные аккаунты,
     * «Добавить аккаунт» и выход. Плейлисты, подписки и история у каждого канала свои.
     * afterLogin — сразу после входа: показываем, только если у аккаунта больше одного канала.
     */
    private void accountMenu(boolean afterLogin) {
        if (!afterLogin) Note.show(this, "Загружаю каналы…", false);
        int epoch = Auth.epoch();
        App.bg.execute(() -> {
            List<Yt.Channel> list = null;
            String err = null;
            try {
                list = Yt.channels();
            } catch (Exception e) {
                err = e.getMessage();
            }
            List<Yt.Channel> fl = list;
            String fe = err;
            App.ui.post(() -> {
                if (isFinishing() || Auth.epoch() != epoch) return;
                String cur = Auth.pageId();
                if (fl != null) {
                    for (Yt.Channel c : fl) {
                        // почта — подпись аккаунта в списке; повторный вход тем же — без дубля
                        if (!c.byline.isEmpty()) Auth.setLabel(c.byline);
                        if (Auth.channelName() == null && java.util.Objects.equals(c.pageId, cur)) {
                            Auth.setChannel(c.pageId, c.name, false);
                        }
                    }
                    updateAccount();
                }
                if (afterLogin && (fl == null || fl.size() < 2)) return;
                List<String> names = new ArrayList<>();
                List<Runnable> acts = new ArrayList<>();
                if (fl != null) {
                    for (Yt.Channel c : fl) {
                        boolean on = java.util.Objects.equals(c.pageId, cur);
                        names.add((on ? "✓  " : "     ") + c.name
                                + (c.handle.isEmpty() ? "" : "  (" + c.handle + ")"));
                        acts.add(() -> {
                            if (on) return;
                            Auth.setChannel(c.pageId, c.name, true);
                            Note.show(this, "Канал: " + c.name, false);
                            accountChanged();
                        });
                    }
                } else {
                    Note.show(this, "Не удалось получить каналы: " + fe, true);
                }
                if (!afterLogin) {
                    List<Auth.Saved> saved = Auth.saved();
                    for (int i = 0; i < saved.size(); i++) {
                        Auth.Saved sv = saved.get(i);
                        String who = sv.label.isEmpty() ? "Аккаунт " + (i + 2) : sv.label;
                        names.add("⇄  " + who + (sv.channel.isEmpty() || sv.channel.equals(who)
                                ? "" : "  (" + sv.channel + ")"));
                        int fi = i;
                        acts.add(() -> {
                            Auth.switchTo(fi);
                            Note.show(this, "Аккаунт: " + who, false);
                            accountChanged();
                        });
                    }
                    names.add("＋  Добавить аккаунт");
                    acts.add(() -> startActivityForResult(new Intent(this, LoginActivity.class),
                            REQ_LOGIN));
                    names.add("Выйти из этого аккаунта");
                    acts.add(() -> {
                        AlertDialog cd = new AlertDialog.Builder(this,
                                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle("Выйти из аккаунта?")
                                .setMessage("Чтобы войти снова, понадобится новый код на yt.be/activate.")
                                .setPositiveButton("Выйти", (x, w) -> {
                                    Auth.logout();
                                    Note.show(this, Auth.loggedIn()
                                            ? "Вы вышли. Текущий аккаунт: " + (Auth.label() != null
                                            ? Auth.label() : "следующий") : "Вы вышли из аккаунта", false);
                                    accountChanged();
                                })
                                .setNegativeButton("Отмена", null)
                                .show();
                        android.widget.Button no = cd.getButton(AlertDialog.BUTTON_NEGATIVE);
                        if (no != null) no.requestFocus();
                    });
                }
                String label = Auth.label();
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(afterLogin ? "От какого канала смотреть?"
                                : label != null ? label : "Аккаунт")
                        .setItems(names.toArray(new String[0]), (d, w) -> acts.get(w).run())
                        .show();
            });
        });
    }

    @Override
    public void onBackPressed() {
        if (!back.isEmpty()) {
            restore(back.pop());
            return;
        }
        if (grid.hasFocus() || shelvesList.hasFocus() || search.hasFocus()) {
            if (activeTab != null) activeTab.requestFocus();
            else tabs[0].requestFocus();
            return;
        }
        super.onBackPressed();
    }

    // ---------------- навигация ----------------

    private void openFeed(TextView tab, String title, String browseId) {
        openSource(tab, title, c -> Yt.browse(browseId, c), !browseId.equals("FEwhat_to_watch"));
        // «Смотреть позже» и «Понравившиеся» — тоже плейлисты: смотрятся подряд
        queueMode = browseId.startsWith("VL");
    }

    private void openSource(TextView tab, String title, Source s, boolean needLogin) {
        back.clear();
        search.setVisibility(View.GONE);
        if (needLogin && !Auth.loggedIn()) {
            setActive(tab);
            header.setText(title);
            clear();
            showStatus("Нужен вход в аккаунт — пункт «Войти» в меню слева.");
            return;
        }
        show(tab, title, s);
    }

    private void showSearch(TextView tab) {
        back.clear();
        setActive(tab);
        header.setText("Поиск");
        search.setVisibility(View.VISIBLE);
        suggest.run();
        setSearchFocusable(true);
        search.requestFocus();
        search.setSelection(search.length());
        showKeyboard();
        if (!searchResults || items.isEmpty() || source == null) {
            clear();
            showStatus("Введите запрос и нажмите OK на клавиатуре");
        }
    }

    private void setSearchFocusable(boolean f) {
        search.setFocusable(f);
        search.setFocusableInTouchMode(f);
    }

    private void showKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(search, InputMethodManager.SHOW_FORCED);
    }

    private void runSearch(String q) {
        if (q.isEmpty()) return;
        App.addSearch(q);
        App.ui.removeCallbacks(suggest);
        suggestGen++; // запоздавшие подсказки уже не нужны
        chipsScroll.setVisibility(View.GONE); // место — под результаты; вернутся при правке запроса
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
        show(tabs[2], "Поиск: " + q, c -> Yt.search(q, c));
        focusGridOnLoad = true;
        tabs[2].requestFocus(); // пока грузится — фокус на «Поиск», потом на результаты
    }

    // ---------------- подсказки поиска ----------------

    /** Пустое поле — история и голосовой ввод; есть текст — подсказки YouTube. */
    private final Runnable suggest = () -> {
        final String q = search.getText().toString().trim();
        final int g = ++suggestGen;
        if (q.isEmpty()) {
            showChips(App.searchHistory(), true);
            return;
        }
        Suggest.EXEC.execute(() -> {
            if (g != suggestGen) return; // пока ждали, ввели ещё буквы
            List<String> list = Suggest.get(q);
            App.ui.post(() -> {
                if (g == suggestGen && search.getVisibility() == View.VISIBLE) showChips(list, false);
            });
        });
    };

    private void setSearchText(String q) {
        quietText = true;
        search.setText(q);
        quietText = false;
    }

    private boolean voiceAvailable() {
        return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .resolveActivity(getPackageManager()) != null;
    }

    private void showChips(List<String> list, boolean history) {
        chips.removeAllViews();
        int left = tabs[2].getId();
        if (history && voiceAvailable()) {
            addChip("🎤  Голосом", v -> {
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
                        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Что найти на YouTube?");
                try {
                    startActivityForResult(i, REQ_VOICE);
                } catch (Exception e) {
                    Note.show(this, "Голосовой ввод недоступен", false);
                }
            });
        }
        for (String q : list) {
            if (chips.getChildCount() >= 14) break;
            addChip((history ? "↺  " : "") + q, v -> {
                setSearchText(q);
                runSearch(q);
            });
        }
        if (history && !list.isEmpty()) {
            addChip("Очистить историю", v -> {
                App.clearSearchHistory();
                suggest.run();
            });
        }
        if (chips.getChildCount() > 0) chips.getChildAt(0).setNextFocusLeftId(left);
        chipsScroll.setVisibility(chips.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        chipsScroll.scrollTo(0, 0);
    }

    private void addChip(String text, View.OnClickListener click) {
        TextView c = (TextView) LayoutInflater.from(this).inflate(R.layout.item_chip, chips, false);
        c.setText(text);
        c.setOnClickListener(click);
        chips.addView(c);
    }

    private void open(int pos) {
        if (pos < 0 || pos >= items.size()) return;
        Yt.Item it = items.get(pos);
        if (it.type == Yt.PLAYLIST) {
            String id = it.id;
            // миксы (RD…) ТВ-клиент не открывает — их отдаёт веб-клиент
            Source s = id.startsWith("RD") ? c -> Yt.mix(id) : c -> Yt.browse("VL" + id, c);
            push(it.title, s, true);
            return;
        }
        if (it.type == Yt.CHANNEL) {
            openChannel(it.id, it.title);
            return;
        }
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra(PlayerActivity.EXTRA_ID, it.id);
        i.putExtra(PlayerActivity.EXTRA_TITLE, it.title);
        i.putExtra(PlayerActivity.EXTRA_KIDS, it.kids);
        if (queueMode) { // следующие видео плейлиста — для автовоспроизведения
            ArrayList<String> qi = new ArrayList<>(), qt = new ArrayList<>();
            for (int k = pos + 1; k < items.size() && qi.size() < 100; k++) {
                Yt.Item n = items.get(k);
                if (n.type != Yt.VIDEO) continue;
                qi.add(n.id);
                qt.add(n.title);
            }
            i.putStringArrayListExtra(PlayerActivity.EXTRA_QUEUE, qi);
            i.putStringArrayListExtra(PlayerActivity.EXTRA_QUEUE_TITLES, qt);
        }
        startActivity(i);
    }

    /** id канала по видео: из разобранного NewPipe потока (обычно уже в кэше), иначе — player. */
    private void findChannel(Yt.Item it, String name) {
        App.bg.execute(() -> {
            String id = null;
            try {
                String url = Streams.get(it.id).getUploaderUrl();
                int i = url == null ? -1 : url.indexOf("/channel/");
                if (i >= 0) id = url.substring(i + 9).split("[/?]")[0];
            } catch (Exception ignored) {
            }
            if (id == null || !id.startsWith("UC")) {
                try {
                    id = Json.path(Yt.call("player", Json.obj("videoId", it.id,
                            "racyCheckOk", true, "contentCheckOk", true)), "videoDetails")
                            .optString("channelId", null);
                } catch (Exception ignored) {
                }
            }
            String found = id;
            App.ui.post(() -> {
                if (isFinishing()) return;
                if (found == null || !found.startsWith("UC")) {
                    Note.show(this, "Не удалось найти канал", false);
                    return;
                }
                it.channelId = found;
                openChannel(found, name);
            });
        });
    }

    private void openChannel(String cid, String name) {
        if (cid == null) return;
        String title = name == null || name.isEmpty() ? "Канал" : name;
        push(title, c -> Yt.channel(cid, c), false);
        channelId = cid; // после push: show() сбрасывает сведения о прежней странице
        channelTitle = title;
    }

    /** Заголовок страницы канала: название и «✓ вы подписаны». */
    private void updateChannelHeader() {
        if (channelId == null) return;
        header.setText(channelTitle + (Boolean.TRUE.equals(subscribed) ? "   ✓ вы подписаны" : ""));
    }

    /** Подписаться на канал или отписаться (из меню карточки). */
    private void setSubscribed(String cid, String name, boolean on) {
        App.bg.execute(() -> {
            String err = null;
            try {
                Yt.subscribe(cid, on);
            } catch (Exception e) {
                err = e.getMessage();
            }
            String fe = err;
            App.ui.post(() -> {
                if (isFinishing()) return;
                if (fe != null) {
                    Note.show(this, "Не удалось: " + fe, true);
                    return;
                }
                Note.show(this, (on ? "Вы подписались на " : "Вы отписались от ")
                        + (name == null ? "канал" : "«" + name + "»"), false);
                if (cid.equals(channelId)) {
                    subscribed = on;
                    updateChannelHeader();
                }
            });
        });
    }

    /** Открыть канал/плейлист поверх текущего списка; «Назад» вернёт к нему на то же место. */
    private void push(String title, Source s, boolean queue) {
        Screen cur = new Screen();
        cur.source = source;
        cur.tab = activeTab;
        cur.title = header.getText().toString();
        cur.next = next;
        cur.queue = queueMode;
        cur.rows = rows;
        cur.items = new ArrayList<>(items);
        cur.shelfNext = new java.util.HashMap<>(shelfNext);
        cur.pos = Math.max(0, currentPos());
        cur.channelId = channelId;
        cur.channelTitle = channelTitle;
        cur.subscribed = subscribed;
        cur.search = search.getVisibility() == View.VISIBLE;
        if (back.size() >= 5) back.removeLast(); // глубже не нужно, а память дороже
        back.push(cur);
        show(activeTab, title, s);
        // канал, плейлист, похожие — без поля поиска со старым запросом; «Назад» его вернёт
        search.setVisibility(View.GONE);
        chipsScroll.setVisibility(View.GONE);
        searchResults = false;
        queueMode = queue;
        focusGridOnLoad = true;
    }

    private void restore(Screen s) {
        show(s.tab, s.title, null);
        if (s.search) search.setVisibility(View.VISIBLE);
        searchResults = s.search;
        focusGridOnLoad = false;
        source = s.source;
        next = s.next;
        queueMode = s.queue;
        for (Yt.Item it : s.items) {
            if (ids.add(Yt.key(it))) items.add(it);
        }
        rows = s.rows;
        if (s.shelfNext != null) shelfNext.putAll(s.shelfNext);
        channelId = s.channelId;
        channelTitle = s.channelTitle;
        subscribed = s.subscribed;
        updateChannelHeader();
        rebuildShelves();
        applyMode();
        adapter.notifyDataSetChanged();
        if (items.isEmpty()) { // там была ошибка или пусто — пробуем загрузить заново
            loadMore();
            return;
        }
        status.setVisibility(View.GONE);
        focusItem(Math.min(s.pos, items.size() - 1));
    }

    private int currentPos() {
        return rows ? focusedPos : grid.getSelectedItemPosition();
    }

    /** Фокус на карточку pos — в сетке или в нужном ряду. */
    private void focusItem(int pos) {
        if (!rows) {
            grid.requestFocus();
            grid.setSelection(Math.max(0, pos));
            return;
        }
        int si = 0, k = 0;
        for (int s = 0; s < shelves.size(); s++) {
            int at = shelves.get(s).idx.indexOf(pos);
            if (at >= 0) {
                si = s;
                k = at;
                break;
            }
        }
        shelvesList.setSelection(si);
        focusCardLater(si, k, 0);
    }

    /**
     * Фокус на карточку k ряда s — после раскладки списка: раньше нельзя, ListView при
     * раскладке отдаёт фокус первой видимой карточке выбранного ряда.
     */
    private void focusCardLater(int s, int k, int tries) {
        shelvesList.post(() -> {
            if (shelvesList.isLayoutRequested() && tries < 10) {
                focusCardLater(s, k, tries + 1);
                return;
            }
            View rowView = shelvesList.getChildAt(s - shelvesList.getFirstVisiblePosition());
            if (rowView == null || !(rowView.getTag() instanceof RowHolder)) return;
            LinearLayout row = ((RowHolder) rowView.getTag()).row;
            View card = row.getChildAt(Math.min(k, row.getChildCount() - 1));
            if (card != null) card.requestFocus();
        });
    }

    /** Полки из items: новая полка там, где меняется заголовок раздела. */
    private void rebuildShelves() {
        shelves.clear();
        if (rows) {
            Shelf cur = null;
            for (int i = 0; i < items.size(); i++) {
                String sec = items.get(i).section;
                if (cur == null || !java.util.Objects.equals(cur.title, sec)) {
                    cur = new Shelf();
                    cur.title = sec;
                    shelves.add(cur);
                }
                cur.idx.add(i);
            }
        }
        shelfAdapter.notifyDataSetChanged();
    }

    private void applyMode() {
        grid.setVisibility(rows ? View.GONE : View.VISIBLE);
        shelvesList.setVisibility(rows ? View.VISIBLE : View.GONE);
    }

    private AlertDialog cardDialog;
    private boolean swallowOkUp;

    /** Меню карточки (долгое OK или Menu): открыть канал, смотреть с начала. */
    private void cardMenu(int pos) {
        if (pos < 0 || pos >= items.size()) return;
        if (cardDialog != null && cardDialog.isShowing()) return;
        Yt.Item it = items.get(pos);
        List<String> names = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        if (it.type == Yt.VIDEO || it.type == Yt.SHORT) {
            if (Resume.get(it.id) > 0) {
                names.add("Смотреть с начала");
                acts.add(() -> {
                    Resume.put(it.id, 0, 0);
                    open(pos);
                });
            }
            // В карточках главной со входом ссылки на канал нет — тогда id ищем по видео.
            String ch = it.channel;
            if ((ch == null || ch.isEmpty()) && it.meta != null) {
                int dot = it.meta.indexOf(" • ");
                ch = dot > 0 ? it.meta.substring(0, dot) : null;
            }
            String chName = ch;
            names.add("Канал: " + (chName == null || chName.isEmpty() ? "открыть" : chName));
            acts.add(() -> {
                if (it.channelId != null) openChannel(it.channelId, chName);
                else findChannel(it, chName);
            });
            if (Auth.loggedIn() && it.type == Yt.VIDEO) {
                names.add("Смотреть позже");
                acts.add(() -> PlaylistUi.edit(this, "WL", "Смотреть позже", it.id, true));
                names.add("Добавить в плейлист…");
                acts.add(() -> PlaylistUi.menu(this, it.id, it.title));
            }
        }
        // подписка: на карточке канала или на странице открытого канала
        String subCid = it.type == Yt.CHANNEL ? it.id : channelId;
        String subName = it.type == Yt.CHANNEL ? it.title : channelTitle;
        if (Auth.loggedIn() && subCid != null && subCid.startsWith("UC")) {
            Boolean known = it.type == Yt.CHANNEL && !subCid.equals(channelId) ? null : subscribed;
            if (!Boolean.TRUE.equals(known)) {
                names.add("Подписаться на «" + subName + "»");
                acts.add(() -> setSubscribed(subCid, subName, true));
            }
            if (!Boolean.FALSE.equals(known)) {
                names.add("Отписаться от «" + subName + "»");
                acts.add(() -> setSubscribed(subCid, subName, false));
            }
        }
        if (names.isEmpty()) return;
        cardDialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(it.title)
                .setItems(names.toArray(new String[0]), (d, w) -> acts.get(w).run())
                .show();
    }

    private void setActive(TextView tab) {
        for (TextView t : tabs) t.setActivated(t == tab);
        activeTab = tab;
        // ▲ с верхнего ряда и ◀ с левого столбца — на текущий пункт меню, а не на ближайший.
        int id = tab != null ? tab.getId() : View.NO_ID;
        grid.setNextFocusUpId(id);
        grid.setNextFocusLeftId(id);
        shelfAdapter.notifyDataSetChanged(); // первые карточки рядов: ◀ — на этот пункт
    }

    private void show(TextView tab, String title, Source s) {
        setActive(tab);
        searchResults = tab == tabs[2];
        header.setText(title);
        if (tab != tabs[2]) {
            search.setVisibility(View.GONE);
            chipsScroll.setVisibility(View.GONE);
        }
        clear();
        source = s;
        loadMore();
    }

    private void clear() {
        gen++;
        loading = false;
        source = null;
        next = null;
        queueMode = false;
        emptyStreak = 0;
        items.clear();
        ids.clear();
        rows = false;
        focusedPos = -1;
        rowScroll.clear();
        channelId = null;
        channelTitle = null;
        subscribed = null;
        shelfNext.clear();
        shelfLoading.clear();
        rebuildShelves();
        applyMode();
        adapter.notifyDataSetChanged();
        grid.setSelection(0);
        // заново: иначе новый список рядов откроется на месте, где был выбран ряд старого
        shelvesList.setAdapter(shelfAdapter);
    }

    private void loadMore() {
        if (loading || source == null) return;
        if (!items.isEmpty() && next == null) return;
        loading = true;
        final int g = gen;
        final Source s = source;
        final String cont = next;
        if (items.isEmpty()) showStatus("Загрузка…");
        App.bg.execute(() -> {
            Yt.Page page = null;
            Exception err = null;
            try {
                page = s.load(cont);
            } catch (Exception e) {
                err = e;
            }
            final Yt.Page p = page;
            final Exception fe = err;
            App.ui.post(() -> {
                if (g != gen || isFinishing()) return;
                loading = false;
                if (fe != null) {
                    String msg = "Ошибка загрузки: " + (fe.getMessage() == null
                            ? fe.getClass().getSimpleName() : fe.getMessage());
                    if (items.isEmpty()) showStatus(msg + "\n\nПроверьте интернет и попробуйте ещё раз.");
                    else Note.show(this, msg, false);
                    return;
                }
                int added = 0;
                if (items.isEmpty()) {
                    rows = p.sectioned(); // полками пришла первая страница — показываем рядами
                    applyMode();
                }
                for (Yt.Item it : p.items) {
                    if (!rows) it.section = null; // в сетке разделы не нужны, дубли — отсеять
                    if (ids.add(Yt.key(it))) {
                        items.add(it);
                        added++;
                    }
                }
                next = p.next;
                if (channelId != null && p.subscribed != null) {
                    subscribed = p.subscribed;
                    if (p.title != null && !p.title.isEmpty()) channelTitle = p.title;
                    updateChannelHeader();
                }
                if (rows) {
                    for (java.util.Map.Entry<String, String> e : p.shelfNext.entrySet()) {
                        if (!shelfNext.containsKey(e.getKey())) shelfNext.put(e.getKey(), e.getValue());
                    }
                }
                adapter.notifyDataSetChanged();
                if (rows) rebuildShelves();
                if (focusGridOnLoad && !items.isEmpty()) {
                    focusGridOnLoad = false;
                    focusItem(0);
                }
                if (items.isEmpty() && next == null) {
                    showStatus(p.message != null ? p.message : "Здесь пока пусто");
                } else {
                    status.setVisibility(View.GONE);
                }
                // страница целиком из дублей или скрытых Shorts — подгружаем дальше
                if ((added == 0 || items.size() < 12) && next != null && emptyStreak++ < 4) {
                    loadMore();
                } else if (added > 0) {
                    emptyStreak = 0;
                }
            });
        });
    }

    /**
     * Ряд почти долистан (осталось меньше двух экранов карточек) — догрузить в него ещё
     * карточек: YouTube отдаёт полку порциями, и у каждой полки своё продолжение.
     */
    private void nearRowEnd(int shelf, int lastVisible) {
        if (shelf < 0 || shelf >= shelves.size()) return;
        Shelf sh = shelves.get(shelf);
        if (lastVisible + 8 < sh.idx.size()) return;
        String title = sh.title;
        String tok = title == null ? null : shelfNext.get(title);
        if (tok == null || !shelfLoading.add(title)) return;
        final int g = gen;
        App.bg.execute(() -> {
            Yt.Page page = null;
            try {
                page = Yt.shelfMore(tok);
            } catch (Exception ignored) {
                // сеть моргнула — попробуем при следующей прокрутке
            }
            Yt.Page p = page;
            App.ui.post(() -> {
                if (g != gen || isFinishing()) return;
                shelfLoading.remove(title);
                if (p == null) return;
                // конец ряда сейчас (ряды могли добавиться, но этот — на месте)
                int insertAt = -1;
                for (Shelf x : shelves) {
                    if (title.equals(x.title)) insertAt = x.idx.get(x.idx.size() - 1) + 1;
                }
                if (insertAt < 0) return;
                ArrayList<Yt.Item> add = new ArrayList<>();
                for (Yt.Item it : p.items) {
                    it.section = title;
                    if (ids.add(Yt.key(it))) add.add(it);
                }
                if (add.isEmpty() || p.next == null) shelfNext.remove(title);
                else shelfNext.put(title, p.next);
                if (add.isEmpty()) return;
                items.addAll(insertAt, add);
                if (focusedPos >= insertAt) focusedPos += add.size();
                rebuildShelves();
            });
        });
    }

    /** Ряд, в котором лежит карточка (или null). */
    private static RowHolder rowOf(View card) {
        for (Object v = card.getParent(); v instanceof View; v = ((View) v).getParent()) {
            if (((View) v).getTag() instanceof RowHolder) return (RowHolder) ((View) v).getTag();
        }
        return null;
    }

    private void showStatus(String s) {
        status.setText(s);
        status.setVisibility(View.VISIBLE);
    }

    // ---------------- сетка ----------------

    private static final class Holder {
        RatioImageView thumb;
        TextView title, meta, dur;
        int pos = -1;
        boolean live;
    }

    private Holder newCard(View v) {
        Holder h = new Holder();
        h.thumb = v.findViewById(R.id.thumb);
        h.title = v.findViewById(R.id.title);
        h.meta = v.findViewById(R.id.meta);
        h.dur = v.findViewById(R.id.dur);
        v.setTag(h);
        return h;
    }

    private void bindCard(Holder h, int pos) {
        bindCard(h, pos, true);
    }

    private void bindCard(Holder h, int pos, boolean thumb) {
        h.pos = pos;
        Yt.Item it = items.get(pos);
        h.title.setText(it.title);
        h.meta.setText(it.meta);
        String d = it.type == Yt.PLAYLIST ? (it.id.startsWith("RD") ? "Микс"
                : it.dur.isEmpty() ? "Плейлист" : it.dur) // «28 видео»
                : it.type == Yt.SHORT ? "Shorts" : it.type == Yt.CHANNEL ? "Канал" : it.dur;
        h.dur.setText(d);
        h.dur.setVisibility(d == null || d.isEmpty() ? View.GONE : View.VISIBLE);
        boolean live = isLive(d);
        if (live != h.live) {
            h.live = live;
            h.dur.setBackgroundResource(live ? R.drawable.badge_live : R.drawable.badge_bg);
        }
        // аватар канала квадратный — целиком, а не обрезанным
        h.thumb.setScaleType(it.type == Yt.CHANNEL ? ScaleType.FIT_CENTER : ScaleType.CENTER_CROP);
        h.thumb.setProgress(Resume.progress(it));
        Thumbs.load(h.thumb, thumb ? it.thumb : null);
    }

    /** Плашка «В ЭФИРЕ» / «LIVE» — красная, как на YouTube. */
    private static boolean isLive(String badge) {
        if (badge == null || badge.isEmpty()) return false;
        String u = badge.toUpperCase(java.util.Locale.ROOT);
        return u.contains("ЭФИР") || u.contains("LIVE");
    }

    /**
     * Обложки ряда — только у видимых карточек и пары соседних: в ряду до 40 карточек,
     * а на экране четыре. Ушедшие далеко за край отдают картинку (память слабого ТВ).
     */
    private void rowThumbs(LinearLayout row, int scrollX) {
        int stride = cardWidth + Math.round(10 * getResources().getDisplayMetrics().density);
        int first = stride > 0 ? scrollX / stride : 0;
        for (int k = 0; k < row.getChildCount(); k++) {
            Holder h = (Holder) row.getChildAt(k).getTag();
            if (h.pos < 0 || h.pos >= items.size()) continue;
            if (k >= first - 2 && k < first + 7) Thumbs.load(h.thumb, items.get(h.pos).thumb);
            else if (k < first - 8 || k > first + 14) Thumbs.load(h.thumb, null);
        }
    }

    // ---------------- ряды (полки) ----------------

    private static final class RowHolder {
        TextView title;
        HorizontalScrollView scroll;
        LinearLayout row;
        int shelf = -1;
    }

    private final View.OnClickListener cardClick = v -> open(((Holder) v.getTag()).pos);
    private final View.OnLongClickListener cardLongClick = v -> {
        cardMenu(((Holder) v.getTag()).pos);
        return true;
    };
    private final View.OnKeyListener cardKeys = (v, keyCode, e) ->
            cardKey(((Holder) v.getTag()).pos, keyCode, e);
    private final View.OnFocusChangeListener cardFocus = (v, has) -> {
        if (!has) return;
        int pos = ((Holder) v.getTag()).pos;
        focusedPos = pos;
        if (rows) { // ряд из нескольких карточек не прокручивается — догрузка по фокусу
            RowHolder rh = rowOf(v);
            if (rh != null) nearRowEnd(rh.shelf, rh.row.indexOfChild(v));
        }
        pendingPrefetch = pos >= 0 && pos < items.size() ? items.get(pos) : null;
        App.ui.removeCallbacks(prefetch);
        App.ui.postDelayed(prefetch, 900);
    };

    /**
     * Ряды переиспользуются ListView (на экране 2–3 ряда — и в памяти столько же), карточки
     * внутри ряда — тоже: лишние убираются, недостающие добавляются.
     */
    private final class ShelfAdapter extends BaseAdapter {
        @Override
        public int getCount() { return shelves.size(); }

        @Override
        public Object getItem(int i) { return shelves.get(i); }

        @Override
        public long getItemId(int i) { return i; }

        @Override
        public View getView(int position, View v, ViewGroup parent) {
            RowHolder rh;
            if (v == null) {
                v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_shelf, parent, false);
                rh = new RowHolder();
                rh.title = v.findViewById(R.id.shelf_title);
                rh.scroll = v.findViewById(R.id.shelf_scroll);
                rh.row = v.findViewById(R.id.shelf_row);
                RowHolder fr = rh;
                rh.scroll.setOnScrollChangeListener((sv, x, y, ox, oy) -> {
                    if (fr.shelf >= 0) rowScroll.put(fr.shelf, x);
                    rowThumbs(fr.row, x);
                    int stride = cardWidth + Math.round(10 * getResources().getDisplayMetrics().density);
                    if (stride > 0) nearRowEnd(fr.shelf, x / stride + 4);
                });
                v.setTag(rh);
            } else {
                rh = (RowHolder) v.getTag();
            }
            if (cardWidth <= 0) {
                // 4 карточки на ширину списка, как в сетке; при первой раскладке ширины ещё нет —
                // тогда от экрана: минус меню (210dp) и поля (2×18dp)
                float dp = getResources().getDisplayMetrics().density;
                int w = parent.getWidth();
                if (w <= 0) w = getResources().getDisplayMetrics().widthPixels - Math.round(246 * dp);
                cardWidth = (w - 3 * Math.round(10 * dp)) / 4;
                Thumbs.setTargetWidth(cardWidth);
            }
            Shelf s = shelves.get(position);
            rh.title.setText(s.title == null ? "" : s.title);
            rh.title.setVisibility(s.title == null || s.title.isEmpty() ? View.GONE : View.VISIBLE);
            LinearLayout row = rh.row;
            while (row.getChildCount() > s.idx.size()) row.removeViewAt(row.getChildCount() - 1);
            int gap = Math.round(10 * getResources().getDisplayMetrics().density);
            while (row.getChildCount() < s.idx.size()) {
                View card = LayoutInflater.from(row.getContext()).inflate(R.layout.item_video, row, false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cardWidth,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = gap;
                card.setLayoutParams(lp);
                card.setFocusable(true);
                card.setForeground(getDrawable(R.drawable.grid_selector));
                card.setOnClickListener(cardClick);
                card.setOnLongClickListener(cardLongClick);
                card.setOnKeyListener(cardKeys);
                card.setOnFocusChangeListener(cardFocus);
                newCard(card);
                row.addView(card);
            }
            int left = activeTab != null ? activeTab.getId() : View.NO_ID;
            for (int k = 0; k < s.idx.size(); k++) {
                View card = row.getChildAt(k);
                bindCard((Holder) card.getTag(), s.idx.get(k), false);
                card.setNextFocusLeftId(k == 0 ? left : View.NO_ID);
            }
            rowThumbs(row, rowScroll.get(position, 0));
            if (rh.shelf != position) {
                rh.shelf = position;
                int sx = rowScroll.get(position, 0);
                HorizontalScrollView sc = rh.scroll;
                sc.scrollTo(0, 0);
                if (sx > 0) sc.post(() -> sc.scrollTo(sx, 0));
            }
            if (position >= shelves.size() - 2 && next != null && !loading) {
                App.ui.post(MainActivity.this::loadMore);
            }
            return v;
        }
    }

    private final class Adapter extends BaseAdapter {
        @Override
        public int getCount() { return items.size(); }

        @Override
        public Object getItem(int i) { return items.get(i); }

        @Override
        public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View v, ViewGroup parent) {
            Holder h;
            if (v == null) {
                v = LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.item_video, parent, false);
                h = newCard(v);
            } else {
                h = (Holder) v.getTag();
            }
            bindCard(h, pos);
            if (pos >= items.size() - 8 && next != null && !loading) {
                App.ui.post(MainActivity.this::loadMore);
            }
            return v;
        }
    }
}
