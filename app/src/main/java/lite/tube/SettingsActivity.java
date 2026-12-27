package lite.tube;

import android.content.Intent;
import android.os.Bundle;
import android.preference.MultiSelectListPreference;
import android.preference.Preference;
import android.preference.PreferenceActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Настройки на встроенном в Android PreferenceActivity — без androidx.preference. */
@SuppressWarnings("deprecation")
public final class SettingsActivity extends PreferenceActivity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle(R.string.tab_settings);
        addPreferencesFromResource(R.xml.prefs);
        int side = Math.round(24 * getResources().getDisplayMetrics().density);
        getListView().setPadding(side, 0, side, side / 2);
        getListView().setSelector(R.drawable.list_focus);
        getListView().setDivider(null);

        findPreference("account").setOnPreferenceClickListener(p -> {
            if (Auth.loggedIn()) {
                confirmLogout();
            } else {
                startActivity(new Intent(this, LoginActivity.class));
            }
            return true;
        });

        android.preference.ListPreference q =
                (android.preference.ListPreference) findPreference("max_height");
        if (q.getValue() == null) q.setValue(String.valueOf(App.maxHeight()));

        // Кодек: только те, что ТВ декодирует аппаратно (H.264 — всегда).
        android.preference.ListPreference codec =
                (android.preference.ListPreference) findPreference("codec");
        List<CharSequence> names = new ArrayList<>(), keys = new ArrayList<>();
        CharSequence[] n0 = codec.getEntries(), k0 = codec.getEntryValues();
        for (int i = 0; i < k0.length; i++) {
            if (Streams.hasDecoder(k0[i].toString())) {
                names.add(n0[i]);
                keys.add(k0[i]);
            }
        }
        codec.setEntries(names.toArray(new CharSequence[0]));
        codec.setEntryValues(keys.toArray(new CharSequence[0]));
        if (!keys.contains(App.codec())) codec.setValue(Streams.AVC);
        codec.setOnPreferenceChangeListener((p, v) -> {
            p.setSummary(codecSummary(v.toString()));
            return true;
        });
        codec.setSummary(codecSummary(App.codec()));

        MultiSelectListPreference cats = (MultiSelectListPreference) findPreference("sb_cats");
        cats.setOnPreferenceChangeListener((p, v) -> {
            @SuppressWarnings("unchecked") Set<String> s = (Set<String>) v;
            p.setSummary(catsSummary(s));
            return true;
        });
        cats.setSummary(catsSummary(SponsorBlock.categories()));

        findPreference("clear_search").setOnPreferenceClickListener(p -> {
            App.clearSearchHistory();
            Note.show(this, "История поиска очищена", false);
            return true;
        });
        findPreference("update_now").setOnPreferenceClickListener(p -> {
            Updater.check(this, true);
            return true;
        });
        Preference subsLang = findPreference("subs_lang");
        subsLang.setOnPreferenceClickListener(p -> {
            subsLangDialog();
            return true;
        });
        updateSubsLang();

        String ver = "?";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        findPreference("about").setSummary("LiteTube " + ver
                + " • NewPipeExtractor + Media3 ExoPlayer + SponsorBlock");
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAccount();
    }

    private void updateAccount() {
        Preference p = findPreference("account");
        if (Auth.loggedIn()) {
            p.setTitle("Выйти из аккаунта");
            String ch = Auth.channelName(), who = Auth.label();
            p.setSummary((who != null ? who + ". " : "Вход выполнен. ")
                    + (ch != null ? "Канал: " + ch + ". " : "")
                    + "Нажмите, чтобы выйти. Сменить или добавить аккаунт — пункт с именем "
                    + "канала внизу меню слева");
        } else {
            p.setTitle("Войти в аккаунт");
            p.setSummary("По коду на yt.be/activate — пароль на ТВ вводить не нужно");
        }
    }

    /**
     * Выход — только после подтверждения: пункт стоит первым, и случайное OK пультом
     * иначе стирает вход (вернуть его можно лишь новым кодом на yt.be/activate).
     */
    private void confirmLogout() {
        String who = Auth.label();
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                .setTitle("Выйти из аккаунта?")
                .setMessage((who != null ? who + "\n\n" : "")
                        + "Чтобы войти снова, понадобится новый код на yt.be/activate.")
                .setPositiveButton("Выйти", (x, w) -> {
                    Auth.logout(); // если добавлены другие аккаунты — текущим станет следующий
                    Note.show(this, Auth.loggedIn() ? "Вы вышли. Текущий аккаунт: "
                            + (Auth.label() != null ? Auth.label() : "следующий")
                            : "Вы вышли из аккаунта", false);
                    updateAccount();
                })
                .setNegativeButton("Отмена", null)
                .show();
        android.widget.Button no = d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE);
        if (no != null) no.requestFocus();
    }

    /** Язык субтитров: выключены, язык интерфейса или английский. */
    private void subsLangDialog() {
        String ui = App.lang();
        String uiName = Subs.langName(ui);
        final String[] keys = {"", ui, "en"};
        final String[] names = {"Выключены", uiName + " (если есть у видео)", Subs.langName("en")};
        String cur = App.subsLang();
        if (cur.startsWith(">")) cur = cur.substring(1);
        int checked = java.util.Arrays.asList(keys).indexOf(cur);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Субтитры по умолчанию")
                .setSingleChoiceItems(names, checked, (d, w) -> {
                    d.dismiss();
                    App.setSubsLang(keys[w]);
                    updateSubsLang();
                }).show();
    }

    private void updateSubsLang() {
        String k = App.subsLang();
        findPreference("subs_lang").setSummary(k.isEmpty() ? "Выключены (включаются в плеере: ▼ → Субтитры)"
                : Subs.langName(k.startsWith(">") ? k.substring(1) : k));
    }

    private static String codecSummary(String key) {
        return Streams.codecName(key) + " при наличии нужного разрешения. "
                + "Для отдельного видео нажмите ▼ и выберите «Качество».";
    }

    private static String catsSummary(Set<String> s) {
        if (s == null || s.isEmpty()) return "Ничего";
        List<String> names = new ArrayList<>();
        for (String c : SponsorBlock.CATS) if (s.contains(c)) names.add(SponsorBlock.name(c));
        return android.text.TextUtils.join(", ", names);
    }
}
