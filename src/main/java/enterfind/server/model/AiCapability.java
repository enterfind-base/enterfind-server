package enterfind.server.model;

/**
 * What the configured AI provider can be used for. Each use has its own model name and is available or
 * not independently of the other; see {@link AiCapabilityStatus}.
 */
public enum AiCapability {
    /** The AI Helper. */
    CHAT,
    /** Semantic search; see {@link enterfind.server.scan.treatment.ProviderTextEmbeddingModel}. */
    EMBEDDINGS
}
