package enterfind.server.model;

/**
 * Whether the AI settings allow one {@link AiCapability}, and if not, why. Decided by
 * {@link enterfind.server.service.AiProviderFactory#status}.
 *
 * <p><b>Asked per capability, not one combined value.</b> Chat and embeddings are independent: a combined
 * enum would need a constant for every pairing and still could not say why one is missing.
 *
 * <p><b>Settings only, never the network.</b> CONFIGURED means the settings are complete, not that the
 * provider answers, so it is instant and safe to read on every page. Whether the provider works is
 * Test Connection's answer, and at run time
 * {@link enterfind.server.service.SemanticSearchStatusService.Status#PROVIDER_UNAVAILABLE}.
 *
 * <p>Constants are in the order they are checked; the first that applies wins.
 *
 * <pre>
 *                      CHAT               EMBEDDINGS
 * NO_PROVIDER          AI Helper off      built-in model
 * NOT_SUPPORTED        (never)            built-in model
 * NO_MODEL             AI Helper off      built-in model
 * MISSING_CONNECTION   AI Helper off      error, PROVIDER_UNAVAILABLE
 * CONFIGURED           AI Helper on       provider's model
 * </pre>
 *
 * <p>"Built-in model" is where the platform can run it. On Intel Macs and Windows on ARM those rows mean semantic search is
 * unavailable, with
 * {@link enterfind.server.service.SemanticSearchStatusService.Status#BUILT_IN_MODEL_UNSUPPORTED}.
 *
 * <p><b>Why NO_MODEL is checked before MISSING_CONNECTION.</b> For embeddings, an empty model name is the
 * choice of the built-in model, whatever else is missing. A model name without a connection is a mistake:
 * treating it as "use the built-in model" would re-embed every document because someone cleared a URL.
 *
 * <p><b>Defaults differ.</b> OpenAI and Anthropic have a default chat model, so an empty chat model name
 * is not NO_MODEL for them; for Ollama it is. Embeddings never have a default, because empty already
 * means built-in.
 *
 * <p><b>One rule, on the server.</b> The browser gets both statuses through GraphQL and only displays
 * them, so it can't offer something the server then refuses.
 */
public enum AiCapabilityStatus {
    /** The provider is NONE. */
    NO_PROVIDER,
    /** The provider doesn't offer this at all: Anthropic has no embeddings. */
    NOT_SUPPORTED,
    /** No model name, and no default for this provider and capability. */
    NO_MODEL,
    /** A model is chosen, but the URL (Ollama) or API key (OpenAI, Anthropic) is missing. */
    MISSING_CONNECTION,
    CONFIGURED
}
