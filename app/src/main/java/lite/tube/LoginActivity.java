package lite.tube;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class LoginActivity extends Activity {
    private TextView url, code, status;
    private volatile boolean alive = true;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_login);
        url = findViewById(R.id.url);
        code = findViewById(R.id.code);
        status = findViewById(R.id.status);
        Thread t = new Thread(this::flow, "login");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        super.onDestroy();
    }

    private void ui(Runnable r) {
        App.ui.post(() -> {
            if (alive && !isFinishing()) r.run();
        });
    }

    private void flow() {
        Auth.bootstrap();
        while (alive) {
            Auth.DeviceCode d;
            try {
                d = Auth.requestCode();
            } catch (Exception e) {
                ui(() -> status.setText("Не удалось получить код: " + e.getMessage()
                        + "\nПовтор через 5 секунд…"));
                if (!sleep(5000)) return;
                continue;
            }
            final String host = d.url.replaceFirst("^https?://(www\\.)?", "");
            ui(() -> {
                code.setText(d.user);
                url.setText("yt.be/activate");
                status.setText("Или: " + host + "\nЖдём подтверждения… Код действует 30 минут. "
                        + "«Назад» — отмена.");
            });
            while (alive && System.currentTimeMillis() < d.expiresAt) {
                if (!sleep(d.interval * 1000L)) return;
                try {
                    if (Auth.poll(d)) {
                        ui(() -> {
                            setResult(RESULT_OK);
                            finish();
                        });
                        return;
                    }
                } catch (Auth.Expired e) {
                    break; // запросим новый код
                } catch (Exception e) {
                    String m = e.getMessage();
                    if ("access_denied".equals(m)) {
                        ui(() -> status.setText("Вход отклонён. Получаем новый код…"));
                        if (!sleep(3000)) return;
                        break;
                    }
                    ui(() -> status.setText("Сеть: " + m + "\nПродолжаем ждать…"));
                }
            }
        }
    }

    private boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return alive;
        } catch (InterruptedException e) {
            return false;
        }
    }
}
