package lite.tube;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class LoginActivity extends Activity {
    private TextView code, status;
    private volatile boolean alive = true;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_login);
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
                ui(() -> {
                    code.setText(R.string.login_placeholder);
                    status.setText(R.string.login_retry);
                });
                if (!sleep(5000)) return;
                continue;
            }
            final String host = d.url.replaceFirst("^https?://(www\\.)?", "");
            ui(() -> {
                code.setText(d.user);
                String until = android.text.format.DateFormat.getTimeFormat(this)
                        .format(new java.util.Date(d.expiresAt));
                status.setText(host.isEmpty() || host.equals(getString(R.string.login_url))
                        ? getString(R.string.login_until, until)
                        : getString(R.string.login_other_url, until, host));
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
                        ui(() -> status.setText(R.string.login_denied));
                        if (!sleep(3000)) return;
                        break;
                    }
                    ui(() -> status.setText(R.string.login_wait));
                }
            }
            ui(() -> {
                code.setText(R.string.login_placeholder);
                status.setText(R.string.login_request);
            });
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
