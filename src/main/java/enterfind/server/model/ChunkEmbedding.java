package enterfind.server.model;

/**
 * The vector of one chunk of an item's extracted text.
 *
 * @param startOffset   where the chunk starts in {@code TreatmentDao.getExtractedText}
 * @param endOffset     where it ends, exclusive
 * @param modelIdentity {@code TextEmbeddingModel.identity()} of the model that made the vector
 */
public record ChunkEmbedding(int startOffset, int endOffset, String modelIdentity, float[] vector) {}
