package enterfind.server.model;

import java.time.LocalDateTime;

/**
 * The latest run of the database maintenance since the server started.
 *
 * @param dateStarted     null if there was none
 * @param durationSeconds null until it is over
 * @param error           why it failed, otherwise null. For administrators only: it can hold internal details
 */
public record DatabaseMaintenance(Status status, LocalDateTime dateStarted, Double durationSeconds, String error) {

    public enum Status { NOT_RUN, RUNNING, FINISHED, FAILED }

    public static final DatabaseMaintenance NOT_RUN = new DatabaseMaintenance(Status.NOT_RUN, null, null, null);
}
