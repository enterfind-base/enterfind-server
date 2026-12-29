package enterfind.server.scan.treatment;

import java.util.Optional;

import enterfind.server.model.DataSourceInterface;
import enterfind.server.scan.DataProviderInterface;
import enterfind.server.scan.Item;
import enterfind.server.scan.TreatmentOutput;

/**
 * Interface for treatment handlers that extract metadata and content from items.
 *
 * <p>Handlers compute; they do not persist. Everything a handler produces is returned to
 * {@link enterfind.server.scan.TreatmentProcessor}, which writes it in one transaction. A handler
 * that writes to the database itself commits outside that transaction and creates a window where
 * its rows and its treatment results disagree.
 */
public interface TreatmentHandler {

    /**
     * Apply the treatment to the given item and return everything it produced.
     *
     * @param item the item to process
     * @param dataProvider the data provider to access file contents
     * @param dataSource the data source containing the item
     * @param treatmentName the name of the treatment being applied (from Treatments enum)
     * @return the treatment's key-value results, plus any typed side data it owns
     */
    TreatmentOutput apply(Item item, DataProviderInterface dataProvider, DataSourceInterface dataSource, String treatmentName);

    /**
     * Returns true if this handler can process the given item.
     * Handlers that only support certain file types should override this to avoid
     * creating item_treatments rows for files they will silently skip.
     * Defaults to true (process all items).
     */
    default boolean canProcess(Item item) {
        return true;
    }

    /**
     * Why this treatment can't run at all at the moment, in words for an administrator; empty when it
     * can. Meanwhile its items stay pending, and it can't be added to a data source. Asked before every
     * claim, so it must be cheap.
     */
    default Optional<String> whyUnavailable() {
        return Optional.empty();
    }

    /** How many items of this treatment can be processed at once. No more than that are claimed. */
    default int maxAtOnce() {
        return Integer.MAX_VALUE;
    }

    /**
     * Whether a failure to process or save an item came from something this treatment depends on having
     * stopped working, rather than from the item. The item then stays pending and the failure isn't
     * counted, so {@link #whyUnavailable} must report the same problem, or the item is tried forever.
     */
    default boolean isOutage(Throwable failure) {
        return false;
    }
}
