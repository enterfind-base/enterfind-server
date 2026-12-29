package enterfind.server.service;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import enterfind.server.dao.ChunkEmbeddingDao;
import enterfind.server.dao.SystemSettingsDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.exception.InvalidArgumentException;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.AiProvider;
import enterfind.server.model.AiSettingName;
import enterfind.server.model.ProviderEmbeddingSettings;
import enterfind.server.model.VectorStorage;
import enterfind.server.scan.Treatments;
import enterfind.server.scan.treatment.ProviderTextEmbeddingModel;
import enterfind.server.scan.treatment.SelectedTextEmbeddingModel;
import enterfind.server.scan.treatment.TextEmbeddingModel;

/**
 * Every change of settings that can change the embedding model: the provider, the model's name and the
 * query prefix.
 *
 * <p>Vectors of different models can't be compared, so another model means that every document is
 * processed again. Such a change is tested, reported with the number of documents, and applied only when
 * the caller confirms. A model that fails the test is never stored. Changes that leave the model as it is
 * are applied at once.
 *
 * <p><b>Nothing may keep vectors of the old model and look finished.</b> The settings and the rows change
 * in one transaction, and all rows change, whatever their status: a document being embedded meanwhile has
 * its save refused. What could still slip through, a row created and claimed within that transaction, is
 * found by {@link TreatmentDao#runAgainForOtherModels} at the next check.
 */
@Service
public class EmbeddingModelService {

    private static final Logger logger = LoggerFactory.getLogger(EmbeddingModelService.class);

    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_PREFIX_LENGTH = 2_000;

    // They share words as well as meaning, so any model that works at all gets them right.
    private static final String TEST_QUERY = "a hotel room for two nights";
    private static final String TEST_RELATED = "The invoice is for two nights in a single hotel room, with breakfast.";
    private static final String TEST_UNRELATED = "Maintenance replaced the pressure valve of pump number three.";

    /**
     * @param applied false if the change needs confirming; nothing has been changed then
     * @param documents how many documents are processed again, or would be
     * @param modelName the provider's embedding model after the change; null for the built-in model
     * @param queryPrefix the prefix that goes with it; null for the built-in model
     * @param textSentTo the host that document text goes to; null if it stays here
     * @param storage what the new model's vectors mean for the database; null unless the change needs confirming
     */
    public record EmbeddingModelChange(boolean applied, int documents, String modelName, String queryPrefix,
            String textSentTo, VectorStorage storage) {}

    private final SystemSettingsDao systemSettingsDao;
    private final TreatmentDao treatmentDao;
    private final ChunkEmbeddingDao chunkEmbeddingDao;
    private final AiProviderFactory aiProviderFactory;
    private final SelectedTextEmbeddingModel selectedModel;
    private final SemanticSearchStatusService statusService;
    private final TransactionTemplate transaction;

