package ai.onezion.phoneclip;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

final class Config {
    private static final String NAME = "phoneclip";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    static String server(Context c) {
        return clean(prefs(c).getString("server", ""));
    }

    static String token(Context c) {
        return clean(prefs(c).getString("token", ""));
    }

    static long lastRev(Context c) { return prefs(c).getLong("lastRev", -1); }
    static void setLastRev(Context c, long rev) { prefs(c).edit().putLong("lastRev", rev).apply(); }
    static String lastServer(Context c) { return prefs(c).getString("lastServer", ""); }
    static void setLastServer(Context c, String s) { prefs(c).edit().putString("lastServer", s).apply(); }

    /** Display name in the device list; defaults to "Maker Model". */
    static String deviceName(Context c) {
        String custom = clean(prefs(c).getString("deviceName", ""));
        if (!custom.isEmpty()) return custom;
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        if (!maker.isEmpty()
                && !model.toLowerCase(java.util.Locale.ROOT)
                        .startsWith(maker.toLowerCase(java.util.Locale.ROOT))) {
            model = maker + " " + model;
        }
        return model;
    }

    static void setDeviceName(Context c, String name) {
        prefs(c).edit().putString("deviceName", clean(name)).apply();
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean("enabled", false);
    }

    static void save(Context c, String server, String token) {
        String s = clean(server);
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        prefs(c).edit().putString("server", s).putString("token", clean(token)).apply();
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean("enabled", on).apply();
    }

    /** Controlled remote execution through Shizuku; off until enabled in the app. */
    static boolean remoteExec(Context c) {
        return prefs(c).getBoolean("remoteExec", false);
    }

    static void setRemoteExec(Context c, boolean on) {
        prefs(c).edit().putBoolean("remoteExec", on).apply();
    }

    /** Where files from the Mac land: clipboard | download | documents. */
    static String fileDest(Context c) {
        String d = prefs(c).getString("fileDest", "clipboard");
        return "download".equals(d) || "documents".equals(d) ? d : "clipboard";
    }

    static void setFileDest(Context c, String dest) {
        prefs(c).edit().putString("fileDest",
                dest == null ? "clipboard" : dest).apply();
    }

    static long lastPhotoTime(Context c) {
        return prefs(c).getLong("lastPhoto", 0);
    }

    static void setLastPhotoTime(Context c, long seconds) {
        prefs(c).edit().putLong("lastPhoto", seconds).apply();
    }

    /** Row id of the last uploaded photo; breaks ties within one DATE_ADDED second. */
    static long lastPhotoId(Context c) {
        return prefs(c).getLong("lastPhotoId", 0);
    }

    static void setLastPhotoId(Context c, long id) {
        prefs(c).edit().putLong("lastPhotoId", id).apply();
    }

    static String scope(Context c) {
        return prefs(c).getString("scope", "all");
    }

    static void setScope(Context c, String scope) {
        prefs(c).edit().putString("scope", scope).apply();
    }

    static String tBase(Context c) { return clean(prefs(c).getString("tBase", "")); }
    static String tKey(Context c) { return clean(prefs(c).getString("tKey", "")); }

    /** Stored model exactly as entered; empty means "use the mode default". */
    static String tModelStored(Context c) {
        return clean(prefs(c).getString("tModel", ""));
    }

    /** Recorder-sync default (whisper-1) for the direct provider modes. */
    static String tModel(Context c) {
        String m = tModelStored(c);
        return m.isEmpty() ? "whisper-1" : m;
    }

    /** Relay model stored separately so a legacy direct whisper-1 never leaks. */
    static String tRelayModelStored(Context c) {
        return clean(prefs(c).getString("tRelayModel", ""));
    }

    static String tRelayModel(Context c) {
        String m = tRelayModelStored(c);
        return m.isEmpty() ? TranscribeRequest.DEFAULT_MAC_MODEL : m;
    }

    static void saveRelayModel(Context c, String model) {
        prefs(c).edit().putString("tRelayModel", clean(model)).apply();
    }

    /** Model actually sent for a fast-transcription job. */
    static String tModelFor(Context c, String mode) {
        if (TranscribeRequest.MODE_MAC_RELAY.equals(mode)) return tRelayModel(c);
        return tModel(c);
    }

    static boolean tSync(Context c) { return prefs(c).getBoolean("tSync", false); }

    /**
     * mac-relay = multipart through the OneZion Mac app (default);
     * transcriptions = multipart /audio/transcriptions;
     * chat-audio = chat/completions input_audio.
     */
    static String tMode(Context c) {
        String m = clean(prefs(c).getString("tMode", ""));
        if (TranscribeRequest.MODE_CHAT_AUDIO.equals(m)) {
            return TranscribeRequest.MODE_CHAT_AUDIO;
        }
        if (TranscribeRequest.MODE_TRANSCRIPTIONS.equals(m)) {
            return TranscribeRequest.MODE_TRANSCRIPTIONS;
        }
        return TranscribeRequest.MODE_MAC_RELAY;
    }

    /** Optional transcription language; empty means "omit the field". */
    static String tLang(Context c) { return clean(prefs(c).getString("tLang", "")); }

