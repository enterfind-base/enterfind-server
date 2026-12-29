package enterfind.server.dao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.FailingRow;
import enterfind.server.model.DataSourceType;
import enterfind.server.scan.Treatments;

/**
 * Changes to more rows than one batch holds: what an interruption leaves, and that running them again
 * finishes the job. One row in the second batch refuses the change, so the first batch is done by then.
 */
class BatchedChangesTest extends BaseDatabaseTest {

    private static final int ITEMS = DBAccess.BATCH_SIZE + 50;
    private static final String DS = "BATCHTEST01";
    private static final String DS_NAME = "Batch test";
    private static final String ALL = "SELECT count(*) FROM ";

    @Autowired
    private TreatmentDao treatmentDao;
    @Autowired
    private DataSourceDao dataSourceDao;
    @Autowired
    private Schema schema;

    private DaoTestFixtures fixtures;

    /** Ids are padded, so that their order is the number's: i0001, i0002... */
    @BeforeEach
    void createItems() {
        fixtures = new DaoTestFixtures(dbAccess, DS);
        fixtures.insertDataSource(DS_NAME);
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, date_scanned)
                SELECT 'i' || lpad(n::text, 4, '0'), ?, 'file' || n || '.pdf', 'docs', 0, NOW()
                FROM generate_series(1, ?) n""", DS, ITEMS);
    }

    @AfterEach
    void removeFailingRow() {
        FailingRow.remove(dbAccess);
    }

    // ==================== Removing a treatment ====================

    @Test
    void removingATreatmentStopsItsQueueFirst() {
        addRows("content", Treatments.CONTENT, "DONE");
        // The last ids, which come first only because they are unfinished.
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = 'NEW' WHERE id > ?", rowId("content", ITEMS - 20));
        assertThat(claimable(Treatments.CONTENT)).isEqualTo(20);
        FailingRow.install(dbAccess, "DELETE", "ITEM_TREATMENTS", rowId("content", ITEMS - 20));

        assertThatThrownBy(() -> treatmentDao.removeTreatment(DS, Treatments.CONTENT)).hasStackTraceContaining("refused");

        assertThat(claimable(Treatments.CONTENT)).isZero();
        assertThat(count(ALL + "ITEM_TREATMENTS")).as("the second batch is still there").isEqualTo(50);
        assertThat(treatmentDao.getTreatment(DS, Treatments.CONTENT)).as("so it can be removed again").isPresent();

        FailingRow.remove(dbAccess);
        assertThat(treatmentDao.removeTreatment(DS, Treatments.CONTENT)).isTrue();
        assertThat(count(ALL + "ITEM_TREATMENTS")).isZero();
        assertThat(treatmentDao.getTreatment(DS, Treatments.CONTENT)).isEmpty();
        assertThat(treatmentDao.removeTreatment(DS, Treatments.CONTENT)).as("nothing left to remove").isFalse();
    }

    /** Vectors made from text that is gone would be found by a search, and nothing would ever replace them. */
    @Test
    void removingOneOfTwoSourcesNeverLeavesOutdatedResults() {
        addRows("content", Treatments.CONTENT, "DONE");
        addRows("ocr", Treatments.OCR, "DONE");
        addRows("emb", Treatments.EMBEDDINGS, "DONE");
        FailingRow.install(dbAccess, "DELETE", "ITEM_TREATMENTS", rowId("ocr", ITEMS));

        assertThatThrownBy(() -> treatmentDao.removeTreatment(DS, Treatments.OCR)).hasStackTraceContaining("refused");

        String outdated = """
                SELECT count(*) FROM ITEM_TREATMENTS e
                WHERE e.datasource_treatment_id = 'emb' AND e.status = 'DONE'
                  AND NOT EXISTS (SELECT 1 FROM ITEM_TREATMENTS o
                                  WHERE o.item_id = e.item_id AND o.datasource_treatment_id = 'ocr')""";
        assertThat(count(outdated)).isZero();
        assertThat(withStatus("emb", "UPDATED")).isEqualTo(DBAccess.BATCH_SIZE);
        assertThat(withStatus("emb", "DONE")).as("their OCR text is still there").isEqualTo(50);

        FailingRow.remove(dbAccess);
        assertThat(treatmentDao.removeTreatment(DS, Treatments.OCR)).isTrue();
        assertThat(withStatus("emb", "UPDATED")).isEqualTo(ITEMS);
        assertThat(withStatus("content", "DONE")).isEqualTo(ITEMS);
        assertThat(count("SELECT max(version) FROM ITEM_TREATMENTS WHERE datasource_treatment_id = 'emb'"))
                .as("each was queued once").isEqualTo(2);
    }

    @Test
    void aDependentTreatmentGoesCompletelyBeforeItsLastSource() {
        addRows("content", Treatments.CONTENT, "DONE");
        addRows("emb", Treatments.EMBEDDINGS, "DONE");
        FailingRow.install(dbAccess, "DELETE", "ITEM_TREATMENTS", rowId("content", 1));

        assertThatThrownBy(() -> treatmentDao.removeTreatment(DS, Treatments.CONTENT)).hasStackTraceContaining("refused");

        assertThat(treatmentDao.getTreatment(DS, Treatments.EMBEDDINGS)).isEmpty();
        assertThat(withStatus("content", "DONE")).as("Content without Embeddings, an ordinary setup").isEqualTo(ITEMS);
    }

    // ==================== Clearing and deleting a data source ====================

    @Test
    void clearingADataSourceCanBeFinishedAfterAnInterruption() {
        addRows("content", Treatments.CONTENT, "DONE");
        fixtures.insertFolder("f1", "docs", null);
        dbAccess.update("UPDATE DATA_SOURCES SET date_last_scanned = NOW()");
        FailingRow.install(dbAccess, "DELETE", "ITEMS", "i" + ITEMS_LAST);

        assertThatThrownBy(() -> dataSourceDao.clearDataSourceData(DS)).hasStackTraceContaining("refused");
        assertThat(count(ALL + "ITEMS")).isEqualTo(50);
        assertThat(count(ALL + "FOLDERS")).as("items without their folder would be orphans").isOne();

        FailingRow.remove(dbAccess);
        assertThat(dataSourceDao.clearDataSourceData(DS)).isEqualTo(50);
        assertThat(count(ALL + "ITEMS") + count(ALL + "FOLDERS") + count(ALL + "ITEM_TREATMENTS")).isZero();
        assertThat(count(ALL + "DATA_SOURCES WHERE date_last_scanned IS NULL")).isOne();
        assertThat(treatmentDao.getTreatment(DS, Treatments.CONTENT)).as("the setup stays").isPresent();
    }

    @Test
    void deletingADataSourceCanBeFinishedAfterAnInterruption() {
        addRows("content", Treatments.CONTENT, "DONE");
        fixtures.insertFolder("f1", "docs", null);
        FailingRow.install(dbAccess, "DELETE", "ITEMS", "i" + ITEMS_LAST);

        assertThatThrownBy(() -> dataSourceDao.deleteByNameAndType(DS_NAME, DataSourceType.LOCAL_FILESYSTEM))
                .hasStackTraceContaining("refused");
        assertThat(count(ALL + "ITEMS")).isEqualTo(50);
        assertThat(count(ALL + "DATA_SOURCES")).as("so it can be deleted again").isOne();

        FailingRow.remove(dbAccess);
        assertThat(dataSourceDao.deleteByNameAndType(DS_NAME, DataSourceType.LOCAL_FILESYSTEM)).isTrue();
        assertThat(count(ALL + "DATA_SOURCES") + count(ALL + "ITEMS") + count(ALL + "FOLDERS")
                + count(ALL + "ITEM_TREATMENTS")).isZero();
        assertThat(dataSourceDao.deleteByNameAndType(DS_NAME, DataSourceType.LOCAL_FILESYSTEM)).isFalse();
    }

    // ==================== Processing everything again ====================

    /** The opposite of the above: with a new model, some documents queued and others not would never be noticed. */
    @Test
    void runningAllAgainIsAllOrNothing() {
        addRows("content", Treatments.CONTENT, "DONE");
        FailingRow.install(dbAccess, "UPDATE", "ITEM_TREATMENTS", rowId("content", ITEMS));

        assertThatThrownBy(() -> treatmentDao.runAllAgain(Treatments.CONTENT)).hasStackTraceContaining("refused");
        assertThat(withStatus("content", "DONE")).isEqualTo(ITEMS);

        FailingRow.remove(dbAccess);
        assertThat(treatmentDao.runAllAgain(Treatments.CONTENT)).isEqualTo(ITEMS);
        assertThat(withStatus("content", "UPDATED")).isEqualTo(ITEMS);
    }

    @Test
    void documentsOfAnotherModelAreQueuedEvenAfterAnInterruption() {
        schema.createChunkEmbeddingsTable();
        addRows("content", Treatments.CONTENT, "DONE");
        addRows("emb", Treatments.EMBEDDINGS, "DONE");
        dbAccess.update("""
                INSERT INTO CHUNK_EMBEDDINGS (item_treatment_id, chunk_index, start_offset, end_offset,
                                              model_identity, embedding)
                SELECT id, 0, 0, 1, CASE WHEN id = ? THEN 'new' ELSE 'old' END, '[1,0]'
                FROM ITEM_TREATMENTS WHERE datasource_treatment_id = 'emb'""", rowId("emb", 1));
        FailingRow.install(dbAccess, "UPDATE", "ITEM_TREATMENTS", rowId("emb", ITEMS));

        assertThatThrownBy(() -> treatmentDao.runAgainForOtherModels("new")).hasStackTraceContaining("refused");
        FailingRow.remove(dbAccess);
        treatmentDao.runAgainForOtherModels("new");

        assertThat(withStatus("emb", "UPDATED")).isEqualTo(ITEMS - 1);
        assertThat(withStatus("emb", "DONE")).as("the one with the new model").isOne();
        assertThat(count("SELECT max(version) FROM ITEM_TREATMENTS")).as("each was queued once").isEqualTo(2);
    }

    // ==================== Startup ====================

    @Test
    void treatmentsThatDoNotApplyAreRemovedInBatches() {
        addRows("ocr", Treatments.OCR, "NEW");
        dbAccess.update("UPDATE ITEMS SET name = replace(name, '.pdf', '.txt') WHERE id > 'i0010'");

        schema.removeInapplicableItemTreatments();

        assertThat(withStatus("ocr", "NEW")).isEqualTo(10);
    }

    @Test
    void previewsWithoutAnItemAreRemovedAtStartup() {
        dbAccess.execute("ALTER TABLE ITEM_PREVIEWS DROP CONSTRAINT IF EXISTS fk_item_previews_item_id");
        try {
            dbAccess.update("INSERT INTO ITEM_PREVIEWS (item_id, status) VALUES ('i0001', 'NEW'), ('gone', 'NEW')");
        } finally {
            schema.createSchema();
        }

        assertThat(dbAccess.queryForList("SELECT item_id FROM ITEM_PREVIEWS", String.class)).containsExactly("i0001");
        assertThat(count("SELECT count(*) FROM pg_constraint WHERE conname = 'fk_item_previews_item_id'")).isOne();
    }

    /** NOT IN gives a "SubPlan", which stops Enterfind from starting once there are a few 100,000 items. */
    @Test
    void lookingForPreviewsWithoutAnItemIsAJoin() {
        List<String> plan = dbAccess.queryForList("EXPLAIN " + Schema.DELETE_ORPHANED_PREVIEWS, String.class);

        assertThat(String.join("\n", plan)).contains("Anti Join").doesNotContain("SubPlan");
    }

    // ==================== Helpers ====================

    private static final String ITEMS_LAST = "%04d".formatted(ITEMS);

    private static String rowId(String dataSourceTreatmentId, int item) {
        return dataSourceTreatmentId + "%04d".formatted(item);
    }

    /** A row for every item. */
    private void addRows(String dataSourceTreatmentId, Treatments treatment, String status) {
        fixtures.insertDatasourceTreatment(dataSourceTreatmentId, treatment.name());
        dbAccess.update("""
                INSERT INTO ITEM_TREATMENTS (id, datasource_treatment_id, item_id, status, version)
                SELECT ? || substr(id, 2), ?, id, ?, 1 FROM ITEMS""", dataSourceTreatmentId, dataSourceTreatmentId, status);
    }

    private long claimable(Treatments treatment) {
        return treatmentDao.getItemTreatmentsReadyForProcessing(ITEMS, 4, Set.of()).stream()
                .filter(row -> row.getTreatmentName() == treatment).count();
    }

    private int withStatus(String dataSourceTreatmentId, String status) {
        return count(ALL + "ITEM_TREATMENTS WHERE datasource_treatment_id = '%s' AND status = '%s'"
                .formatted(dataSourceTreatmentId, status));
    }

    private int count(String sql) {
        return fixtures.count(sql);
    }
}
