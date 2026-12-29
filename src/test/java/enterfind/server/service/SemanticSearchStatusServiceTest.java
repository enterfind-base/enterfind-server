package enterfind.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Percentage.withPercentage;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.dao.ChunkEmbeddingDao;
import enterfind.server.dao.DBAccess;
import enterfind.server.dao.Schema;
import enterfind.server.dao.SystemSettingsDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.VectorStorage;
import enterfind.server.scan.treatment.BuiltInModelDownload.State;
import enterfind.server.scan.treatment.TextEmbeddingModel;
import enterfind.server.service.SemanticSearchStatusService.Status;

/**
 * Every state pgvector can be in, and what each does to the status, the Enable choice and the vector
 * table.
 *
 * <p>The model download is faked, and tested in {@code BuiltInModelDownloadTest}.
 *
 * <p>pgvector itself is faked, because the test database has it switched on and the test user can't
 * change that. The error codes are the ones PostgreSQL 18 gave when a real pgvector was broken in each
 * of these ways. The settings and the table are real.
 */
class SemanticSearchStatusServiceTest extends BaseDatabaseTest {

    private static final String LIBRARY_MISSING = "58P01";
    private static final String TYPE_NOT_FOUND = "42704";
    private static final String NOT_ALLOWED = "42501";
    private static final String CONNECTION_LOST = "08006";

    @Autowired
    private SystemSettingsDao systemSettingsDao;
    @Autowired
    private Schema schema;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private AiProviderFactory aiProviderFactory;
    @Autowired
    private TextEmbeddingModel selectedModel;
    @Autowired
    private TreatmentDao treatmentDao;

    private FakePgvector pgvector;
    private FakeModelDownload model;
    private SemanticSearchStatusService service;

    @BeforeEach
    void createService() {
        pgvector = new FakePgvector(dbAccess);
        model = new FakeModelDownload();
        service = newService();
    }

    // ==================== At startup ====================

    @Test
    void withoutPgvectorItStartsAndSaysSo() {
        dropTable();
        pgvector.available = false;

        service.checkAtStartup();

        assertStatus(Status.EXTENSION_NOT_INSTALLED, "isn't installed");
        assertThat(tableExists()).isFalse();
    }

    @Test
    void anAvailableExtensionIsNotSwitchedOnByStartupOrACheck() {
        service.checkAtStartup();
        service.check();

        assertStatus(Status.NOT_ENABLED, null);
        assertThat(pgvector.createAttempts).isZero();
    }

    @Test
    void pgvectorWorkingIsNotTheEnableChoice() {
        pgvector.switchedOn = true;

        service.checkAtStartup();

        assertStatus(Status.NOT_ENABLED, null);
        assertThat(systemSettingsDao.getSetting(SemanticSearchStatusService.KEY_ENABLED)).isEmpty();
    }

    @Test
    void theTableIsCreatedWhereverPgvectorWorksEvenWhenNotEnabled() {
        dropTable();
        pgvector.switchedOn = true;

        service.checkAtStartup();

        assertThat(tableExists()).isTrue();
    }

    @Test
    void aMissingLibraryIsReportedAndTheVectorsAreKept() {
        storeOneVector();
        enableWithPgvectorWorking();
        pgvector.testQueryError = LIBRARY_MISSING;

        service.checkAtStartup();

        assertStatus(Status.EXTENSION_NOT_INSTALLED, "have not been deleted");
        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isOne();
    }

    @Test
    void pgvectorInAnUnreachableSchemaIsNotReportedAsMissingFiles() {
        pgvector.switchedOn = true;
        pgvector.testQueryError = TYPE_NOT_FOUND;

        service.checkAtStartup();

        assertStatus(Status.EXTENSION_NOT_INSTALLED, "search path");
    }

    @Test
    void aPgvectorWithoutHalfPrecisionIsReportedAsTooOld() {
        pgvector.switchedOn = true;
        pgvector.testQueryError = TYPE_NOT_FOUND;
        for (String old : List.of("0.6.2", "0.5")) {
            pgvector.version = old;

            service.checkAtStartup();

            assertStatus(Status.EXTENSION_NOT_INSTALLED, "needs pgvector 0.7 or newer, and this database uses " + old);
        }
    }

    @Test
    void aFailingCheckDoesNotStopStartup() {
        pgvector.switchedOn = true;
        pgvector.testQueryError = CONNECTION_LOST;

        assertThatCode(service::checkAtStartup).doesNotThrowAnyException();

        assertStatus(Status.EXTENSION_NOT_INSTALLED, "couldn't check");
    }

