package enterfind.server.scan.treatment;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import enterfind.server.dao.TreatmentDao;
import enterfind.server.dao.UserSettingsDao;
import enterfind.server.model.ChunkEmbedding;
import enterfind.server.model.DataSourceInterface;
import enterfind.server.model.FieldNameConstants;
import enterfind.server.model.UserSettingName;
import enterfind.server.scan.DataProviderInterface;
import enterfind.server.scan.Item;
import enterfind.server.scan.TreatmentOutput;
import enterfind.server.scan.TreatmentResult;
import enterfind.server.service.SemanticSearchStatusService;
import enterfind.server.util.ResizableSemaphore;
import jakarta.annotation.PostConstruct;

/**
 * The EMBEDDINGS treatment: chunk the text other treatments extracted, embed it, and hand the vectors
 * back in {@link TreatmentOutput} for {@code TreatmentDao} to persist with everything else.
 *
 * <p><b>It never reads the file.</b> Its input is the CONTENT and OCR results already in the database
 * ({@link TreatmentDao#getExtractedText}), so it needs no temporary copy and no data provider
 * connection. Metadata keys, file names and paths are not embedded: names are already well served by
 * keyword search.
 *
 * <h2>Dependencies</h2>
 *
 * <p>Declared on {@code Treatments.EMBEDDINGS}; {@link enterfind.server.scan.TreatmentDependency} says
 * what that means. The choices particular to this treatment:
 *
 * <ul>
 *   <li><b>It waits until neither CONTENT nor OCR has work left,</b> not until both are DONE: an item may
 *       have only one of them (OCR skips non-images), and a terminal failure of one must not block
 *       embedding the other's text.</li>
 *   <li><b>Only CONTENT is ever enabled automatically.</b> OCR is slow, and the operator should choose
 *       it.</li>
 * </ul>
 *
 * <p>Item treatment rows for existing items are created by the source's next scan, as for every other
 * treatment.
 *
 * <h2>Pausing</h2>
 *
 * <p>While semantic search isn't ready, rows are not claimed. When pgvector or the model goes while a
 * document is in hand, {@link #isOutage} checks again: if the status is no longer READY the row returns
 * to pending with its failure count unchanged, and if it still is, the failure was the document's and
 * counts. An AI provider's outages take the same way.
 *
 * <h2>Concurrency</h2>
 *
 * <p>{@code ConcurrentEmbeddingHandlers} (default 1) limits indexing only; search queries go to the model
 * directly and never wait here. While every slot is taken no more rows are claimed, so the other
 * processor threads carry on with other treatments instead of queueing here with their time limit
 * running.
 *
 * <p><b>A chunk the model rejects as too long</b> is split in two, each half with its own offsets, and
 * retried. Only provider models, which size chunks by estimate, can reject one; it is neither a failure
 * nor a pause. The answer doesn't say which chunk it was, so a rejected batch is halved first. Halves
 * can take a document over the chunk limit, because its text was within it. See
 * {@link ProviderTextEmbeddingModel}.
 *
 * <h2>Output</h2>
 *
 * <p>Vectors with their chunk offsets and model identity, plus {@code embeddings_truncated = true} only
 * when {@link TextChunker} stopped at the chunk limit, so truncated documents can be found with an
 * ordinary condition. An item with no text completes DONE with no vectors.
 *
 * <p><b>Cost.</b> About 15 chunks/s on a 10-core laptop with the built-in model; text volume, not file
 * count, decides the time. The 10,949 Gutenberg books on the demo server would be about 2.4 million
 * chunks, roughly two days.
 */
@Component
public class EmbeddingsTreatmentHandler implements TreatmentHandler {

    private static final Logger logger = LoggerFactory.getLogger(EmbeddingsTreatmentHandler.class);

    public static final int DEFAULT_MAX_CHUNKS = 200;

    /** Chunks per call to the model. Between calls an interrupt is noticed. */
    private static final int BATCH_SIZE = 32;

    private final TreatmentDao treatmentDao;
    private final UserSettingsDao userSettingsDao;
    private final TextEmbeddingModel selectedModel;
    private final SemanticSearchStatusService statusService;

    private final ResizableSemaphore semaphore = new ResizableSemaphore(1);
    private volatile int maxChunks = DEFAULT_MAX_CHUNKS;

    public EmbeddingsTreatmentHandler(TreatmentDao treatmentDao, UserSettingsDao userSettingsDao,
            TextEmbeddingModel model, SemanticSearchStatusService statusService) {
        this.treatmentDao = treatmentDao;
        this.userSettingsDao = userSettingsDao;
        this.selectedModel = model;
        this.statusService = statusService;
    }

