package ai.onezion.phoneclip;

/**
 * Pure source-URI policy for the exported transcription activity. External
 * launches may only hand us a content URI owned by another app: file paths are
 * not grant-protected, and our own provider serves Mac-side clipboard files
 * that must not be re-uploaded as if the user picked them.
 */
final class SourcePolicy {
    private SourcePolicy() {}

    /** Must match ClipProvider.AUTHORITY. */
    static final String OWN_AUTHORITY = "ai.onezion.phoneclip.files";

    static boolean allowed(String scheme, String authority, String ownAuthority) {
        if (scheme == null || !"content".equalsIgnoreCase(scheme)) return false;
        return authority == null || !authority.equals(ownAuthority);
    }
}