    // ==================== Enable ====================

    @Test
    void enableSwitchesTheExtensionOnAndRemembersTheChoice() {
        assertThat(service.enable().status()).isEqualTo(Status.READY);

        assertThat(pgvector.switchedOn).isTrue();
        assertThat(restarted().currentStatus().status()).isEqualTo(Status.READY);
    }

    @Test
    void withoutPermissionAnAdministratorIsNeededUntilTheySwitchItOn() {
        pgvector.createError = NOT_ALLOWED;

        service.enable();

        assertStatus(Status.ADMINISTRATOR_NEEDED, "CREATE EXTENSION");
        assertThat(restarted().currentStatus().status())
                .as("a restart must not look as if nobody clicked Enable")
                .isEqualTo(Status.ADMINISTRATOR_NEEDED);

        pgvector.switchedOn = true;
        assertThat(service.check().status()).isEqualTo(Status.READY);
    }

    @Test
    void enableWithoutPgvectorStoresNoChoice() {
        pgvector.available = false;
        assertThat(service.enable().status()).isEqualTo(Status.EXTENSION_NOT_INSTALLED);

        pgvector.available = true;
        pgvector.switchedOn = true;

        assertThat(service.check().status())
                .as("installing pgvector later must not start anything by itself")
                .isEqualTo(Status.NOT_ENABLED);
    }

    @Test
    void anIncompleteInstallationIsNotAPermissionProblem() {
        pgvector.createError = LIBRARY_MISSING;

        service.enable();

        assertStatus(Status.EXTENSION_NOT_INSTALLED, "incomplete");
        assertThat(systemSettingsDao.getSetting(SemanticSearchStatusService.KEY_ENABLED)).isEmpty();
    }

    // ==================== While running ====================

    @Test
    void aCheckNoticesPgvectorGoingAndComingBack() {
        enableWithPgvectorWorking();

        pgvector.testQueryError = LIBRARY_MISSING;
        assertThat(service.check().status()).isEqualTo(Status.EXTENSION_NOT_INSTALLED);

        pgvector.testQueryError = null;
        assertThat(service.check().status()).isEqualTo(Status.READY);
    }

    @Test
    void aDatabaseOutageKeepsTheLastKnownStatus() {
        enableWithPgvectorWorking();
        pgvector.testQueryError = CONNECTION_LOST;

        assertThatThrownBy(service::check).isInstanceOf(SystemIssueException.class);

        assertStatus(Status.READY, null);
    }