    /**
     * Vocabulary hint for the multipart modes. First run defaults to the brand
     * name; once saved, an empty value stays empty and the field is omitted.
     */
    static String tPrompt(Context c) {
        if (!prefs(c).contains("tPrompt")) return "OneZion Connect";
        return clean(prefs(c).getString("tPrompt", ""));
    }

    /**
     * The Mac relay needs no transcription endpoint of its own: it uses the
     * existing Mac server/token and the separate relay model, so it never shows
     * the 未配置 gate. Both direct modes need a base URL and an explicitly
     * stored model (chat-audio must not silently send whisper-1 to a chat
     * endpoint).
     */
    static boolean transcribeConfigured(Context c) {
        if (TranscribeRequest.MODE_MAC_RELAY.equals(tMode(c))) return true;
        return !tBase(c).isEmpty() && !tModelStored(c).isEmpty();
    }

    static void saveTranscribeOptions(Context c, String mode, String lang, String prompt) {
        String m;
        if (TranscribeRequest.MODE_MAC_RELAY.equals(mode)) {
            m = TranscribeRequest.MODE_MAC_RELAY;
        } else if (TranscribeRequest.MODE_CHAT_AUDIO.equals(mode)) {
            m = TranscribeRequest.MODE_CHAT_AUDIO;
        } else {
            m = TranscribeRequest.MODE_TRANSCRIPTIONS;
        }
        prefs(c).edit()
                .putString("tMode", m)
                .putString("tLang", clean(lang))
                .putString("tPrompt", clean(prompt))
                .apply();
    }


