package enterfind.server.scan.treatment;

import enterfind.server.model.DataSourceInterface;
import enterfind.server.scan.DataProviderInterface;
import enterfind.server.scan.Item;
import enterfind.server.scan.TreatmentOutput;

/**
 * DESIGN STUB, not wired in: not a {@code @Component} and not in the {@code Treatments} enum. The
 * EMBEDDINGS treatment: chunk the text other treatments extracted, embed it, and hand the vectors back
 * in {@link TreatmentOutput} for {@code TreatmentDao} to persist with everything else.
 *
 * <p><b>It never reads the file.</b> Its input is the CONTENT and OCR results already in the database
 * ({@code content}, {@code content-N}, {@code ocr-content}, {@code ocr-content-N}), so it needs no
 * temporary copy and no data provider connection. Metadata keys, file names and paths are not
 * embedded: names are already well served by keyword search.
 *
 * <h2>Dependencies</h2>
 *
 * <p>The second treatment-on-treatment dependency after FACE_RECOGNITION on FACE_DETECTION. That one is
 * hard-coded in {@code TreatmentDao}'s claim query and invalidation SQL; with two cases, move both to a
 * dependency declaration on the {@code Treatments} enum rather than adding more special cases. The
 * rules differ from faces because there are two possible sources:
 *
 * <ul>
 *   <li><b>Claimable</b> when no CONTENT or OCR row for the same item is pending (NEW, UPDATED,
 *       INPROGRESS, or FAILED below the ceiling). Not "when both are DONE": an item may have only one
 *       of them (OCR skips non-images), and a terminal failure of one must not block embedding the
 *       other's text.</li>
 *   <li><b>Re-driven</b> (DONE → UPDATED) when either source completes with new text.</li>
 *   <li><b>Adding</b> EMBEDDINGS to a source with neither CONTENT nor OCR enables CONTENT. OCR is never
 *       enabled implicitly: it is slow, and the operator should choose it.</li>
 *   <li><b>Removing</b> one source re-drives with the remaining text; removing both removes EMBEDDINGS.</li>
 *   <li>Also gated on the embedding model being ready, as FACE_RECOGNITION is, so rows don't burn their
 *       failure count while pgvector or the model is missing.</li>
 * </ul>
 *
 * <h2>Output</h2>
 *
 * <p>Vectors with their chunk offsets and model identity, plus {@code embeddings_truncated = true} only
 * when {@link TextChunker} stopped at the chunk limit, so truncated documents can be found with an
 * ordinary condition. An item with no text completes DONE with no vectors.
 *
 * <p><b>Cost.</b> About 15 chunks/s on a 10-core laptop with the built-in model; text volume, not file
 * count, decides the time. The 10,949 Gutenberg books on the demo server would be about 2.4 million
 * chunks, roughly two days. Needs its own concurrency cap ({@code ConcurrentEmbeddingHandlers}, default
 * 1), like the other ONNX handlers.
 */
public class EmbeddingsTreatmentHandler implements TreatmentHandler {

    @Override
    public TreatmentOutput apply(Item item, DataProviderInterface dataProvider, DataSourceInterface dataSource,
            String treatmentName) {
        throw new UnsupportedOperationException("Design stub");
    }
}