    @Test
    void aCheckWorksInsideATransactionThatHasAlreadyFailed() {
        enableWithPgvectorWorking();

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            assertThatThrownBy(() -> dbAccess.update("UPDATE no_such_table SET x = 1"));
            assertThat(service.check().status()).isEqualTo(Status.READY);
            tx.setRollbackOnly();
        });
    }

    // ==================== The model ====================

    @Test
    void nothingIsDownloadedBeforeSomeoneClicksEnable() {
        model.state = State.MISSING;
        pgvector.switchedOn = true;

        service.checkAtStartup();
        service.check();

        assertStatus(Status.NOT_ENABLED, null);
        assertThat(model.starts).isZero();
    }

    @Test
    void enableDownloadsTheModelAndTheStatusFollowsIt() {
        model.state = State.MISSING;

        service.enable();

        assertStatus(Status.DOWNLOADING_MODEL, null);
        model.state = State.DOWNLOADED;
        assertStatus(Status.READY, null);
    }

    @Test
    void aFailedDownloadSaysWhyAndEnableRetriesIt() {
        model.state = State.MISSING;
        service.enable();
        model.state = State.FAILED;

        assertStatus(Status.MODEL_DOWNLOAD_FAILED, "no network");

        assertThat(service.enable().status()).isEqualTo(Status.DOWNLOADING_MODEL);
    }

    @Test
    void aModelThatWentMissingIsReportedAndFetchedAgainAtTheNextStart() {
        enableWithPgvectorWorking();
        model.state = State.MISSING;

        assertStatus(Status.MODEL_DOWNLOAD_FAILED, "removed");

        assertThat(restarted().currentStatus().status()).isEqualTo(Status.DOWNLOADING_MODEL);
    }

    @Test
    void theDownloadWaitsForAnAdministratorToSwitchPgvectorOn() {
        model.state = State.MISSING;
        pgvector.createError = NOT_ALLOWED;
        service.enable();
        assertThat(model.starts).isZero();

        pgvector.switchedOn = true;

        assertThat(service.check().status()).isEqualTo(Status.DOWNLOADING_MODEL);
    }

    @Test
    void aComputerThatCannotRunTheModelSaysSo() {
        model.state = State.UNSUPPORTED;

        assertThat(service.enable())
                .isEqualTo(new SemanticSearchStatusService.SemanticSearchStatus(
                        Status.BUILT_IN_MODEL_UNSUPPORTED, "glibc is too old"));
        assertThat(service.whyUnavailable()).get().asString().contains("glibc is too old");
    }

    // ==================== The vector table ====================

    @Test
    void creatingTheTableAgainQueuesOnlyFinishedEmbeddings() {
        insertItemTreatment("EMB1", "EMBEDDINGS", "DONE");
        insertItemTreatment("EMB2", "EMBEDDINGS", "FAILED");
        insertItemTreatment("CON1", "CONTENT", "DONE");
        dropTable();
        pgvector.switchedOn = true;

        service.check();

        assertThat(statusAndVersion("EMB1")).isEqualTo("UPDATED 2");
        assertThat(statusAndVersion("EMB2")).isEqualTo("FAILED 1");
        assertThat(statusAndVersion("CON1")).isEqualTo("DONE 1");
    }

    @Test
    void anExistingTableIsLeftAlone() {
        storeOneVector();
        pgvector.switchedOn = true;

        service.check();

        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isOne();
        assertThat(statusAndVersion("EMB1")).isEqualTo("DONE 1");
    }

    /** A row split over two tables makes a search over everything many times slower. */
    @Test
    void aRowOfALargeModelStaysInOnePiece() {
        dropTable();
        schema.createChunkEmbeddingsTable();
        insertItemTreatment("EMB1", "EMBEDDINGS", "DONE");
        dbAccess.update("""
                INSERT INTO chunk_embeddings
                    (item_treatment_id, chunk_index, start_offset, end_offset, model_identity, embedding)
                SELECT 'EMB1', n, 0, 10, repeat('m', 128), array_agg(random() ORDER BY d)::real[]::halfvec
                FROM generate_series(1, 20) n, generate_series(1, 1024) d GROUP BY n
                """);

        assertThat(count("""
                SELECT pg_relation_size(reltoastrelid) FROM pg_class WHERE oid = 'chunk_embeddings'::regclass
                """)).isZero();
    }

    /** The estimates customers choose a model by, against what PostgreSQL really uses. */
    @ParameterizedTest
    @ValueSource(ints = {384, 768, 1024, 1536, 2560, 3072, 3900, 4096})
    void theStorageEstimateIsCloseToTheRealSize(int dimensions) {
        dropTable();
        assertThat(pgvector.describeStorage(dimensions).bytesForStoredChunks()).as("without a table").isNull();
        schema.createChunkEmbeddingsTable();
        insertItemTreatment("EMB1", "EMBEDDINGS", "DONE");
        dbAccess.update("""
                INSERT INTO chunk_embeddings
                    (item_treatment_id, chunk_index, start_offset, end_offset, model_identity, embedding)
                SELECT 'EMB1', n, 0, 10, 'ollama/snowflake-arctic-embed2:latest/chunker-1',
                    (SELECT array_agg(random())::real[]::halfvec FROM generate_series(1, ?) WHERE n > 0)
                FROM generate_series(1, 1000) n
                """, dimensions);

        VectorStorage storage = pgvector.describeStorage(dimensions);

        assertThat(storage.bytesForStoredChunks()).isCloseTo(
                (double) count("SELECT pg_total_relation_size('chunk_embeddings')"), withPercentage(12));
        boolean inRow = count("SELECT pg_relation_size(reltoastrelid) FROM pg_class "
                + "WHERE oid = 'chunk_embeddings'::regclass") == 0;
        assertThat(storage.fitsInRow()).isEqualTo(inRow);
    }

    /** What {@code DROP EXTENSION vector CASCADE} leaves behind. */
    @Test
    void aTableThatLostItsVectorColumnIsReplaced() {
        storeOneVector();
        dbAccess.execute("ALTER TABLE chunk_embeddings DROP COLUMN embedding");
        pgvector.switchedOn = true;

        service.check();

        assertThat(schema.createChunkEmbeddingsTable()).as("already created").isFalse();
        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isZero();
        assertThat(statusAndVersion("EMB1")).isEqualTo("UPDATED 2");
    }

    @Test
    void removingAnItemTreatmentRemovesItsVectors() {
        storeOneVector();

        dbAccess.update("DELETE FROM item_treatments WHERE id = 'EMB1'");

        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isZero();
    }

    // ==================== Helpers ====================

    private void assertStatus(Status status, String detailContains) {
        assertThat(service.currentStatus().status()).isEqualTo(status);
        if (detailContains == null) {
            assertThat(service.currentStatus().detail()).isNull();
        } else {
            assertThat(service.currentStatus().detail()).contains(detailContains);
        }
    }

    private void enableWithPgvectorWorking() {
        pgvector.switchedOn = true;
        assertThat(service.enable().status()).isEqualTo(Status.READY);
    }

    private SemanticSearchStatusService newService() {
        return new SemanticSearchStatusService(pgvector, systemSettingsDao, schema, model, transactionManager,
                aiProviderFactory, selectedModel, treatmentDao);
    }

    private SemanticSearchStatusService restarted() {
        SemanticSearchStatusService next = newService();
        next.checkAtStartup();
        return next;
    }

    private void dropTable() {
        dbAccess.execute("DROP TABLE IF EXISTS chunk_embeddings");
    }

    private boolean tableExists() {
        return count("SELECT count(*) FROM information_schema.tables WHERE table_name = 'chunk_embeddings'") == 1;
    }

    private void storeOneVector() {
        insertItemTreatment("EMB1", "EMBEDDINGS", "DONE");
        dbAccess.update("""
                INSERT INTO chunk_embeddings
                    (item_treatment_id, chunk_index, start_offset, end_offset, model_identity, embedding)
                VALUES ('EMB1', 0, 0, 10, 'test', '[1,0]')
                """);
    }

    private void insertItemTreatment(String id, String treatment, String status) {
        dbAccess.update("""
                INSERT INTO data_sources (id, name, cron_pattern, type, config)
                VALUES ('SEMDS', 'semantic', '0 0 * * *', 'LOCAL_FILESYSTEM', '{"localPath":"/test"}'::jsonb)
                ON CONFLICT DO NOTHING
                """);
        dbAccess.update("""
                INSERT INTO datasource_treatments (id, datasource_id, treatment) VALUES (?, 'SEMDS', ?)
                ON CONFLICT DO NOTHING
                """, "DT" + treatment, treatment);
        dbAccess.update("""
                INSERT INTO items (id, datasource_id, name, size_bytes, date_scanned) VALUES (?, 'SEMDS', ?, 0, NOW())
                """, id, id + ".txt");
        dbAccess.update("""
                INSERT INTO item_treatments (id, datasource_treatment_id, item_id, status, version)
                VALUES (?, ?, ?, ?, 1)
                """, id, "DT" + treatment, id, status);
    }

    private String statusAndVersion(String itemTreatmentId) {
        List<String> rows = dbAccess.query("SELECT status, version FROM item_treatments WHERE id = ?",
                (rs, rowNum) -> rs.getString("status") + " " + rs.getInt("version"), itemTreatmentId);
        return rows.getFirst();
    }

    private int count(String sql) {
        Integer count = dbAccess.queryForObject(sql, Integer.class);
        return count == null ? 0 : count;
    }

    /** pgvector's visible behaviour. An error is the SQLState the call fails with, or null to succeed. */
    private static class FakePgvector extends ChunkEmbeddingDao {
        boolean available = true;
        boolean switchedOn;
        String version = "1.0.0";
        String testQueryError;
        String createError;
        int createAttempts;

        FakePgvector(DBAccess dbAccess) {
            super(dbAccess);
        }

        @Override
        public Optional<String> findExtensionVersion() {
            return switchedOn ? Optional.of(version) : Optional.empty();
        }

        @Override
        public boolean isExtensionAvailable() {
            return available;
        }

        @Override
        public void runTestQuery() {
            failWith(testQueryError);
        }

        @Override
        public void createExtension() {
            createAttempts++;
            failWith(createError);
            switchedOn = true;
        }

        private static void failWith(String sqlState) {
            if (sqlState != null) {
                throw new UncategorizedSQLException("test", null, new SQLException("simulated", sqlState));
            }
        }
    }
}
