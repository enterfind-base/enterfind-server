package enterfind.server.model;

/**
 * What an embedding model's vector size means for the database. For information only, before choosing a model;
 * the figures are estimates, made by {@link enterfind.server.dao.ChunkEmbeddingDao#describeStorage}.
 *
 * @param dimensions how many values each vector has
 * @param bytesPerMillionChunks database space for a million chunks
 * @param bytesForStoredChunks space for as many chunks as are stored now; null if there are none
 * @param searchCost data read by a search over everything, compared with a model of 1,024 dimensions
 * @param fitsInRow whether PostgreSQL can keep the vector in its row; if not, large collections search slowly
 */
public record VectorStorage(int dimensions, double bytesPerMillionChunks, Double bytesForStoredChunks,
        double searchCost, boolean fitsInRow) {}
