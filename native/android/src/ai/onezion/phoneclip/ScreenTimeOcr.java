package ai.onezion.phoneclip;

import android.graphics.Bitmap;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * On-device OCR fallback. The Chinese model also reads Latin text, so one
 * bundled recognizer covers the owner's mixed-language screens. No Play
 * Services download and no network: frames never leave the phone.
 */
final class ScreenTimeOcr {
    interface Callback { void onText(String text); }

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static TextRecognizer client;

    private ScreenTimeOcr() {}

    static void recognize(Bitmap bitmap, Callback cb) {
        if (bitmap == null) {
            cb.onText("");
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            cb.onText("");
            return;
        }
        try {
            if (client == null) {
                client = TextRecognition.getClient(
                        new ChineseTextRecognizerOptions.Builder().build());
            }
            InputImage image = InputImage.fromBitmap(bitmap, 0);
            client.process(image)
                    .addOnSuccessListener(result -> {
                        try {
                            cb.onText(flatten(result));
                        } finally {
                            BUSY.set(false);
                        }
                    })
                    .addOnFailureListener(e -> {
                        BUSY.set(false);
                        cb.onText("");
                    });
        } catch (Throwable t) {
            BUSY.set(false);
            cb.onText("");
        }
    }

    private static String flatten(Text text) {
        StringBuilder sb = new StringBuilder();
        for (Text.TextBlock block : text.getTextBlocks()) {
            String line = block.getText();
            if (line == null) continue;
            if (sb.length() + line.length() > 4_000) break;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString().trim();
    }
}
