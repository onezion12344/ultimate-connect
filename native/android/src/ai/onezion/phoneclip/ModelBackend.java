package ai.onezion.phoneclip;

/** The S2 seam. One implementation per runtime. */
interface ModelBackend {
    final class Out {
        final String text;
        final String finishReason;

        Out(String text, String finishReason) {
            this.text = text;
            this.finishReason = finishReason;
        }
    }

    void load(ModelEntry entry) throws Exception;

    Out generate(Inference.Request request) throws Exception;

    void unload();

    String name();     // "gpu" | "cpu"

    String runtime();  // "litertlm" | "llamacpp"

    /** Best-effort interruption of a running generation. */
    default void cancel() {}
}
