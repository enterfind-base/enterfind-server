package enterfind.server.dao;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Repository;

import enterfind.server.model.ChunkEmbedding;
import enterfind.server.model.SemanticMatch;
import enterfind.server.model.VectorStorage;

/**
 * Storage and nearest-neighbour search for EMBEDDINGS chunk vectors, using the pgvector extension.
 *
 * <h2>Table ({@link Schema#createChunkEmbeddingsTable})</h2>
 *
 * <pre>
 * CHUNK_EMBEDDINGS (
 *     item_treatment_id VARCHAR(16) NOT NULL REFERENCES ITEM_TREATMENTS(id) ON DELETE CASCADE,
 *     chunk_index       INTEGER NOT NULL,
 *     start_offset      INTEGER NOT NULL,   -- into the concatenated extracted text
 *     end_offset        INTEGER NOT NULL,
 *     model_identity    VARCHAR(128) NOT NULL,
 *     embedding         halfvec NOT NULL,   -- deliberately no dimension
 *     PRIMARY KEY (item_treatment_id, chunk_index)
 * )
 * </pre>
 *
 * <ul>
 *   <li><b>Anchored on the EMBEDDINGS item treatment</b>, like FACE_EMBEDDINGS, so removing the
 *       treatment or the item cascades the vectors away with no application code.</li>
 *   <li><b>{@code halfvec} without a dimension</b>: the built-in model gives 384 and provider models
 *       768 or 1,024, and a model change must not need a schema change. The cost is that a future
 *       vector index needs one partial index per model and dimension.</li>
 *   <li><b>Offsets, not chunk text.</b> The text is already stored by CONTENT and OCR; the offsets are
 *       enough to show the best-matching chunk.</li>
 *   <li><b>Only DONE rows are searched.</b> Offsets point into text that can change. New text moves the
 *       EMBEDDINGS row out of DONE in the same transaction, so for DONE rows the offsets always match
 *       the stored text.</li>
 *   <li><b>{@code model_identity}</b> is a plain string, not a foreign key, for the same reason as
 *       {@code FACE_EMBEDDINGS.model_hash}; searches filter on the current identity.</li>
 * </ul>
 *
 * <h2>Exact search over compact rows, no vector index</h2>
 *
 * <p>Every search compares the query with every chunk the filters admit, so what matters is how much has to
 * be read for that:
 *
 * <ul>
 *   <li><b>Half precision</b> ({@code halfvec}, pgvector 0.7 or newer) halves the vectors. On the books below,
 *       an exact search over them found all of the 100 closest chunks that full precision finds, for each of
 *       20 queries.</li>
 *   <li><b>{@code toast_tuple_target = 8160}</b> keeps a row in one piece. By default PostgreSQL moves values
 *       of a row over 2 KB to a separate table, and every comparison then needs a lookup there. With 1,024
 *       dimensions even a half precision row is over 2 KB. {@code STORAGE MAIN} on the vector alone isn't
 *       enough: PostgreSQL then moves {@code model_identity} instead. Vectors over about 4,000 dimensions
 *       don't fit in a page and are still moved out, so they work, slowly.</li>
 * </ul>
 *
 * <p>Measured with 1,846,269 chunks of 1,024 dimensions (12,577 documents, mostly books), 8 CPUs, PostgreSQL's
 * default of 2 parallel workers, best chunk per document, top 100:
 *
 * <pre>
 *                                                      table      no filter   737 receipts
 * full precision, outside the row, DISTINCT ON         10.0 GB    19 s        0.2 s
 * half precision, in the row, DISTINCT ON               4.9 GB    4.1-5.5 s
 * half precision, in the row, as in findNearestItems    4.9 GB    1.1 s       0.03 s
 * </pre>
 *
 * <p>HNSW was measured on the same chunks and not chosen. With the receipts filter it found 5% of the right
 * top 10 and was slower than exact search. Without a filter it took 0.1 to 0.3 s and found about 94% of the
 * 100 closest chunks, but one of four builds found nothing at all for a query, and a build needs up to 7 GB
 * of memory or half an hour. It can still be added to this table later without embedding anything again.
 *
 * <h2>Enabling the extension</h2>
 *
 * <p>{@code CREATE EXTENSION vector} needs a superuser (0.6.0, and still 1.0.0), whereas {@code pg_trgm}, which
 * {@code Schema} creates today, is a trusted extension the database owner can create. So the schema
 * code must not assume it can; see {@link enterfind.server.service.SemanticSearchStatusService}.
 */
@Repository
public class ChunkEmbeddingDao {

    /** Results returned by a semantic search, before paging. */
    public static final int TOP_N = 100;

    /** Vectors with more values may not fit in a PostgreSQL page, together with the rest of their row. */
    static final int MAX_DIMENSIONS_IN_ROW = 3_900;
    private static final int PAGE_BYTES = 8_192;

    private final DBAccess dbAccess;

    public ChunkEmbeddingDao(DBAccess dbAccess) {
        this.dbAccess = dbAccess;
    }

    /** The version of pgvector switched on in this database, or empty. Doesn't prove that it works. */
    public Optional<String> findExtensionVersion() {
        return dbAccess.queryForList("SELECT extversion FROM pg_extension WHERE extname = 'vector'", String.class)
                .stream().findFirst();
    }

    /** Whether the database server has pgvector to switch on. */
    public boolean isExtensionAvailable() {
        return !dbAccess.queryForList("SELECT name FROM pg_available_extensions WHERE name = 'vector'", String.class)
                .isEmpty();
    }

    /**
     * Compare two vectors, which loads pgvector's library. Throws if it doesn't work, and also if pgvector is
     * older than 0.7, which has no {@code halfvec}.
     */
    public void runTestQuery() {
        dbAccess.queryForObject("SELECT '[1,0]'::halfvec <=> '[0,1]'::halfvec", Double.class);
    }

