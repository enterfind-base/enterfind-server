package enterfind.server.dao;

import java.util.List;

import enterfind.server.dao.SearchDAO;

/**
 * DESIGN STUB, not wired in. Storage and nearest-neighbour search for EMBEDDINGS chunk vectors, using
 * the pgvector extension.
 *
 * <h2>Table (to become {@code Schema.createChunkEmbeddingsTable})</h2>
 *
 * <pre>
 * CHUNK_EMBEDDINGS (
 *     item_treatment_id VARCHAR(16) NOT NULL REFERENCES ITEM_TREATMENTS(id) ON DELETE CASCADE,
 *     chunk_index       INTEGER NOT NULL,
 *     start_offset      INTEGER NOT NULL,   -- into the concatenated extracted text
 *     end_offset        INTEGER NOT NULL,
 *     model_identity    VARCHAR(128) NOT NULL,
 *     embedding         vector NOT NULL,    -- deliberately no dimension
 *     PRIMARY KEY (item_treatment_id, chunk_index)
 * )
 * </pre>
 *
 * <ul>
 *   <li><b>Anchored on the EMBEDDINGS item treatment</b>, like FACE_EMBEDDINGS, so removing the
 *       treatment or the item cascades the vectors away with no application code.</li>
 *   <li><b>{@code vector} without a dimension</b>: the built-in model gives 384 and provider models
 *       768 or 1,024, and a model change must not need a schema change. The cost is that a future
 *       vector index needs one partial index per model and dimension.</li>
 *   <li><b>Offsets, not chunk text.</b> The text is already stored by CONTENT and OCR; the offsets are
 *       enough to show the best-matching chunk.</li>
 *   <li><b>{@code model_identity}</b> is a plain string, not a foreign key, for the same reason as
 *       {@code FACE_EMBEDDINGS.model_hash}; searches filter on the current identity.</li>
 * </ul>
 *
 * <h2>No vector index (HNSW) in the first release</h2>
 *
 * <p>Measured on pgvector 0.6.0 (Ubuntu 24.04's package), 384-dimension vectors, 20,000 items:
 *
 * <pre>
 * exact search, 400,000 chunks, best chunk per item, top 100:
 *     no filter 493 ms   filter keeps 50% 141 ms   10% 56 ms   1% 2 ms
 * HNSW over 50,000 chunks, asked for 100 rows:
 *     no filter 0.1-0.4 ms, 40-100 rows   filter keeps 10%: 5-22 rows   1%: 0-3 rows
 * </pre>
 *
 * <p>HNSW applies filters after the approximate scan, so selective filters return far fewer rows than
 * asked for: wrong results, not slow ones. pgvector 0.8 added iterative scans for this. Exact search is
 * correct and fast enough to start with, and the index can be added to the same table later without
 * re-embedding. The test vectors were variations on real receipt vectors, not real book text.
 *
 * <h2>Enabling the extension</h2>
 *
 * <p>{@code CREATE EXTENSION vector} needed a superuser on 0.6.0, whereas {@code pg_trgm}, which
 * {@code Schema} creates today, is a trusted extension the database owner can create. So the schema
 * code must not assume it can; see {@link enterfind.server.service.SemanticSearchStatusService}.
 */
public class ChunkEmbeddingDao {

    /** Results returned by a semantic search, before paging. */
    public static final int TOP_N = 100;

    /** One ranked item: its best chunk's distance and offsets. */
    public record ItemMatch(String itemId, double score, int chunkStart, int chunkEnd) {}

    /**
     * Rank items by their single best chunk against the query vector, among the items the ordinary
     * filters admit, and return at most {@link #TOP_N}.
     *
     * <p><b>Filters first, then rank.</b> The same name, folder and condition SQL as
     * {@link SearchDAO}'s keyword path produces the candidate item set; ranking happens within it. A
     * facet click is just another condition, so it ranks again within that value and can return more
     * items than the facet's count showed. That was chosen over narrowing the previous 100, because the
     * same filters then give the same results whatever order they were added in.
     *
     * <p><b>Top-N, not a similarity cutoff.</b> With the built-in model, unrelated queries ("symptoms
     * of kidney disease" against receipts) scored about as high as real matches: a cutoff keeping half
     * the relevant receipts still admitted about 10 per off-topic query. Per-query normalisation did
     * not help. Only bge-m3 separated them, so a cutoff could return with a stronger model. Until then
     * {@code totalHits} and facets describe the top {@link #TOP_N}, and the UI says so.
     *
     * <p>Sort is by relevance, ties broken by item id. Sorting by modified date reorders these same
     * items and never brings in others.
     */
    public List<ItemMatch> findNearestItems(float[] queryVector, String modelIdentity) {
        throw new UnsupportedOperationException("Design stub");
    }
}
