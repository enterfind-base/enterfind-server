package enterfind.server.service;

import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Service;

import enterfind.server.dao.DBAccess;
import enterfind.server.dao.Schema;
import enterfind.server.exception.InvalidArgumentException;
import enterfind.server.model.DatabaseMaintenance;
import enterfind.server.model.DatabaseMaintenance.Status;

/**
 * Runs {@code VACUUM ANALYZE} on the whole database: every 6 hours
 * ({@link enterfind.server.scan.DatabaseMaintenanceScheduler}) and when an administrator asks for it. It is
 * safe while the database is in use; unlike {@code VACUUM FULL} it doesn't lock tables exclusively.
 *
 * <p><b>Why on request.</b> New entries of the text index wait in a list, and once that is nearly full
 * PostgreSQL may read every text instead of using the index. After a scan on the demo server, keyword
 * searches took 6 to 8 s instead of 0.13 s until a vacuum had emptied the list.
 *
 * <p><b>The state is only in memory.</b> It is set around the call itself, so it can't be left at RUNNING:
 * when the server stops, PostgreSQL cancels the vacuum. A run somebody started with {@code psql} isn't seen;
 * the two then take turns on each table. All of this assumes one server per database.
 */
@Service
public class DatabaseMaintenanceService {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseMaintenanceService.class);

    private final DBAccess dbAccess;
    private final Schema schema;
    private DatabaseMaintenance latest = DatabaseMaintenance.NOT_RUN;

    public DatabaseMaintenanceService(DBAccess dbAccess, Schema schema) {
        this.dbAccess = dbAccess;
        this.schema = schema;
    }

    public synchronized DatabaseMaintenance latest() {
        return latest;
    }

    /** Start a run in the background, unless one is in progress. Returns the run in progress either way. */
    public synchronized DatabaseMaintenance start() {
        if (schema.isSchemaUpdateInProgress()) {
            throw new InvalidArgumentException("The database is being updated. Try again when that is done.");
        }
        if (begin()) {
            Thread.ofPlatform().daemon().name("database-maintenance").start(this::vacuum);
        }
        return latest;
    }

    /** Run now and wait for it. Does nothing if a run is in progress. */
    public void runAndWait() {
        if (begin()) {
            vacuum();
        } else {
            logger.info("Skipping VACUUM ANALYZE: it is already running");
        }
    }

    private synchronized boolean begin() {
        if (latest.status() == Status.RUNNING) {
            return false;
        }
        latest = new DatabaseMaintenance(Status.RUNNING, LocalDateTime.now(), null, null);
        return true;
    }

    private void vacuum() {
        logger.info("Starting VACUUM ANALYZE");
        long start = System.nanoTime();
        Status status = Status.FAILED;
        String error = null;
        try {
            dbAccess.executeAdmin("VACUUM ANALYZE");
            status = Status.FINISHED;
        } catch (Exception e) {
            // Only maintenance: nothing else fails with it
            logger.error("Error running VACUUM ANALYZE", e);
            error = NestedExceptionUtils.getMostSpecificCause(e).getMessage();
        } finally {
            double seconds = (System.nanoTime() - start) / 1e9;
            finish(status, seconds, error);
            logger.info("VACUUM ANALYZE {} after {} ms", status, Math.round(seconds * 1000));
        }
    }

    private synchronized void finish(Status status, double seconds, String error) {
        latest = new DatabaseMaintenance(status, latest.dateStarted(), seconds, error);
    }
}
