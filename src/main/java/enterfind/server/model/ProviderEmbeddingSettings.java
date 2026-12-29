package enterfind.server.model;

import java.net.URI;

/**
 * The AI provider's embedding model as the settings describe it. Exists only when a model name is
 * entered; without one, the built-in model is used.
 *
 * @param baseUrl null if not set: a mistake for Ollama, OpenAI's own address for OpenAI
 * @param apiKey null if not set
 * @param queryPrefix put before every search query, exactly as it is; may be empty
 */
public record ProviderEmbeddingSettings(AiProvider provider, String baseUrl, String apiKey, String modelName,
        String queryPrefix) {

    /** Whether there is an address (Ollama) or an API key (OpenAI) to use the model with. */
    public boolean isComplete() {
        return provider == AiProvider.OLLAMA ? baseUrl != null : apiKey != null;
    }

    /** What is missing if it isn't {@link #isComplete complete}, in words for the user. */
    public String missingDetail() {
        return provider.getDisplayName() + " is set as the provider of the embedding model " + modelName + ", but its "
                + (provider == AiProvider.OLLAMA ? "address" : "API key") + " is missing.";
    }

    /** The host that document text is sent to. */
    public String host() {
        if (baseUrl == null) {
            return provider == AiProvider.OPENAI ? "api.openai.com" : null;
        }
        try {
            String host = URI.create(baseUrl.strip()).getHost();
            return host == null ? baseUrl : host;
        } catch (IllegalArgumentException e) {
            return baseUrl;
        }
    }

    /** Without the API key, which must not end up in a log. */
    @Override
    public String toString() {
        return provider + " " + modelName + " at " + host();
    }
}
