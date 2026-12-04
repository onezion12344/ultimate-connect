package ai.onezion.phoneclip;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Transparent one-shot trigger for the Quick Settings snapshot tile. */
public class CaptureNowActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = new Intent(ScreenTimeAccessibilityService.ACTION_CAPTURE_NOW);
        i.setPackage(getPackageName());
        sendBroadcast(i);
        finish();
    }
}
