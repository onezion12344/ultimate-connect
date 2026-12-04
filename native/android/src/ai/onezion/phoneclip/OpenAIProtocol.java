package ai.onezion.phoneclip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** OpenAI-compatible JSON parsing/formatting. Pure Java. */
final class OpenAIProtocol {
    static final int MAX_BODY = 16 * 1024 * 1024;
    static final int DEFAULT_MAX_TOKENS = 256;
    static final int MAX_TOKENS_LIMIT = 1024;
    static final float DEFAULT_TEMPERATURE = 0.2f;

    private static final Pattern DATA_URI =
            Pattern.compile("^data:image/(jpeg|png);base64,(.*)$", Pattern.DOTALL);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    static final class ApiException extends Exception {
        final int status;
        final String code;

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    static final class ChatRequest {
        final String text;
        final byte[] image;
        final String imageMime;
        final int maxTokens;
        final float temperature;

        ChatRequest(String text, byte[] image, String imageMime,
                    int maxTokens, float temperature) {
            this.text = text;
            this.image = image;
            this.imageMime = imageMime;
            this.maxTokens = maxTokens;
            this.temperature = temperature;
        }
    }

    static ChatRequest parseChat(String body, String modelId) throws ApiException {
        JSONObject o;
        try {
            o = new JSONObject(body);
        } catch (Exception e) {
            throw new ApiException(400, "invalid_json", "请求体不是合法 JSON");
        }

        String model = o.optString("model", "");
        if (!model.isEmpty() && !model.equals(modelId)) {
            throw new ApiException(404, "model_not_found", "未找到模型");
        }
        if (o.optBoolean("stream", false)) {
            throw new ApiException(400, "stream_unsupported", "S1 不支持流式响应");
        }

        int maxTokens = o.has("max_tokens")
                ? o.optInt("max_tokens", DEFAULT_MAX_TOKENS) : DEFAULT_MAX_TOKENS;
        maxTokens = Math.max(1, Math.min(MAX_TOKENS_LIMIT, maxTokens));
        double temp = o.has("temperature")
                ? o.optDouble("temperature", DEFAULT_TEMPERATURE) : DEFAULT_TEMPERATURE;
        if (Double.isNaN(temp)) temp = DEFAULT_TEMPERATURE;
        temp = Math.max(0, Math.min(2, temp));

        JSONArray messages = o.optJSONArray("messages");
        if (messages == null || messages.length() == 0) {
            throw new ApiException(400, "invalid_request", "messages 不能为空");
        }
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            String role = m == null ? "" : m.optString("role");
            if (!"system".equals(role) && !"user".equals(role) && !"assistant".equals(role)) {
                throw new ApiException(400, "invalid_request", "不支持的 role: " + role);
            }
        }
        JSONObject last = messages.optJSONObject(messages.length() - 1);
        if (last == null || !"user".equals(last.optString("role"))) {
            throw new ApiException(400, "invalid_request", "最后一条消息必须是 user");
        }

        StringBuilder text = new StringBuilder();
        byte[] image = null;
        String mime = null;
        Object content = last.opt("content");
        if (content instanceof String) {
            text.append((String) content);
        } else if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.optJSONObject(i);
                String type = p == null ? "" : p.optString("type");
                if ("text".equals(type)) {
                    if (text.length() > 0) text.append('\n');
                    text.append(p.optString("text", ""));
                } else if ("image_url".equals(type)) {
                    if (image != null) {
                        throw new ApiException(400, "too_many_images", "一次只能传一张图片");
                    }
                    JSONObject iu = p.optJSONObject("image_url");
                    String url = iu == null ? "" : iu.optString("url", "");
                    Matcher m = DATA_URI.matcher(url);
                    if (!m.matches()) {
                        throw new ApiException(400, "image_url_unsupported",
                                "image_url 只接受 data:image/(jpeg|png);base64");
                    }
                    String b64 = m.group(2).replaceAll("\\s", "");
                    try {
                        image = Base64.getDecoder().decode(b64);
                    } catch (IllegalArgumentException e) {
                        throw new ApiException(400, "invalid_request", "图片 base64 解码失败");
                    }
                    if (image.length == 0) {
                        throw new ApiException(400, "invalid_request", "图片为空");
                    }
                    mime = "image/" + m.group(1);
                } else {
                    throw new ApiException(400, "invalid_request", "不支持的 content 类型: " + type);
                }
            }
        } else {
            throw new ApiException(400, "invalid_request", "content 必须是字符串或数组");
        }
        if (text.toString().trim().isEmpty()) {
            throw new ApiException(400, "invalid_request", "最后一条 user 消息必须包含文本");
        }
        return new ChatRequest(text.toString(), image, mime, maxTokens, (float) temp);
    }

    static String chatResponse(String id, String modelId, String content,
                               String finishReason, long created,
                               int promptTokens, int completionTokens) {
        return json(() -> {
            JSONObject message = new JSONObject()
                    .put("role", "assistant")
                    .put("content", content);
            JSONObject choice = new JSONObject()
                    .put("index", 0)
                    .put("message", message)
                    .put("finish_reason", finishReason == null ? "stop" : finishReason);
            JSONObject usage = new JSONObject()
                    .put("prompt_tokens", promptTokens)
                    .put("completion_tokens", completionTokens)
                    .put("total_tokens", promptTokens + completionTokens);
            return new JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion")
                    .put("created", created)
                    .put("model", modelId)
                    .put("choices", new JSONArray().put(choice))
                    .put("usage", usage)
                    .toString();
        });
    }

    static String error(String message, String code) {
        return json(() -> {
            JSONObject err = new JSONObject()
                    .put("message", message)
                    .put("type", "invalid_request_error")
                    .put("code", code);
            return new JSONObject().put("error", err).toString();
        });
    }

    static String models(String modelId) {
        return json(() -> {
            JSONObject m = new JSONObject()
                    .put("id", modelId)
                    .put("object", "model")
                    .put("owned_by", "phoneclip")
                    .put("created", 0);
            return new JSONObject()
                    .put("object", "list")
                    .put("data", new JSONArray().put(m))
                    .toString();
        });
    }

    static String health(String modelId, String backend, boolean loaded,
                         int port, long uptimeSec) {
        return json(() -> new JSONObject()
                .put("ok", true)
                .put("model", modelId)
                .put("backend", backend == null ? "" : backend)
                .put("loaded", loaded)
                .put("port", port)
                .put("uptimeSec", uptimeSec)
                .toString());
    }

    private interface Json {
        String build() throws org.json.JSONException;
    }

    private static String json(Json builder) {
        try {
            return builder.build();
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static String newCompletionId() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder("chatcmpl-");
        for (byte x : b) {
            sb.append(HEX[(x >> 4) & 0xf]).append(HEX[x & 0xf]);
        }
        return sb.toString();
    }

    private OpenAIProtocol() {}
}
