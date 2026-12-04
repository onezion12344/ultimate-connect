package ai.onezion.phoneclip;

/**
 * Formats the metadata receipt for a deliberate ShortCuts button tap.
 * This formatter is shared by the Android plugin and the JVM tests.
 */
public final class ShortcutReceipt {

    public static final String SCHEMA = "onezion.shortcut.receipt/v1";
    public static final String SOURCE_APP_BUTTON = "app_button";
    public static final String ACTION_LOCAL_RECEIPT = "local.receipt";
    public static final String STATUS_RECORDED = "recorded";
    public static final int MAX_EVENT_ID_LENGTH = 128;

    private ShortcutReceipt() {
    }

    /**
     * Builds the fixed-key receipt string. Only the app-button source is
     * accepted in this stage. The event id is restricted to characters that
     * need no escaping, so the template can never be broken by caller input.
     */
    public static String forSource(String sourceKind, String eventId, long atMs, int count) {
        if (!SOURCE_APP_BUTTON.equals(sourceKind)) {
            throw new IllegalArgumentException("unsupported source");
        }
        String safeId = jsonSafeEventId(eventId);
        if (atMs < 0L) {
            throw new IllegalArgumentException("at must be >= 0");
        }
        if (count < 0) {
            throw new IllegalArgumentException("count must be >= 0");
        }
        return "{\"schema\":\"" + SCHEMA + "\""
                + ",\"event_id\":\"" + safeId + "\""
                + ",\"source\":{\"kind\":\"" + SOURCE_APP_BUTTON + "\"}"
                + ",\"action\":\"" + ACTION_LOCAL_RECEIPT + "\""
                + ",\"status\":\"" + STATUS_RECORDED + "\""
                + ",\"content_included\":false"
                + ",\"at\":" + atMs
                + ",\"count\":" + count + "}";
    }

    static String jsonSafeEventId(String eventId) {
        if (eventId == null) {
            throw new IllegalArgumentException("event id required");
        }
        if (eventId.isEmpty() || eventId.length() > MAX_EVENT_ID_LENGTH) {
            throw new IllegalArgumentException("event id length out of range");
        }
        for (int i = 0; i < eventId.length(); i++) {
            char c = eventId.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == ':';
            if (!safe) {
                throw new IllegalArgumentException("event id must be JSON-safe");
            }
        }
        return eventId;
    }
}
