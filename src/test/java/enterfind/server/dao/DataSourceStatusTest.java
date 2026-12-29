package enterfind.server.dao;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.scan.Treatments;

/** When a data source is shown as being processed: while an item is in flight, or can be claimed. */
class DataSourceStatusTest extends BaseDatabaseTest {

    private static final int MAX_FAILURES = 4;

    @Autowired
    private DataSourceDao dataSourceDao;
    @Autowired
    private TreatmentDao treatmentDao;

    @ParameterizedTest
    @EnumSource(ItemTreatmentStatus.class)
    void everyStatusButDoneIsWork(ItemTreatmentStatus status) {
        addDataSource("A", DataSourceStatus.IDLE);
        addItem("A", "item", Treatments.CONTENT, status, 0);

        assertThat(withWork()).isEqualTo(status == ItemTreatmentStatus.DONE ? Set.of() : Set.of("A"));
    }

    /** Sources share one queue, so most of the time a source that is being processed has nothing in flight. */
    @Test
    void sourcesThatTakeTurnsAllCount() {
        addDataSource("A", DataSourceStatus.IDLE);
        addDataSource("B", DataSourceStatus.IDLE);
        addDataSource("C", DataSourceStatus.IDLE);
        addItem("A", "a", Treatments.CONTENT, ItemTreatmentStatus.INPROGRESS, 0);
        addItem("B", "b", Treatments.CONTENT, ItemTreatmentStatus.NEW, 0);
        addItem("C", "c", Treatments.CONTENT, ItemTreatmentStatus.DONE, 0);

        assertThat(withWork()).containsExactlyInAnyOrder("A", "B");
    }

    @Test
    void itemsThatFailedTooOftenDoNotCount() {
        addDataSource("A", DataSourceStatus.IDLE);
        addItem("A", "item", Treatments.CONTENT, ItemTreatmentStatus.FAILED, MAX_FAILURES - 1);
        assertThat(withWork()).containsExactly("A");

        dbAccess.update("UPDATE ITEM_TREATMENTS SET failure_count = ?", MAX_FAILURES);
        assertThat(withWork()).isEmpty();
    }

    @Test
    void itemsOfAnUnavailableTreatmentDoNotCount() {
        addDataSource("A", DataSourceStatus.IDLE);
        addItem("A", "item", Treatments.CONTENT, ItemTreatmentStatus.NEW, 0);

        assertThat(treatmentDao.findDataSourcesWithWork(MAX_FAILURES, Set.of(Treatments.CONTENT))).isEmpty();
    }

    /** Recognition needs a successful detection, so it would wait for good. */
    @Test
    void itemsWhosePrerequisiteFailedForGoodDoNotCount() {
        addDataSource("A", DataSourceStatus.IDLE);
        addItem("A", "item", Treatments.FACE_DETECTION, ItemTreatmentStatus.FAILED, MAX_FAILURES);
        addTreatment("A", "item", Treatments.FACE_RECOGNITION, ItemTreatmentStatus.NEW, 0);
        assertThat(withWork()).isEmpty();

        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = 'DONE' WHERE status = 'FAILED'");
        assertThat(withWork()).containsExactly("A");
    }

    @Test
    void onlyChangesAreWrittenAndAScanIsNotHidden() {
        addDataSource("BUSY", DataSourceStatus.IDLE);
        addDataSource("FINISHED", DataSourceStatus.PROCESSING);
        addDataSource("SCANNED", DataSourceStatus.SCANNING);

        assertThat(dataSourceDao.updateProcessingStatuses(Set.of("BUSY", "SCANNED"))).isEqualTo(2);
        assertThat(status("BUSY")).isEqualTo(DataSourceStatus.PROCESSING);
        assertThat(status("FINISHED")).isEqualTo(DataSourceStatus.IDLE);
        assertThat(status("SCANNED")).isEqualTo(DataSourceStatus.SCANNING);

        assertThat(dataSourceDao.updateProcessingStatuses(Set.of("BUSY", "SCANNED"))).isZero();
        assertThat(dataSourceDao.updateProcessingStatuses(Set.of())).isEqualTo(1);
        assertThat(status("BUSY")).isEqualTo(DataSourceStatus.IDLE);
    }

    private Set<String> withWork() {
        return treatmentDao.findDataSourcesWithWork(MAX_FAILURES, Set.of());
    }

    private void addDataSource(String id, DataSourceStatus status) {
        dbAccess.update("""
                INSERT INTO DATA_SOURCES (id, name, type, config, status)
                VALUES (?, ?, 'LOCAL_FILESYSTEM', '{"localPath":"/test"}', ?)
                """, id, id, status.name());
    }

    private void addItem(String dataSourceId, String id, Treatments treatment, ItemTreatmentStatus status,
            int failures) {
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, date_scanned)
                VALUES (?, ?, ?, '', 10, NOW())
                """, id, dataSourceId, id + ".jpg");
        addTreatment(dataSourceId, id, treatment, status, failures);
    }

    private void addTreatment(String dataSourceId, String itemId, Treatments treatment, ItemTreatmentStatus status,
            int failures) {
        String id = "T" + treatment.ordinal() + dataSourceId;
        dbAccess.update("INSERT INTO DATASOURCE_TREATMENTS (id, datasource_id, treatment) VALUES (?, ?, ?)",
                id, dataSourceId, treatment.name());
        treatmentDao.addItemTreatment(id, itemId, status);
        dbAccess.update("UPDATE ITEM_TREATMENTS SET failure_count = ? WHERE datasource_treatment_id = ?", failures, id);
    }

    private DataSourceStatus status(String id) {
        return dataSourceDao.getDataSourceStats(id).dataSourceStatus();
    }
}
