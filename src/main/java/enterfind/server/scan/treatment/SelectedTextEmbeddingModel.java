package enterfind.server.scan.treatment;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import enterfind.server.model.ProviderEmbeddingSettings;
import enterfind.server.service.AiProviderFactory;

/**
 * The embedding model the settings choose: the AI provider's if one is entered, otherwise the built-in
 * one. This is what everything else gets as {@link TextEmbeddingModel}.
 *
 * <p>The settings are read every time, so a change applies at once and needs no notification. Anything
 * that makes several calls for one purpose takes a {@link #snapshot()} first.
 */
@Component
public class SelectedTextEmbeddingModel implements TextEmbeddingModel {

    private final AiProviderFactory aiProviderFactory;
    private final BuiltInTextEmbeddingModel builtIn;

    /** Kept while its settings stay the same, for its HTTP connections. */
    private volatile ProviderTextEmbeddingModel provider;

    public SelectedTextEmbeddingModel(AiProviderFactory aiProviderFactory, BuiltInTextEmbeddingModel builtIn) {
        this.aiProviderFactory = aiProviderFactory;
        this.builtIn = builtIn;
    }

    @Override
    public TextEmbeddingModel snapshot() {
        return with(aiProviderFactory.embeddingSettings());
    }

    /** The model that these settings would choose. */
    public TextEmbeddingModel with(Optional<ProviderEmbeddingSettings> settings) {
        if (settings.isEmpty()) {
            return builtIn;
        }
        ProviderTextEmbeddingModel known = provider;
        if (known == null || !known.settings().equals(settings.get())) {
            known = new ProviderTextEmbeddingModel(settings.get());
            provider = known;
        }
        return known;
    }

    @Override
    public String identity() {
        return snapshot().identity();
    }

    @Override
    public int dimensions() {
        return snapshot().dimensions();
    }

    @Override
    public int countTokens(String text) {
        return snapshot().countTokens(text);
    }

    @Override
    public List<float[]> embedChunks(List<String> chunks) {
        return snapshot().embedChunks(chunks);
    }

    @Override
    public float[] embedQuery(String query) {
        return snapshot().embedQuery(query);
    }
}
