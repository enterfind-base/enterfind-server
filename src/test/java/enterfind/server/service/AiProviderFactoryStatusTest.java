package enterfind.server.service;

import static enterfind.server.model.AiCapabilityStatus.CONFIGURED;
import static enterfind.server.model.AiCapabilityStatus.MISSING_CONNECTION;
import static enterfind.server.model.AiCapabilityStatus.NOT_SUPPORTED;
import static enterfind.server.model.AiCapabilityStatus.NO_MODEL;
import static enterfind.server.model.AiCapabilityStatus.NO_PROVIDER;
import static enterfind.server.model.AiSettingName.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import enterfind.server.model.AiCapability;
import enterfind.server.model.AiCapabilityStatus;
import enterfind.server.model.AiSettingName;

/** Every {@link AiCapabilityStatus} for both capabilities. */
class AiProviderFactoryStatusTest {

    private static void assertStatus(Map<AiSettingName, String> settings, AiCapabilityStatus chat,
            AiCapabilityStatus embeddings) {
        assertThat(AiProviderFactory.status(AiCapability.CHAT, settings)).as("chat").isEqualTo(chat);
        assertThat(AiProviderFactory.status(AiCapability.EMBEDDINGS, settings)).as("embeddings").isEqualTo(embeddings);
    }

    @Test
    void noProvider() {
        assertStatus(Map.of(), NO_PROVIDER, NO_PROVIDER);
        assertStatus(Map.of(AI_PROVIDER, "NONE", OLLAMA_API_URL, "http://a", OLLAMA_EMBEDDING_MODEL_NAME, "m"),
                NO_PROVIDER, NO_PROVIDER);
        assertStatus(Map.of(AI_PROVIDER, "SOMETHING_OLD"), NO_PROVIDER, NO_PROVIDER);
    }

    @Test
    void ollama() {
        assertStatus(Map.of(AI_PROVIDER, "OLLAMA"), NO_MODEL, NO_MODEL);
        assertStatus(Map.of(AI_PROVIDER, "OLLAMA", OLLAMA_API_URL, "http://a"), NO_MODEL, NO_MODEL);
        assertStatus(Map.of(AI_PROVIDER, "OLLAMA", OLLAMA_API_URL, "http://a", OLLAMA_MODEL_NAME, "m"),
                CONFIGURED, NO_MODEL);
        assertStatus(Map.of(AI_PROVIDER, "OLLAMA", OLLAMA_API_URL, "http://a", OLLAMA_EMBEDDING_MODEL_NAME, "m"),
                NO_MODEL, CONFIGURED);
        assertStatus(Map.of(AI_PROVIDER, "OLLAMA", OLLAMA_API_URL, " ", OLLAMA_MODEL_NAME, "m",
                OLLAMA_EMBEDDING_MODEL_NAME, "m"), MISSING_CONNECTION, MISSING_CONNECTION);
    }

    @Test
    void openAiHasADefaultForChatOnly() {
        assertStatus(Map.of(AI_PROVIDER, "OPENAI"), MISSING_CONNECTION, NO_MODEL);
        assertStatus(Map.of(AI_PROVIDER, "OPENAI", OPENAI_API_KEY, "k"), CONFIGURED, NO_MODEL);
        assertStatus(Map.of(AI_PROVIDER, "OPENAI", OPENAI_EMBEDDING_MODEL_NAME, "m"),
                MISSING_CONNECTION, MISSING_CONNECTION);
        assertStatus(Map.of(AI_PROVIDER, "OPENAI", OPENAI_API_KEY, "k", OPENAI_EMBEDDING_MODEL_NAME, "m"),
                CONFIGURED, CONFIGURED);
    }

    @Test
    void anthropicHasNoEmbeddings() {
        assertStatus(Map.of(AI_PROVIDER, "ANTHROPIC", OLLAMA_EMBEDDING_MODEL_NAME, "m"),
                MISSING_CONNECTION, NOT_SUPPORTED);
        assertStatus(Map.of(AI_PROVIDER, "ANTHROPIC", ANTHROPIC_API_KEY, "k"), CONFIGURED, NOT_SUPPORTED);
    }
}
