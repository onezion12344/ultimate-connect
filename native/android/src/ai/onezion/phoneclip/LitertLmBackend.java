package ai.onezion.phoneclip;

import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.SamplerConfig;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** LiteRT-LM 0.20.0 implementation. GPU first, CPU fallback. */
final class LitertLmBackend implements ModelBackend {
    private static final String TAG = "PhoneClip";
    private static final String SYSTEM =
            "你是一个运行在手机上的多模态助手。用简洁的中文回答。";

    private final File modelFile;
    private final boolean tryGpu;
    private volatile Engine engine;
    private volatile Conversation active;
    private volatile String name = "";
    private volatile boolean cpuOnly = false;

    LitertLmBackend(File modelFile) {
        this(modelFile, false);
    }

    LitertLmBackend(File modelFile, boolean tryGpu) {
        this.modelFile = modelFile;
        this.tryGpu = tryGpu;
    }

    @Override public void load(ModelEntry entry) throws Exception {
        if (!modelFile.isFile()) throw new FileNotFoundException("模型文件不存在");
        if (modelFile.length() != entry.sizeBytes) throw new IOException("模型文件大小不符");
        if (cpuOnly || !tryGpu) {
            init(new Backend.CPU(), new Backend.CPU(), new Backend.CPU());
            name = "cpu";
            return;
        }
        try {
            init(new Backend.GPU(), new Backend.GPU(), new Backend.CPU());
            name = "gpu";
        } catch (Throwable first) {
            log("gpu init failed, falling back to cpu: " + first);
            init(new Backend.CPU(), new Backend.CPU(), new Backend.CPU());
            name = "cpu";
        }
    }

    private void init(Backend main, Backend vision, Backend audio) {
        EngineConfig config = new EngineConfig(
                modelFile.getAbsolutePath(), main, vision, audio, null, 1);
        Engine e = new Engine(config);
        e.initialize();
        engine = e;
    }

    @Override public Out generate(Inference.Request r) {
        Engine e = engine;
        if (e == null) throw new IllegalStateException("引擎未加载");
        try {
            return run(e, r);
        } catch (Throwable first) {
            if (cpuOnly) throw asUnchecked(first);
            // The GPU delegate can accept the model at load time and still fail when
            // the KV-cache buffers are allocated (Adreno's ML Drift/WebGPU path did
            // exactly this with Gemma 4 on the Ace 3 Pro). Rebuild on CPU once and
            // retry; stay on CPU for the rest of this process.
            log("gpu generate failed, retrying on cpu: " + first);
            cpuOnly = true;
            unload();
            init(new Backend.CPU(), new Backend.CPU(), new Backend.CPU());
            name = "cpu";
            Engine cpu = engine;
            if (cpu == null) throw asUnchecked(first);
            return run(cpu, r);
        }
    }

    private Out run(Engine e, Inference.Request r) {
        List<Content> parts = new ArrayList<>();
        parts.add(new Content.Text(r.text));
        if (r.image != null && r.image.length > 0) {
            parts.add(new Content.ImageBytes(r.image));
        }
        if (r.audioWav != null && r.audioWav.length > 0) {
            parts.add(new Content.AudioBytes(r.audioWav));
        }
        Contents contents = Contents.Companion.of(parts);
        double temp = Math.max(0.0, Math.min(2.0, (double) r.temperature));
        ConversationConfig cc = new ConversationConfig(
                Contents.Companion.of(SYSTEM),
                Collections.emptyList(),
                Collections.emptyList(),
                new SamplerConfig(40, 0.95, temp, 0));
        try (Conversation conv = e.createConversation(cc)) {
            active = conv;
            com.google.ai.edge.litertlm.Message reply = conv.sendMessage(
                    contents, Collections.<String, Object>emptyMap(),
                    null, null, null, Integer.valueOf(r.maxTokens), null, null);
            StringBuilder sb = new StringBuilder();
            for (Content c : reply.getContents().getContents()) {
                if (c instanceof Content.Text) sb.append(((Content.Text) c).getText());
            }
            return new Out(sb.toString().trim(), "stop");
        } finally {
            active = null;
        }
    }

    private static RuntimeException asUnchecked(Throwable t) {
        if (t instanceof RuntimeException) return (RuntimeException) t;
        if (t instanceof Error) throw (Error) t;
        return new RuntimeException(t);
    }

    @Override public void cancel() {
        Conversation c = active;
        if (c != null) {
            try { c.cancelProcess(); } catch (Throwable ignored) {}
        }
    }

    @Override public void unload() {
        active = null;
        Engine e = engine;
        engine = null;
        name = "";
        if (e != null) {
            try { e.close(); } catch (Throwable ignored) {}
        }
    }

    @Override public String name() { return name; }

    @Override public String runtime() { return "litertlm"; }

    private static void log(String message) {
        try {
            android.util.Log.w(TAG, message);
        } catch (Throwable ignored) {
        }
    }
}