    static void saveTranscribe(Context c, String base, String key, String model, boolean sync) {
        String b = clean(base);
        if (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        prefs(c).edit()
                .putString("tBase", b)
                .putString("tKey", clean(key))
                .putString("tModel", clean(model))
                .putBoolean("tSync", sync)
                .apply();
    }

    // ---- photos: daily VLM observation --------------------------------------
    static boolean vlmOn(Context c) { return prefs(c).getBoolean("vlmOn", false); }
    static String vlmBase(Context c) { return clean(prefs(c).getString("vlmBase", "")); }
    static String vlmKey(Context c) { return clean(prefs(c).getString("vlmKey", "")); }
    static String vlmModel(Context c) {
        String m = clean(prefs(c).getString("vlmModel", ""));
        return m.isEmpty() ? "gpt-4o-mini" : m;
    }
    static int vlmHour(Context c) { return prefs(c).getInt("vlmHour", 22); }
    static long lastVlmRun(Context c) { return prefs(c).getLong("lastVlmRun", 0); }
    static void setLastVlmRun(Context c, long epochSec) {
        prefs(c).edit().putLong("lastVlmRun", epochSec).apply();
    }
    static void saveVlm(Context c, boolean on, String base, String key, String model, int hour) {
        String b = clean(base);
        if (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        prefs(c).edit().putBoolean("vlmOn", on).putString("vlmBase", b)
                .putString("vlmKey", clean(key)).putString("vlmModel", clean(model))
                .putInt("vlmHour", hour).apply();
    }

    // ---- recorder: daily sync -----------------------------------------------
    static boolean recOn(Context c) { return prefs(c).getBoolean("recOn", false); }
    /** media = 压缩后发文件；transcript = 只发转写文本 */
    static String recMode(Context c) { return prefs(c).getString("recMode", "media"); }
    static int recHour(Context c) { return prefs(c).getInt("recHour", 23); }
    static long lastRecRun(Context c) { return prefs(c).getLong("lastRecRun", 0); }
    static void setLastRecRun(Context c, long epochSec) {
        prefs(c).edit().putLong("lastRecRun", epochSec).apply();
    }
    static void saveRecorder(Context c, boolean on, String mode, int hour) {
        prefs(c).edit().putBoolean("recOn", on).putString("recMode", mode)
                .putInt("recHour", hour).apply();
    }
    static String lastRecName(Context c) { return prefs(c).getString("lastRecName", ""); }
    static void setLastRecName(Context c, String name) {
        prefs(c).edit().putString("lastRecName", name).apply();
    }

    // ---- screen time plugin -------------------------------------------------
    // Master switch. Off by default: the plugin reads the window tree and can
    // take silent screenshots through the accessibility service.
    static boolean stOn(Context c) { return prefs(c).getBoolean("stOn", false); }
    static void setStOn(Context c, boolean on) {
        prefs(c).edit().putBoolean("stOn", on).apply();
    }

    /** Seconds between fallback frame captures. Dayflow defaults to 10 s on a
     *  Mac; a phone pays for every wake-up and every JPEG, so 30 s is the
     *  default while accessibility text remains the primary signal. */
    static int stInterval(Context c) {
        int v = prefs(c).getInt("stInterval", 30);
        return v >= 5 && v <= 300 ? v : 30;
    }
    static void setStInterval(Context c, int seconds) {
        prefs(c).edit().putInt("stInterval", seconds).apply();
    }

    /**
     * Content capture is a separate, explicit opt-in. While it is off the
     * plugin only reads Android's usage metadata: app durations, unlocks and
     * screen-on time. No window tree, no window titles, no screenshots.
     */
    static boolean stContent(Context c) {
        return prefs(c).getBoolean("stContent", false);
    }
    static void setStContent(Context c, boolean on) {
        prefs(c).edit().putBoolean("stContent", on).apply();
    }

    /**
     * Versioned screenshot consent. 0 means never consented. Legacy
     * stContent/stFrames are intentionally ignored, so a stale preference from
     * an older build cannot arm capture. Bump the version when the disclosure
     * changes.
     */
    static int stShotConsent(Context c) {
        return prefs(c).getInt("stShotConsent", 0);
    }

    static void setStShotConsent(Context c, int version) {
        prefs(c).edit().putInt("stShotConsent", version).apply();
    }

    /** PoC: when takeScreenshot fails on a secure window, read accessibility
     *  text instead. Text only, not pixels; default off. */
    static boolean stSecureText(Context c) {
        return prefs(c).getBoolean("stSecureText", false);
    }
    static void setStSecureText(Context c, boolean on) {
        prefs(c).edit().putBoolean("stSecureText", on).apply();
    }

    /** Screenshots are off by default even after content tracking is enabled. */
    static boolean stFrames(Context c) { return prefs(c).getBoolean("stFrames", false); }
    static void setStFrames(Context c, boolean on) {
        prefs(c).edit().putBoolean("stFrames", on).apply();
    }

    /** OCR only runs when the accessibility tree gave little text (screenpipe's
     *  accessibility-first, OCR-fallback rule). Off by default. */
    static boolean stOcr(Context c) { return prefs(c).getBoolean("stOcr", false); }
    static void setStOcr(Context c, boolean on) {
        prefs(c).edit().putBoolean("stOcr", on).apply();
    }

    /** Days of frame images to keep. Text events live much longer. */
    static int stRetention(Context c) {
        int v = prefs(c).getInt("stRetention", 2);
        return v >= 1 && v <= 30 ? v : 2;
    }
    static void setStRetention(Context c, int days) {
        prefs(c).edit().putInt("stRetention", days).apply();
    }

    /** Absolute frame-directory budget; oldest frames are dropped first. */
    static int stBudgetMb(Context c) {
        int v = prefs(c).getInt("stBudgetMb", 256);
        return v >= 32 && v <= 2048 ? v : 256;
    }
    static void setStBudgetMb(Context c, int mb) {
        prefs(c).edit().putInt("stBudgetMb", mb).apply();
    }


    // ---- local inference server ---------------------------------------------
    static boolean inferOn(Context c) { return prefs(c).getBoolean("inferOn", false); }
    // LitertLmBackend tries the GPU delegate only when this is on. Off by default:
    // on the Ace 3 Pro the GPU delegate falls back to WebGPU, which either rejects
    // the KV-cache buffers or hangs while compiling kernels during initialize().
    static boolean inferGpu(Context c) { return prefs(c).getBoolean("inferGpu", false); }
    static void setInferGpu(Context c, boolean on) { prefs(c).edit().putBoolean("inferGpu", on).apply(); }
    static void setInferOn(Context c, boolean on) {
        prefs(c).edit().putBoolean("inferOn", on).apply();
    }

    static String inferToken(Context c) {
        String t = prefs(c).getString("inferToken", "");
        if (t == null || !t.matches("[0-9a-f]{32}")) t = regenerateInferToken(c);
        return t;
    }

    static String regenerateInferToken(Context c) {
        java.security.SecureRandom r = new java.security.SecureRandom();
        byte[] b = new byte[16];
        r.nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) sb.append(String.format("%02x", x));
        String t = sb.toString();
        prefs(c).edit().putString("inferToken", t).apply();
        return t;
    }

    // ---- read-only MCP / API -------------------------------------------------
    static boolean mcpOn(Context c) {
        return prefs(c).getBoolean("mcpOn", false);
    }

    static void setMcpOn(Context c, boolean on) {
        prefs(c).edit().putBoolean("mcpOn", on).apply();
    }

    // ---- notification feed (off by default) ----------------------------------
    static boolean notifFeedOn(Context c) {
        return prefs(c).getBoolean("notifFeedOn", false);
    }

    static void setNotifFeedOn(Context c, boolean on) {
        prefs(c).edit().putBoolean("notifFeedOn", on).apply();
    }

    private static ApiToken.Store apiTokenStore(Context c) {
        return new ApiToken.Store() {
            @Override public String read() {
                return prefs(c).getString("apiToken", "");
            }

            @Override public boolean write(String value) {
                // commit(), not apply(): rotation must not report success before
                // the new value is durable.
                return prefs(c).edit().putString("apiToken", value).commit();
            }
        };
    }

    /** 32-byte token, generated on first use; never equal to the inference token. */
    static String apiToken(Context c) {
        String t = ApiToken.ensure(apiTokenStore(c),
                prefs(c).getString("inferToken", ""));
        return t == null ? "" : t;
    }

    /** Replace the token at once; false means the old token is still the valid one. */
    static boolean rotateApiToken(Context c) {
        return ApiToken.rotate(apiTokenStore(c),
                prefs(c).getString("inferToken", ""));
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }
}
