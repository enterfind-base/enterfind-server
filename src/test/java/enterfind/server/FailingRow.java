package enterfind.server;

import enterfind.server.dao.DBAccess;

/**
 * Makes PostgreSQL refuse to change one row, to stop an operation that works in batches at a known point.
 * Always {@link #remove} it in {@code @AfterEach}: the trigger would outlive the test in the shared database.
 */
public final class FailingRow {

    private static final String NAME = "test_failing_row";

    private FailingRow() {
    }

    /** @param operation DELETE or UPDATE */
    public static void install(DBAccess dbAccess, String operation, String table, String id) {
        dbAccess.execute("""
                CREATE OR REPLACE FUNCTION %s() RETURNS trigger AS $$
                BEGIN RAISE EXCEPTION 'refused by the test'; END
                $$ LANGUAGE plpgsql""".formatted(NAME));
        dbAccess.execute("CREATE TRIGGER %s BEFORE %s ON %s FOR EACH ROW WHEN (OLD.id = '%s') EXECUTE FUNCTION %s()"
                .formatted(NAME, operation, table, id, NAME));
    }

    public static void remove(DBAccess dbAccess) {
        dbAccess.execute("DROP FUNCTION IF EXISTS %s() CASCADE".formatted(NAME));
    }
}
