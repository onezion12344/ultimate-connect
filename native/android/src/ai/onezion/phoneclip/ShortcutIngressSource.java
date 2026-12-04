package ai.onezion.phoneclip;

/**
 * Gates the dedicated ShortCuts button on the host's enable state.
 * Disabling stops receipt creation and preserves previously stored receipts.
 */
public final class ShortcutIngressSource {

    private ShortcutIngressSource() {
    }

    /**
     * Returns {@code null} when the trigger is disabled. When enabled,
     * returns one metadata-only receipt for the supplied event id and clock.
     */
    public static String appButtonReceipt(boolean enabled, String eventId, long atMs, int count) {
        if (!enabled) {
            return null;
        }
        return ShortcutReceipt.forSource(ShortcutReceipt.SOURCE_APP_BUTTON, eventId, atMs, count);
    }
}
