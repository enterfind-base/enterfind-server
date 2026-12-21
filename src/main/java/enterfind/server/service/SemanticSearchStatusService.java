package enterfind.server.service;

/**
 * DESIGN STUB, not wired in. Works out whether semantic search can run and, if not, what the operator
 * should do next. Re-checked on demand ("Check again"), so installing pgvector needs no restart.
 *
 * <p>The extension is a dependency of semantic search only. Enterfind must boot and run everything else
 * without it, so nothing in {@code Schema.initializeSchema()} may fail when it is missing: create the
 * vector table only once the extension exists.
 *
 * <h2>Getting pgvector, by install type</h2>
 *
 * <ul>
 *   <li><b>Compose:</b> the stock {@code postgres:16-alpine} image lacks pgvector. Switching to an
 *       image that has it keeps the data volume, but moving between Alpine (musl) and Debian (glibc)
 *       changes text collation, so existing text indexes then need {@code REINDEX}. Prefer an
 *       Alpine-based image with pgvector, built or chosen deliberately. Open item.</li>
 *   <li><b>Installer</b> (separate repository): its bundled PostgreSQL must include pgvector on
 *       Windows, macOS and Linux. The largest open item; check feasibility before building much.</li>
 *   <li><b>External or managed PostgreSQL:</b> the operator or provider installs it.</li>
 * </ul>
 *
 * <p>The official postgres image makes {@code POSTGRES_USER} a superuser, so Compose installs can
 * usually run {@code CREATE EXTENSION} themselves; installer and managed databases may not, hence
 * {@link Status#ADMINISTRATOR_NEEDED}.
 */
public class SemanticSearchStatusService {

    /** Shown in Settings with the next step for each. A semantic search in any state but READY is a typed error, never a silent keyword search. */
    public enum Status {
        EXTENSION_NOT_INSTALLED,
        NOT_ENABLED,
        ADMINISTRATOR_NEEDED,
        DOWNLOADING_MODEL,
        MODEL_DOWNLOAD_FAILED,
        PROVIDER_UNAVAILABLE,
        READY
    }

    public Status currentStatus() {
        throw new UnsupportedOperationException("Design stub");
    }
}