    @PostConstruct
    void registerSettingObservers() {
        updateConcurrency(userSettingsDao.getSetting(UserSettingName.CONCURRENT_EMBEDDING_HANDLERS).orElse("1"));
        userSettingsDao.addSettingObserver(UserSettingName.CONCURRENT_EMBEDDING_HANDLERS, this::updateConcurrency);
        updateMaxChunks(userSettingsDao.getSetting(UserSettingName.EMBEDDING_MAX_CHUNKS_PER_DOCUMENT)
                .orElse(Integer.toString(DEFAULT_MAX_CHUNKS)));
        userSettingsDao.addSettingObserver(UserSettingName.EMBEDDING_MAX_CHUNKS_PER_DOCUMENT, this::updateMaxChunks);
    }

    private void updateConcurrency(String value) {
        parsePositive(UserSettingName.CONCURRENT_EMBEDDING_HANDLERS, value).ifPresent(semaphore::resize);
    }

    private void updateMaxChunks(String value) {
        parsePositive(UserSettingName.EMBEDDING_MAX_CHUNKS_PER_DOCUMENT, value).ifPresent(it -> maxChunks = it);
    }

    /** Empty, and the old value stays in use, if it isn't a number of at least 1. */
    private static Optional<Integer> parsePositive(UserSettingName setting, String value) {
        try {
            int number = Integer.parseInt(value.trim());
            if (number >= 1) {
                logger.info("{} set to {}", setting, number);
                return Optional.of(number);
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        logger.warn("Invalid {} value (must be at least 1): {}", setting, value);
        return Optional.empty();
    }

    @Override
    public Optional<String> whyUnavailable() {
        return statusService.whyUnavailable();
    }

    @Override
    public int maxAtOnce() {
        return semaphore.getPermits();
    }

    @Override
    public boolean isOutage(Throwable failure) {
        statusService.checkAfter(failure);
        return statusService.whyUnavailable().isPresent();
    }

    @Override
    public TreatmentOutput apply(Item item, DataProviderInterface dataProvider, DataSourceInterface dataSource,
            String treatmentName) {
        try {
            semaphore.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to embed " + item.getFullPath(), e);
        }
        try {
            return embed(item, treatmentName);
        } finally {
            semaphore.release();
        }
    }

    private TreatmentOutput embed(Item item, String treatmentName) {
        TextEmbeddingModel model = selectedModel.snapshot();
        String text = treatmentDao.getExtractedText(item.getId());
        TextChunker.Result result = TextChunker.chunk(text, maxChunks, model::countTokens);
        List<TextChunker.Chunk> chunks = result.chunks();

        List<ChunkEmbedding> embeddings = new ArrayList<>(chunks.size());
        for (int from = 0; from < chunks.size(); from += BATCH_SIZE) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Interrupted while embedding " + item.getFullPath());
            }
            embedBatch(model, chunks.subList(from, Math.min(from + BATCH_SIZE, chunks.size())), embeddings);
        }

        List<TreatmentResult> results = new ArrayList<>();
        results.add(new TreatmentResult(FieldNameConstants.FIELD_TREATMENT_TYPE, treatmentName));
        if (result.truncated()) {
            results.add(new TreatmentResult(FieldNameConstants.FIELD_EMBEDDINGS_TRUNCATED, "true"));
        }
        logger.info("Embedded {} chunk(s) of {}{}", embeddings.size(), item.getFullPath(),
                result.truncated() ? " (truncated)" : "");
        return TreatmentOutput.ofEmbeddings(results, embeddings);
    }

    private static void embedBatch(TextEmbeddingModel model, List<TextChunker.Chunk> batch,
            List<ChunkEmbedding> embeddings) {
        List<float[]> vectors;
        try {
            vectors = model.embedChunks(batch.stream().map(TextChunker.Chunk::text).toList());
        } catch (TextEmbeddingModel.TextTooLongException e) {
            List<TextChunker.Chunk> smaller = batch.size() == 1 ? TextChunker.split(batch.getFirst()) : batch;
            if (smaller.size() == 1) {
                throw e;
            }
            embedBatch(model, smaller.subList(0, smaller.size() / 2), embeddings);
            embedBatch(model, smaller.subList(smaller.size() / 2, smaller.size()), embeddings);
            return;
        }
        for (int i = 0; i < batch.size(); i++) {
            embeddings.add(new ChunkEmbedding(batch.get(i).start(), batch.get(i).end(), model.identity(),
                    vectors.get(i)));
        }
    }
}
