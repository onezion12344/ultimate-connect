package ai.onezion.phoneclip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Collections;

/**
 * POST {base}/chat/completions with a base64 WAV as an input_audio part.
 * Used when the provider accepts audio through chat rather than the dedicated
 * transcriptions endpoint. Chat has no verbose_json, so the whole answer is a
 * single piece covering the chunk.
 */
final class ChatAudioSegmentTranscriber implements SegmentTranscriber {
    private final String base;
    private final String key;
    private final String model;

    ChatAudioSegmentTranscriber(String base, String key, String model) {
        this.base = base;
        this.key = key;
        this.model = model;
    }

    @Override public VerboseJson.Result transcribe(File wav) throws Exception {
        // The WAV is base64-encoded while it streams into the JSON body.
        TranscribeRequest.Request request =
                TranscribeRequest.chatAudio(base, key, model, wav);
        String body = TranscribeHttp.post(request);
        JSONObject json = new JSONObject(body);
        JSONArray choices = json.optJSONArray("choices");
        String text = "";
        if (choices != null && choices.length() > 0) {
            JSONObject message = choices.getJSONObject(0).optJSONObject("message");
            if (message != null) text = message.optString("content", "");
        }
        return new VerboseJson.Result(text, Collections.emptyList());
    }
}
