package enterfind.server.scan.treatment;

import java.util.List;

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
 * <p><b>Coupling cost.</b> With Semantic search ticked, changing the provider or model changes
 * {@link #identity()} and re-embeds everything. The settings mutation must show the affected document
 * count and require confirmation, and say that document text will be sent to the provider; the AI
 * Helper docs currently promise that document contents are never sent.
 */
public class ProviderTextEmbeddingModel implements TextEmbeddingModel {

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
