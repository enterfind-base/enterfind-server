package enterfind.server.dao;

import java.util.List;

import org.springframework.stereotype.Repository;

import enterfind.server.model.DatabaseExtension;
import enterfind.server.model.DatabaseExtension.Status;
import enterfind.server.model.DatabaseInfo;

/**
 * What the PostgreSQL server is and has. It reads PostgreSQL's catalogs only, so ENABLED doesn't prove that
 * an extension works; for pgvector, {@link enterfind.server.service.SemanticSearchStatusService} tests that.
 */
@Repository
public class DatabaseInfoDao {

    private final DBAccess dbAccess;

    public DatabaseInfoDao(DBAccess dbAccess) {
        this.dbAccess = dbAccess;
    }

    public DatabaseInfo getDatabaseInfo() {
        return new DatabaseInfo(
                dbAccess.queryForObject("SELECT current_setting('server_version')", String.class),
                List.of(
                        findExtension("pg_trgm", "Search in names, paths and attributes", true),
                        findExtension("vector", "Semantic search (pgvector)", false),
                        findExtension("pg_stat_statements", "Query statistics for administrators", false)));
    }

    DatabaseExtension findExtension(String name, String purpose, boolean required) {
        String sql = """
            SELECT (SELECT extversion FROM pg_extension WHERE extname = ?) AS version,
                   EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = ?) AS available
            """;
        return dbAccess.query(sql, (rs, rowNum) -> {
            String version = rs.getString("version");
            Status status = !rs.getBoolean("available") ? Status.NOT_INSTALLED
                    : version == null ? Status.AVAILABLE : Status.ENABLED;
            return new DatabaseExtension(name, purpose, required, status, version);
        }, name, name).getFirst();
    }
}
