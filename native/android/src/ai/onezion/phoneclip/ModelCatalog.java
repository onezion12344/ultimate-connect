package ai.onezion.phoneclip;

import java.util.Collections;
import java.util.List;

/** Static, tested model list. The schema is the S2 extension point. */
final class ModelCatalog {
    static final String S1_ID = "gemma-4-E2B-it";

    static final ModelEntry S1 = new ModelEntry(
            S1_ID,
            "Gemma 4 E2B",
            "multimodal",
            "litertlm",
            "gemma-4-E2B-it.litertlm",
            2588147712L,
            "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            "Apache-2.0");

    static final List<ModelEntry> ALL = Collections.singletonList(S1);

    static ModelEntry byId(String id) {
        for (ModelEntry e : ALL) {
            if (e.id.equals(id)) return e;
        }
        return null;
    }

    private ModelCatalog() {}
}
