package enterfind.server.dao;

/**
 * An item treatment's results were not saved, because its row was changed or deleted while it was being
 * processed: the item is gone, or the input it was computed from has been replaced. Not a failure. If
 * there is still something to do, the row is already pending again.
 */
public class StaleItemTreatmentException extends RuntimeException {

    StaleItemTreatmentException(String itemTreatmentId, int version) {
        super("Item treatment " + itemTreatmentId + " is no longer at version " + version);
    }
}
