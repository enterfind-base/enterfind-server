package enterfind.server.scan.treatment;

import java.util.List;

/**
 * DESIGN STUB, not wired in. The one model that turns text into vectors for semantic search, whichever
 * way it runs: {@link BuiltInTextEmbeddingModel} on this machine's CPU, or
 * {@link ProviderTextEmbeddingModel} through the configured AI provider. The two are built as separate
 * efforts but ship together; this interface is the seam between them. User-facing behaviour is in
 * {@code docs/semantic-search.md}.
 *
 * <p>Named {@code TextEmbeddingModel} to avoid confusion with Spring AI's {@code EmbeddingModel}, which
 * {@link ProviderTextEmbeddingModel} wraps.
 *
 * <p><b>Identity decides comparability.</b> Vectors from two models, or from the same model fed
 * differently, are not comparable, and a search that mixed them would rank on noise without any error.
 * {@link #identity()} therefore covers everything that changes a vector: the model file's content hash
 * (or the provider and model name), and {@link TextChunker#VERSION}, because different chunk
 * boundaries give different vectors for the same document. Every stored vector carries this identity;
 * a search uses only vectors matching the current one, and a change of identity re-drives every
 * EMBEDDINGS item treatment.
 *
 * <p><b>Passages and queries are separate calls</b> because some models expect different input for
 * each. The prototype's E5 models needed {@code passage: } and {@code query: } prefixes and degraded
 * without them, and Snowflake Arctic needs {@code query: } on queries only. Qwen3-Embedding needs an
 * instruction line on queries, and without it lost .18 top-10 precision, falling below Granite 107M.
 * Granite needs neither. The difference belongs inside each model, never in callers.
 *
 * <p><b>Where it runs is decided in one place.</b> For now the built-in model always runs on the CPU.
 * GPU use, if it comes, arrives through the AI provider (Ollama owns detection and drivers there), so
 * nothing outside the implementations should assume a device.
 */
public interface TextEmbeddingModel {

    /** Stable identity of the vector space: model content hash or provider+model name, plus chunker version. */
    String identity();

    /** Length of every vector this model returns. Not fixed across models: 384 for Granite 107M, 768 or 1,024 for larger ones. */
    int dimensions();

    /** Embed document chunks, in order. Each vector is L2-normalised, so cosine distance is meaningful. */
    List<float[]> embedChunks(List<String> chunks);

    /** Embed one search query. */
    float[] embedQuery(String query);
}
