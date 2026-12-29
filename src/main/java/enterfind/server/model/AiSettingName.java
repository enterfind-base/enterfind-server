package enterfind.server.model;

import java.util.Set;

public enum AiSettingName {

    AI_PROVIDER("AiProvider"),

    OLLAMA_API_URL("OllamaApiUrl"),
    OLLAMA_MODEL_NAME("OllamaModelName"),
    OLLAMA_API_CODE("OllamaApiCode"),
    OLLAMA_EMBEDDING_MODEL_NAME("OllamaEmbeddingModelName"),
    OLLAMA_EMBEDDING_QUERY_PREFIX("OllamaEmbeddingQueryPrefix"),

    OPENAI_API_KEY("OpenAiApiKey"),
    OPENAI_MODEL_NAME("OpenAiModelName"),
    OPENAI_BASE_URL("OpenAiBaseUrl"),
    OPENAI_EMBEDDING_MODEL_NAME("OpenAiEmbeddingModelName"),
    OPENAI_EMBEDDING_QUERY_PREFIX("OpenAiEmbeddingQueryPrefix"),

    ANTHROPIC_API_KEY("AnthropicApiKey"),
    ANTHROPIC_MODEL_NAME("AnthropicModelName"),
    ANTHROPIC_BASE_URL("AnthropicBaseUrl");

    public static final Set<AiSettingName> SENSITIVE = Set.of(
        OLLAMA_API_CODE,
        OPENAI_API_KEY,
        ANTHROPIC_API_KEY
    );

    /**
     * Written only by {@link enterfind.server.service.EmbeddingModelService}, because a change can mean
     * that every document is processed again.
     */
    public static final Set<AiSettingName> EMBEDDING = Set.of(
        OLLAMA_EMBEDDING_MODEL_NAME,
        OLLAMA_EMBEDDING_QUERY_PREFIX,
        OPENAI_EMBEDDING_MODEL_NAME,
        OPENAI_EMBEDDING_QUERY_PREFIX
    );

    private final String dbName;

    AiSettingName(String dbName) {
        this.dbName = dbName;
    }

    public static AiSettingName fromString(String name) {
        for (AiSettingName s : values()) {
            if (s.dbName.equalsIgnoreCase(name) || s.name().equalsIgnoreCase(name)) {
                return s;
            }
        }
        throw new IllegalArgumentException("Unknown AI setting name: " + name);
    }

    @Override
    public String toString() {
        return dbName;
    }
}
