package enterfind.server.dao;

import java.sql.SQLException;
import java.util.List;

import org.springframework.jdbc.UncategorizedSQLException;

import enterfind.server.model.SemanticMatch;

/**
 * The real pgvector until {@link #setBroken}; then what PostgreSQL gives when its library has gone.
 *
 * <p>Has to be in this package: as a bean it is proxied, and a proxy made in another package can't pass
 * on the package-private methods of {@link ChunkEmbeddingDao}.
 */
public class BreakablePgvector extends ChunkEmbeddingDao {

    private volatile boolean broken;

    public BreakablePgvector(DBAccess dbAccess) {
        super(dbAccess);
    }

    /** A method, not a field: the proxy has fields of its own. */
    public void setBroken(boolean broken) {
        this.broken = broken;
    }

    @Override
    public void runTestQuery() {
        if (broken) {
            throw libraryMissing();
        }
        super.runTestQuery();
    }

    @Override
    List<SemanticMatch> findNearestItems(float[] queryVector, String modelIdentity,
            SearchDAO.SqlWithParams candidates) {
        if (broken) {
            throw libraryMissing();
        }
        return super.findNearestItems(queryVector, modelIdentity, candidates);
    }

    public static RuntimeException libraryMissing() {
        return new UncategorizedSQLException("test", "SELECT",
                new SQLException("could not access file \"$libdir/vector\"", "58P01"));
    }
}
