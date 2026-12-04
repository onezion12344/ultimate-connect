package ai.onezion.phoneclip;

/** Immutable snapshot for the UI and /health. */
final class InferenceStatus {
    enum State { UNLOADED, LOADING, READY, BUSY, FAILED }

    final State state;
    final String modelId;
    final String backend;
    final String reason;

    InferenceStatus(State state, String modelId, String backend, String reason) {
        this.state = state;
        this.modelId = modelId;
        this.backend = backend == null ? "" : backend;
        this.reason = reason == null ? "" : reason;
    }

    boolean loaded() {
        return state == State.READY || state == State.BUSY;
    }

    String label() {
        switch (state) {
            case LOADING:
                return "正在加载…";
            case READY:
            case BUSY:
                return "已加载 · " + ("cpu".equals(backend) ? "CPU" : "GPU")
                        + " · :" + LocalApi.PORT;
            case FAILED:
                return reason.isEmpty() ? "加载失败" : "加载失败 · " + reason;
            default:
                return "未加载";
        }
    }
}
