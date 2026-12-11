package lite.tube;

import android.content.Intent;
import android.os.Bundle;
import android.preference.MultiSelectListPreference;
import android.preference.Preference;
import android.preference.PreferenceActivity;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Настройки на встроенном в Android PreferenceActivity — без androidx.preference. */
@SuppressWarnings("deprecation")
public final class SettingsActivity extends PreferenceActivity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        addPreferencesFromResource(R.xml.prefs);

        findPreference("account").setOnPreferenceClickListener(p -> {
            if (Auth.loggedIn()) {
                Auth.logout(); // если добавлены другие аккаунты — текущим станет следующий
                Toast.makeText(this, Auth.loggedIn() ? "Вы вышли. Текущий аккаунт: "
                        + (Auth.label() != null ? Auth.label() : "следующий")
                        : "Вы вышли из аккаунта", Toast.LENGTH_SHORT).show();
                updateAccount();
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

    private static String codecSummary(String key) {
        return Streams.codecName(key) + " — если у видео есть такая дорожка нужного разрешения. "
                + "У VP9 и AV1 битрейт обычно ниже: меньше трафика и меньше занимает буфер. "
                + "Любую дорожку с битрейтом можно выбрать в плеере: ▼ → Качество";
    }

    private static String catsSummary(Set<String> s) {
        if (s == null || s.isEmpty()) return "Ничего";
        List<String> names = new ArrayList<>();
        for (String c : SponsorBlock.CATS) if (s.contains(c)) names.add(SponsorBlock.name(c));
        return android.text.TextUtils.join(", ", names);
    }
}