    public EmbeddingModelService(SystemSettingsDao systemSettingsDao, TreatmentDao treatmentDao,
            ChunkEmbeddingDao chunkEmbeddingDao, AiProviderFactory aiProviderFactory,
            SelectedTextEmbeddingModel selectedModel, SemanticSearchStatusService statusService,
            PlatformTransactionManager transactionManager) {
        this.systemSettingsDao = systemSettingsDao;
        this.treatmentDao = treatmentDao;
        this.chunkEmbeddingDao = chunkEmbeddingDao;
        this.aiProviderFactory = aiProviderFactory;
        this.selectedModel = selectedModel;
        this.statusService = statusService;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * @param provider the provider to use from now on
     * @param modelName its embedding model; empty for the built-in model, null to keep what is stored for
     *        this provider
     * @param queryPrefix null to keep it, or for a new model, to use the one we know it needs
     * @param confirmed whether the caller accepts that every document may be processed again
     * @throws InvalidArgumentException if the model can't be used; nothing has been changed then
     */
    public synchronized EmbeddingModelChange change(AiProvider provider, String modelName, String queryPrefix,
            boolean confirmed) {
        Map<AiSettingName, String> before = aiProviderFactory.readSettings();
        Map<AiSettingName, String> changes = changes(provider, modelName, queryPrefix, before);
        Map<AiSettingName, String> after = new EnumMap<>(AiSettingName.class);
        after.putAll(before);
        after.putAll(changes);

        Optional<ProviderEmbeddingSettings> settings = AiProviderFactory.embeddingSettings(after);
        TextEmbeddingModel model = selectedModel.with(settings);
        boolean otherModel = !identity(before).equals(model.identity());
        int dimensions = 0;
        if (otherModel && settings.isEmpty()) {
            dimensions = model.dimensions();
        } else if (otherModel) {
            if (!settings.get().isComplete()) {
                throw new InvalidArgumentException(settings.get().missingDetail() + " Enter it first.");
            }
            dimensions = test(settings.get());
        }

        boolean apply = confirmed || !otherModel;
        int documents = 0;
        if (otherModel) {
            documents = apply
                    ? transaction.execute(tx -> {
                        store(changes);
                        return treatmentDao.runAllAgain(Treatments.EMBEDDINGS);
                    })
                    : treatmentDao.countItemTreatments(Treatments.EMBEDDINGS);
        } else {
            transaction.executeWithoutResult(tx -> store(changes));
        }
        if (apply) {
            aiProviderFactory.clearCache();
            if (otherModel) {
                logger.info("Embedding model changed to {}; {} document(s) are processed again",
                        settings.map(Object::toString).orElse("the built-in model"), documents);
            }
            statusService.settingsChanged();
        }
        return new EmbeddingModelChange(apply, documents,
                settings.map(ProviderEmbeddingSettings::modelName).orElse(null),
                settings.map(ProviderEmbeddingSettings::queryPrefix).orElse(null),
                settings.map(ProviderEmbeddingSettings::host).orElse(null),
                apply ? null : chunkEmbeddingDao.describeStorage(dimensions));
    }

    /** Whether choosing this provider, with what is stored for it, would change the embedding model. */
    public boolean wouldChangeModel(AiProvider provider) {
        Map<AiSettingName, String> settings = aiProviderFactory.readSettings();
        String before = identity(settings);
        settings.put(AiSettingName.AI_PROVIDER, provider.name());
        return !before.equals(identity(settings));
    }

    /** Try the configured embedding model, for Test Connection. Empty if it works, otherwise the reason. */
    public Optional<String> findProblem() {
        ProviderEmbeddingSettings settings = aiProviderFactory.embeddingSettings()
                .orElseThrow(() -> new InvalidArgumentException("No provider embedding model is configured"));
        try {
            test(settings);
            return Optional.empty();
        } catch (InvalidArgumentException e) {
            return Optional.of(e.getMessage());
        }
    }

    private String identity(Map<AiSettingName, String> settings) {
        return selectedModel.with(AiProviderFactory.embeddingSettings(settings)).identity();
    }

    private static Map<AiSettingName, String> changes(AiProvider provider, String modelName, String queryPrefix,
            Map<AiSettingName, String> before) {
        Map<AiSettingName, String> changes = new EnumMap<>(AiSettingName.class);
        changes.put(AiSettingName.AI_PROVIDER, provider.name());
        AiSettingName nameKey = AiProviderFactory.embeddingModelKey(provider);
        String name = modelName == null ? null : modelName.strip();
        if (nameKey == null) {
            if (name != null && !name.isEmpty()) {
                throw new InvalidArgumentException(provider == AiProvider.NONE
                        ? "Choose an AI provider before entering an embedding model"
                        : provider.getDisplayName() + " has no embedding models");
            }
            return changes;
        }
        if (name != null && name.length() > MAX_NAME_LENGTH) {
            throw new InvalidArgumentException("The embedding model's name is too long");
        }
        if (queryPrefix != null && queryPrefix.length() > MAX_PREFIX_LENGTH) {
            throw new InvalidArgumentException("The query prefix is longer than " + MAX_PREFIX_LENGTH + " characters");
        }
        AiSettingName prefixKey = AiProviderFactory.queryPrefixKey(provider);
        boolean newName = name != null && !name.equals(before.getOrDefault(nameKey, ""));
        if (newName) {
            changes.put(nameKey, name);
        }
        if (newName && "".equals(name)) {
            changes.put(prefixKey, "");
        } else if (queryPrefix != null) {
            changes.put(prefixKey, queryPrefix);
        } else if (newName) {
            changes.put(prefixKey, ProviderTextEmbeddingModel.knownQueryPrefix(name));
        }
        return changes;
    }

    private void store(Map<AiSettingName, String> changes) {
        changes.forEach(systemSettingsDao::setSetting);
    }

    /**
     * The provider must answer, with vectors of one length that tell related texts from unrelated ones.
     *
     * @return that length
     */
    private int test(ProviderEmbeddingSettings settings) {
        ProviderTextEmbeddingModel model = new ProviderTextEmbeddingModel(settings);
        float[] query;
        List<float[]> texts;
        try {
            query = model.embedQuery(TEST_QUERY);
            texts = model.embedChunks(List.of(TEST_RELATED, TEST_UNRELATED));
        } catch (SystemIssueException | TextEmbeddingModel.TextTooLongException e) {
            logger.warn("The embedding model {} failed its test", settings, e);
            throw new InvalidArgumentException(e.getMessage());
        }
        if (texts.stream().anyMatch(vector -> vector.length != query.length)) {
            throw new InvalidArgumentException(settings.modelName() + " returns vectors of different lengths.");
        }
        if (similarity(query, texts.get(0)) <= similarity(query, texts.get(1))) {
            throw new InvalidArgumentException(settings.modelName()
                    + " doesn't rate related texts as more similar than unrelated ones, so it can't be used for search.");
        }
        return query.length;
    }

    /** Both are normalised already. */
    private static double similarity(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }
}
