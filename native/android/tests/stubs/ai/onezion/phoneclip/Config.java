package ai.onezion.phoneclip;

import android.content.Context;

/**
 * Host-test stub: Inference only needs Config.inferGpu to compile. The real
 * Config lives in src/ and is exercised by the Android build; the MCP defaults
 * it owns are pinned by mcp_safety_test.py.
 */
final class Config {
    static boolean inferGpu(Context c) { return false; }

    private Config() {}
}