    /** What vectors of this size mean for the database, also for as many chunks as it holds now. */
    public VectorStorage describeStorage(int dimensions) {
        double perChunk = bytesPerChunk(dimensions);
        long chunks = countChunks();
        return new VectorStorage(dimensions, perChunk * 1_000_000, chunks == 0 ? null : perChunk * chunks,
                perChunk / bytesPerChunk(1_024), dimensions <= MAX_DIMENSIONS_IN_ROW);
    }

    /** Estimated from how PostgreSQL lays out rows: whole rows per page, plus the primary key. */
    static double bytesPerChunk(int dimensions) {
        int vector = 2 * dimensions + 8;
        int primaryKey = 45;
        if (dimensions > MAX_DIMENSIONS_IN_ROW) {
            return vector * 1.07 + 150 + primaryKey; // cut into pieces, in PostgreSQL's separate table
        }
        int row = vector + 120;
        return (double) PAGE_BYTES / (PAGE_BYTES / row) + primaryKey;
    }

    /** Zero without pgvector, when there is no table. */
    private long countChunks() {
        boolean tableExists = dbAccess.queryForObject("SELECT to_regclass('chunk_embeddings') IS NOT NULL",
                Boolean.class);
        return tableExists ? dbAccess.queryForObject("SELECT count(*) FROM CHUNK_EMBEDDINGS", Long.class) : 0;
    }

    /** Switch pgvector on. Usually needs a superuser. */
    public void createExtension() {
        dbAccess.executeAdmin("CREATE EXTENSION IF NOT EXISTS vector");
    }

    /**
     * Replace an item treatment's vectors; an empty list clears them. Package-private because
     * {@link TreatmentDao#saveTreatmentOutput} must call it, in the transaction that marks the row DONE.
     */
    void replaceChunkEmbeddings(String itemTreatmentId, List<ChunkEmbedding> chunks) {
        dbAccess.update("DELETE FROM CHUNK_EMBEDDINGS WHERE item_treatment_id = ?", itemTreatmentId);
        if (chunks.isEmpty()) {
            return;
        }
        List<Object[]> rows = new ArrayList<>(chunks.size());
        for (ChunkEmbedding chunk : chunks) {
            // pgvector's text form, [1.0,2.0], is also what Arrays.toString gives.
            rows.add(new Object[] {itemTreatmentId, rows.size(), chunk.startOffset(), chunk.endOffset(),
                    chunk.modelIdentity(), Arrays.toString(chunk.vector())});
        }
        dbAccess.batchUpdate("""
                INSERT INTO CHUNK_EMBEDDINGS
                    (item_treatment_id, chunk_index, start_offset, end_offset, model_identity, embedding)
                VALUES (?, ?, ?, ?, ?, ?::halfvec)
                """, rows);
    }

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
     *
     * <p>{@link enterfind.server.service.SemanticSearchService} keeps the list briefly, because one search
     * needs it several times.
     *
     * <p><b>Distances first, chunk positions last.</b> Grouping by document is work PostgreSQL shares between
     * parallel processes; {@code DISTINCT ON} would have to sort every chunk. Only for the documents in the
     * result is the best chunk then looked up.
     *
     * <p>Package-private because {@link SearchDAO#findNearestItems} knows the filters.
     *
     * @param candidates a query for the ids of the items to rank, or null for all of them
     */
    List<SemanticMatch> findNearestItems(float[] queryVector, String modelIdentity,
            SearchDAO.SqlWithParams candidates) {
        // The model is filtered on before any distance is computed: vectors of different lengths can't be
        // compared, and PostgreSQL would raise an error.
        String sql = """
                SELECT nearest.*, best.start_offset, best.end_offset
                FROM (
                    SELECT it.id AS item_treatment_id, it.item_id, it.version, ranked.distance
                    FROM (
                        SELECT ce.item_treatment_id, min(ce.embedding <=> ?::halfvec) AS distance
                        FROM CHUNK_EMBEDDINGS ce
                        WHERE ce.model_identity = ? AND ce.item_treatment_id IN (
                            SELECT it.id FROM ITEM_TREATMENTS it WHERE it.status = 'DONE' %s)
                        GROUP BY ce.item_treatment_id
                    ) ranked
                    JOIN ITEM_TREATMENTS it ON it.id = ranked.item_treatment_id
                    ORDER BY ranked.distance, it.item_id
                    LIMIT ?
                ) nearest
                CROSS JOIN LATERAL (
                    SELECT ce.start_offset, ce.end_offset
                    FROM CHUNK_EMBEDDINGS ce
                    WHERE ce.item_treatment_id = nearest.item_treatment_id
                    ORDER BY ce.embedding <=> ?::halfvec, ce.chunk_index
                    LIMIT 1
                ) best
                ORDER BY nearest.distance, nearest.item_id
                """.formatted(candidates == null ? "" : "AND it.item_id IN (" + candidates.getSql() + ")");
        String vector = Arrays.toString(queryVector);
        List<Object> params = new ArrayList<>();
        params.add(vector);
        params.add(modelIdentity);
        if (candidates != null) {
            params.addAll(candidates.getParameters());
        }
        params.add(TOP_N);
        params.add(vector);
        // A plan for any filter and any query vector took over 28 seconds where this one takes 1.
        return dbAccess.queryWithFreshPlan(sql, (rs, rowNum) -> new SemanticMatch(rs.getString("item_id"),
                1 - rs.getDouble("distance"), rs.getInt("start_offset"), rs.getInt("end_offset"),
                rs.getString("item_treatment_id"), rs.getInt("version")), params.toArray());
    }
}
