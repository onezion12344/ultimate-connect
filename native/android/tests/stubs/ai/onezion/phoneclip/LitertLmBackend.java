package ai.onezion.phoneclip;

import java.io.File;

/**
 * Host-test stub: the real backend needs the LiteRT-LM AAR, which is not on a
 * host classpath. Inference.forTest never constructs it; this only satisfies
 * the compiler for Inference.get().
 */
final class LitertLmBackend implements ModelBackend {
    LitertLmBackend(File file, boolean gpu) {}

    @Override public void load(ModelEntry entry) {}

    @Override public Out generate(Inference.Request request) {
        return new Out("", "stop");
    }

    @Override public void unload() {}

    @Override public String name() { return "cpu"; }

    @Override public String runtime() { return "litertlm"; }
}
