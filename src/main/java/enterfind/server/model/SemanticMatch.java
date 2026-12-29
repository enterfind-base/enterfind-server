package enterfind.server.model;

/**
 * One item found by a semantic search, with its best chunk.
 *
 * @param score cosine similarity of the best chunk and the query, at most 1; comparable within one search
 *     only
 * @param chunkStart where the best chunk starts in the item's extracted text
 * @param itemTreatmentId the item's EMBEDDINGS item treatment
 * @param version its version when it was ranked. New text moves the version on, so an unchanged version
 *     means that the offsets still fit the stored text
 */
public record SemanticMatch(String itemId, double score, int chunkStart, int chunkEnd, String itemTreatmentId,
        int version) {}
