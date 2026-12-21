package enterfind.server.scan.treatment;

import java.util.List;
import java.util.Map;

/**
 * DESIGN STUB, not wired in. Embeddings through the AI provider the AI Helper already uses
 * ({@code AiProviderFactory}, {@code AiSettingName}). Second of the two build efforts for semantic
 * search; it ships in the same release as the built-in model.
 *
 * <p><b>One provider screen, not two.</b> A separate embeddings provider would duplicate the address
 * and key the operator already entered, so Settings → AI keeps a single provider pick with two uses:
 * AI Helper and Semantic search, each with its own model name (chat and embedding models are different
 * things at the same provider). Unticked, or with provider NONE, the built-in model is used. The AI
 * Helper is a minor feature, so it accepts following whatever provider was chosen for search.
 *
 * <ul>
 *   <li><b>Ollama</b> and <b>OpenAI or compatible</b> (the existing base-URL setting covers LM Studio,
 *       vLLM and similar) are supported through Spring AI's embedding models. Their auto-configuration
 *       is excluded in {@code EnterfindServerApplication}, so build them programmatically, as
 *       {@code AiProviderFactory} does for chat.</li>
 *   <li><b>Anthropic</b> has no embeddings API: the Semantic search option is disabled for it.</li>
 *   <li>Ollama is also the GPU story. It already handles device detection, drivers and larger models,
 *       which removes most of the reason to build GPU support into Enterfind itself.</li>
 * </ul>
 *
 * <p><b>Tested before saved</b>, as {@code FaceModelProbe} does for face models: the provider must
 * answer, report a consistent dimension, and give a sensible similarity on a fixed pair of related and
 * unrelated texts. A configuration that fails is never stored.
 *
 * <p><b>Outages pause, they don't fail.</b> While the provider is down or rate-limiting, EMBEDDINGS
 * items stay pending with backoff, rather than burning {@code TreatmentMaxFailureCount} and ending
 * FAILED for a problem that is not the document's. Semantic searches return a typed error meanwhile;
 * they never fall back to keyword search silently.
 *
 * <p><b>Query prefix: a known-models table plus an operator field.</b> Several good provider models
 * expect a fixed prefix on queries, and leaving it out raises no error: in the prototype, Qwen3-Embedding
 * 0.6B fell from .83 to .65 top-10 precision without its instruction (below the built-in Granite 107M at
 * .72), and Snowflake Arctic L v2 from .81 to .75. The save-time test cannot catch this, because the
 * vectors look normal either way. So {@link #KNOWN_QUERY_PREFIXES} pre-fills a Query prefix setting
 * when the model name matches (tag ignored), and the operator can set it for any other model. The prefix
 * touches queries only, so it is not part of {@link #identity()} and changing it re-embeds nothing.
 *
 * <p><b>Batch the requests.</b> {@link #embedChunks} sends chunks in batches, not one per request: on
 * Ollama with a mid-range GPU, 32 per request was about 2 to 3.5 times faster (Granite 278M 21 → 75
 * chunks/s, the 0.6B models 20-26 → 39-51).
 *
 * <p><b>Ollama gives the same vectors as ONNX.</b> Ollama's F16 Granite 278M and bge-m3 matched the
 * ONNX runs (per-chunk cosine at least 0.998) with identical scores, so prototype results carry over.
 * A different quantization (such as Q8_0 instead of F16) can change vectors; it shows in the model
 * tag, so it is part of the identity.
 *
 * <p><b>Coupling cost.</b> With Semantic search ticked, changing the provider or model changes
 * {@link #identity()} and re-embeds everything. The settings mutation must show the affected document
 * count and require confirmation, and say that document text will be sent to the provider; the AI
 * Helper docs currently promise that document contents are never sent.
 */
public class ProviderTextEmbeddingModel implements TextEmbeddingModel {

    /**
     * Query prefixes the model cards ask for, keyed by model name without its tag. Models listed with an
     * empty prefix are known to need none. These are the models {@code docs/semantic-search.md} suggests.
     */
    static final Map<String, String> KNOWN_QUERY_PREFIXES = Map.of(
            "qwen3-embedding",
            "Instruct: Given a web search query, retrieve relevant passages that answer the query\nQuery:",
            "snowflake-arctic-embed2", "query: ",
            "bge-m3", "");

    @Override
    public String identity() {
        throw new UnsupportedOperationException("Design stub");
    }

    @Override
    public int dimensions() {
        throw new UnsupportedOperationException("Design stub");
    }

    @Override
    public List<float[]> embedChunks(List<String> chunks) {
        throw new UnsupportedOperationException("Design stub");
    }

    @Override
    public float[] embedQuery(String query) {
        throw new UnsupportedOperationException("Design stub");
    }
}
