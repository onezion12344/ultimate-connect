package ai.onezion.phoneclip;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Synthetic FLAG_SECURE surface for capture tests. It contains no personal
 * data; it exists so we can verify root screencap / accessibility behavior
 * without opening a banking or password app.
 *
 * adb shell am start -n ai.onezion.phoneclip/.SecureProbeActivity
 */
public class SecureProbeActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 48, 48, 48);

        TextView title = new TextView(this);
        title.setText("SECURE-PROBE-1234");
        title.setTextSize(28);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView note = new TextView(this);
        note.setText("FLAG_SECURE is active.\nThis screen is synthetic; no real data.");
        note.setTextSize(14);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, 24, 0, 0);
        root.addView(note);

        TextView close = new TextView(this);
        close.setText("返回");
        close.setTextSize(16);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, 36, 0, 0);
        close.setOnClickListener(v -> finish());
        root.addView(close);

        setContentView(root);
    }
}
