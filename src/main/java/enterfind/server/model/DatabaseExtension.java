package enterfind.server.model;

/**
 * A PostgreSQL extension Enterfind uses, and its state in the current database.
 *
 * @param required whether Enterfind can't run without it
 * @param version  the version switched on in this database; null if none is
 */
public record DatabaseExtension(String name, String purpose, boolean required, Status status, String version) {

    public enum Status {
        /** Switched on in this database. */
        ENABLED,
        /** The PostgreSQL server has it, but it isn't switched on in this database. */
        AVAILABLE,
        /** The PostgreSQL server doesn't have it, even if the database says it was switched on. */
        NOT_INSTALLED
    }
}
