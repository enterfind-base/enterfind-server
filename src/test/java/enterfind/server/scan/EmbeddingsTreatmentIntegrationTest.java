package enterfind.server.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.dao.BreakablePgvector;
import enterfind.server.dao.DBAccess;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.StaleItemTreatmentException;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.dao.UserSettingsDao;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.DataSourceTreatment;
import enterfind.server.model.ItemTreatment;
import enterfind.server.model.ItemTreatmentResult;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.model.ItemTreatmentWithDetails;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.model.UserSettingName;
import enterfind.server.scan.treatment.BuiltInModelDownload;
import enterfind.server.scan.treatment.TextEmbeddingModel;
import enterfind.server.service.SemanticSearchStatusService;
import enterfind.server.service.SemanticSearchStatusService.Status;
import enterfind.server.util.Utilities;

/**
 * The EMBEDDINGS treatment from claim to stored vectors, against the test database's real pgvector. The
 * model is faked, and so are the ways in which pgvector and the model can go.
 *
 * <p>CONTENT and OCR rows are finished by hand through the ordinary save, so that each test decides what
 * they produced and when.
 */
@Import(EmbeddingsTreatmentIntegrationTest.Fakes.class)
class EmbeddingsTreatmentIntegrationTest extends BaseDatabaseTest {

    private static final int MAX_FAILURES = 4;

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        FakeModel fakeModel() {
            return new FakeModel();
        }

        @Bean
        @Primary
        FakeDownload fakeDownload() {
            return new FakeDownload();
        }

        @Bean
        @Primary
        BreakablePgvector breakablePgvector(DBAccess dbAccess) {
            return new BreakablePgvector(dbAccess);
        }
    }

    /** A token per word. Something a test wants to happen while a document is embedded goes in {@link #during}. */
    static class FakeModel implements TextEmbeddingModel {
        final List<String> embedded = Collections.synchronizedList(new ArrayList<>());
        volatile Runnable during = () -> { };

        @Override
        public String identity() {
            return "fake/1";
        }

        @Override
        public int dimensions() {
            return 2;
        }

        @Override
        public int countTokens(String text) {
            return text.split("\\s+").length;
        }

        @Override
        public List<float[]> embedChunks(List<String> chunks) {
            embedded.addAll(chunks);
            during.run();
            return chunks.stream().map(chunk -> new float[] {chunk.length(), 0.5f}).toList();
        }

        @Override
        public float[] embedQuery(String query) {
            throw new UnsupportedOperationException();
        }
    }

    static class FakeDownload extends BuiltInModelDownload {
        volatile State state = State.DOWNLOADED;

        @Override
        public DownloadStatus status() {
            return new DownloadStatus(state, state == State.UNSUPPORTED ? "a library is missing" : null);
        }

        @Override
        public void start() {
            // Nothing to fetch.
        }
    }

    @Autowired
    private TreatmentProcessor processor;
    @Autowired
    private TreatmentDao treatmentDao;
    @Autowired
    private DataSourceDao dataSourceDao;
    @Autowired
    private UserSettingsDao userSettingsDao;
    @Autowired
    private SemanticSearchStatusService statusService;
    @Autowired
    private FakeModel model;
    @Autowired
    private FakeDownload download;
    @Autowired
    private BreakablePgvector pgvector;

    private String dataSourceId;
    private String itemId;

    @BeforeEach
    void createItem() {
        assertThat(statusService.enable().status()).isEqualTo(Status.READY);
        LocalDateTime now = LocalDateTime.now();
        dataSourceId = ((LocalFileSystemDataSource) dataSourceDao.create(new LocalFileSystemDataSource(null,
                "embeddings", "0 0 * * *", now, null, DataSourceStatus.IDLE, "/no/such/folder", null))).id();
        itemId = Utilities.generateHexId();
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, date_scanned)
                VALUES (?, ?, 'invoice.pdf', 'docs', 10, NOW())
                """, itemId, dataSourceId);
    }

    /** Left enabled, the next test class would start up enabled, and download the real model. */
    @AfterEach
    void disableSemanticSearch() {
        dbAccess.update("DELETE FROM SYSTEM_SETTINGS");
    }

    // ==================== Adding and removing ====================

    @Test
    void addingItAloneAlsoAddsContentButNeverOcr() {
        enable(Treatments.EMBEDDINGS);

        assertThat(enabled()).contains(Treatments.EMBEDDINGS, Treatments.CONTENT).doesNotContain(Treatments.OCR);
    }

    @Test
    void withOcrThereContentIsNotAdded() {
        enable(Treatments.OCR);
        enable(Treatments.EMBEDDINGS);

        assertThat(enabled()).contains(Treatments.EMBEDDINGS, Treatments.OCR).doesNotContain(Treatments.CONTENT);
    }

    @Test
    void removingTheLastSourceRemovesIt() {
        enable(Treatments.OCR);
        enable(Treatments.CONTENT);
        enable(Treatments.EMBEDDINGS);

        treatmentDao.removeTreatment(dataSourceId, Treatments.OCR);
        assertThat(enabled()).contains(Treatments.EMBEDDINGS);

        treatmentDao.removeTreatment(dataSourceId, Treatments.CONTENT);
        assertThat(enabled()).doesNotContain(Treatments.EMBEDDINGS);
    }

    @Test
    void removingOneOfTwoSourcesEmbedsTheRemainingText() {
        String content = addRow(Treatments.CONTENT);
        String ocr = addRow(Treatments.OCR);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "typed text");
        finish(ocr, "ocr-content", "scanned text");
        process();

        treatmentDao.removeTreatment(dataSourceId, Treatments.OCR);
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.UPDATED);
        process();

        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(model.embedded).containsExactly("typed text\n\nscanned text", "typed text");
    }

    // ==================== When it runs ====================

    @Test
    void itWaitsUntilNeitherSourceHasWorkLeft() {
        String content = addRow(Treatments.CONTENT);
        String ocr = addRow(Treatments.OCR);
        addRow(Treatments.EMBEDDINGS);

        assertThat(claimable()).doesNotContain(Treatments.EMBEDDINGS);
        finish(content, "content", "typed text");
        assertThat(claimable()).as("OCR is still to come").doesNotContain(Treatments.EMBEDDINGS);
        setStatus(ocr, "INPROGRESS", 0);
        assertThat(claimable()).as("OCR is running").doesNotContain(Treatments.EMBEDDINGS);
        setStatus(ocr, "FAILED", MAX_FAILURES - 1);
        assertThat(claimable()).as("OCR will be tried again").doesNotContain(Treatments.EMBEDDINGS);

        setStatus(ocr, "FAILED", MAX_FAILURES);
        assertThat(claimable()).as("OCR has failed for good; the typed text is still worth using")
                .containsExactly(Treatments.EMBEDDINGS);
    }

    @Test
    void aSourceFailingForGoodDoesNotFailIt() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        setStatus(content, "INPROGRESS", MAX_FAILURES - 1);

        treatmentDao.saveItemTreatmentResult(content, version(content), ItemTreatmentStatus.FAILED, null, false);
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.NEW);
        process();

        assertThat(status(embeddings)).as("no text, so no vectors").isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(vectorCount(embeddings)).isZero();
    }

    @Test
    void newTextReplacesTheVectors() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", words(1, 900));
        process();
        assertThat(vectorCount(embeddings)).isGreaterThan(1);

        finish(content, "content", "short now");
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.UPDATED);
        process();

        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(vectorCount(embeddings)).isOne();
    }

    /** Without this the vectors of the old text would be marked DONE and stay. */
    @Test
    void textThatChangesWhileItIsEmbeddedIsEmbeddedAgain() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "old text");
        model.during = () -> {
            model.during = () -> { };
            finish(content, "content", "new text");
        };

        assertThat(processor.processTreatments()).isOne();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.UPDATED);
        assertThat(vectorCount(embeddings)).as("nothing of the old text is saved").isZero();
        assertThat(results(embeddings)).isEmpty();
        assertThat(failureCount(embeddings)).isZero();

        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(model.embedded).containsExactly("old text", "new text");
    }

    /** Without this the vectors of the removed text would be marked DONE and stay. */
    @Test
    void removingASourceWhileItsTextIsEmbeddedEmbedsTheRemainingText() {
        String content = addRow(Treatments.CONTENT);
        String ocr = addRow(Treatments.OCR);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "typed text");
        finish(ocr, "ocr-content", "scanned text");
        model.during = () -> {
            model.during = () -> { };
            treatmentDao.removeTreatment(dataSourceId, Treatments.OCR);
        };

        assertThat(processor.processTreatments()).isOne();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.UPDATED);
        assertThat(vectorCount(embeddings)).as("nothing of the removed text is saved").isZero();
        assertThat(failureCount(embeddings)).isZero();

        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(vectorCount(embeddings)).isOne();
        assertThat(model.embedded).containsExactly("typed text\n\nscanned text", "typed text");
    }

    @Test
    void anItemDeletedWhileItIsEmbeddedIsNotAnError() {
        String content = addRow(Treatments.CONTENT);
        addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "text");
        model.during = () -> dbAccess.update("DELETE FROM ITEMS WHERE id = ?", itemId);

        process();

        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isZero();
    }

    /** How an operator stops a long run: the document in hand is dropped and the queued ones never start. */
    @Test
    void removingItWhileADocumentIsEmbeddedStopsTheRest() {
        String firstItem = itemId;
        finish(addRow(Treatments.CONTENT), "content", "text");
        addRow(Treatments.EMBEDDINGS);
        addSecondDocument();
        model.during = () -> treatmentDao.removeTreatment(dataSourceId, Treatments.EMBEDDINGS);

        process();

        assertThat(model.embedded).as("only the document in hand was sent to the model").hasSize(1);
        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isZero();
        assertThat(enabled()).contains(Treatments.CONTENT).doesNotContain(Treatments.EMBEDDINGS);
        assertThat(treatmentDao.getExtractedText(firstItem)).as("the text stays").isEqualTo("text");
    }

    /** Applies to every treatment, so it is shown on one that has nothing to do with embeddings. */
    @Test
    void aSaveThatComesTooLateChangesNothing() {
        String content = addRow(Treatments.CONTENT);
        finish(content, "content", "current");
        int outdated = version(content) - 1;

        assertThatThrownBy(() -> treatmentDao.saveItemTreatmentResult(content, outdated, ItemTreatmentStatus.DONE,
                List.of(new TreatmentResult("content", "outdated")), true))
                .isInstanceOf(StaleItemTreatmentException.class);

        assertThat(results(content)).extracting(ItemTreatmentResult::getValue).containsExactly("current");
    }

    // ==================== What is stored ====================

    @Test
    void offsetsPointIntoTheExtractedText() {
        String content = addRow(Treatments.CONTENT);
        String ocr = addRow(Treatments.OCR);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", words(1, 500));
        finish(ocr, "ocr-content", words(501, 1000));
        process();

        String text = treatmentDao.getExtractedText(itemId);
        List<String> chunks = dbAccess.query("""
                SELECT start_offset, end_offset FROM chunk_embeddings
                WHERE item_treatment_id = ? AND model_identity = 'fake/1' ORDER BY chunk_index
                """, (rs, rowNum) -> text.substring(rs.getInt("start_offset"), rs.getInt("end_offset")), embeddings);
        assertThat(chunks).hasSizeGreaterThan(2).containsExactlyElementsOf(model.embedded);
        assertThat(count("SELECT count(*) FROM chunk_embeddings WHERE vector_dims(embedding) = 2"))
                .isEqualTo(chunks.size());
    }

    @Test
    void extractedTextIsJoinedInNumberOrderWithoutMetadata() {
        String content = addRow(Treatments.CONTENT);
        String ocr = addRow(Treatments.OCR);
        List<TreatmentResult> pieces = new ArrayList<>();
        for (int i = 11; i >= 0; i--) {
            pieces.add(new TreatmentResult("content-" + i, "<" + i + ">"));
        }
        pieces.add(new TreatmentResult("content-type", "application/pdf"));
        pieces.add(new TreatmentResult("icc_red_trc", "0.1 0.2"));
        finish(content, pieces);
        finish(ocr, "ocr-content", "scan");

        assertThat(treatmentDao.getExtractedText(itemId))
                .isEqualTo("<0><1><2><3><4><5><6><7><8><9><10><11>\n\nscan");
    }

    @Test
    void onlyADocumentCutShortIsMarkedTruncated() {
        userSettingsDao.setSetting(UserSettingName.EMBEDDING_MAX_CHUNKS_PER_DOCUMENT, "2");
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);

        finish(content, "content", words(1, 2000));
        process();
        assertThat(vectorCount(embeddings)).isEqualTo(2);
        assertThat(results(embeddings)).extracting(ItemTreatmentResult::getKey)
                .containsExactlyInAnyOrder("treatmenttype", "embeddings_truncated");

        finish(content, "content", "short");
        process();
        assertThat(results(embeddings)).extracting(ItemTreatmentResult::getKey).containsExactly("treatmenttype");
    }

    // ==================== Pausing ====================

    @Test
    void nothingIsClaimedUntilSemanticSearchIsReady() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "text");

        download.state = BuiltInModelDownload.State.DOWNLOADING;
        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.NEW);

        download.state = BuiltInModelDownload.State.DOWNLOADED;
        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
    }

    @Test
    void losingPgvectorWhileEmbeddingPausesWithoutCountingAFailure() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "text");
        model.during = () -> {
            pgvector.setBroken(true);
            throw BreakablePgvector.libraryMissing();
        };

        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.NEW);
        assertThat(failureCount(embeddings)).isZero();
        assertThat(statusService.currentStatus().status()).isEqualTo(Status.EXTENSION_NOT_INSTALLED);
        assertThat(model.embedded).as("tried once, then left alone").hasSize(1);

        model.during = () -> { };
        pgvector.setBroken(false);
        statusService.check();
        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
    }

    @Test
    void aModelThatTurnsOutNotToRunHerePausesInsteadOfFailingDocuments() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "text");
        model.during = () -> {
            download.state = BuiltInModelDownload.State.UNSUPPORTED;
            throw new IllegalStateException("Could not load the built-in embedding model");
        };

        process();

        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.NEW);
        assertThat(failureCount(embeddings)).isZero();
        assertThat(model.embedded).as("tried once, then left alone").hasSize(1);
    }

    /** What {@code DROP EXTENSION vector CASCADE} does to a save, without needing a superuser. */
    @Test
    void aSaveThatFailsBecausePgvectorIsGonePausesToo() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "text");
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = 'FAILED', failure_count = 1 WHERE id = ?", embeddings);
        model.during = () -> {
            pgvector.setBroken(true);
            dbAccess.execute("ALTER TABLE chunk_embeddings DROP COLUMN embedding");
        };

        process();
        assertThat(status(embeddings)).as("pending again").isEqualTo(ItemTreatmentStatus.UPDATED);
        assertThat(failureCount(embeddings)).as("as it was").isOne();
        assertThat(results(embeddings)).isEmpty();

        model.during = () -> { };
        pgvector.setBroken(false);
        statusService.check();
        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(vectorCount(embeddings)).isOne();
    }

    @Test
    void aFailureWhileEverythingWorksIsTheDocuments() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", "text");
        model.during = () -> {
            throw new IllegalStateException("bad document");
        };

        process();

        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.FAILED);
        assertThat(failureCount(embeddings)).as("tried up to the limit, then abandoned").isEqualTo(MAX_FAILURES);
    }

    // ==================== Concurrency and interrupts ====================

    @Test
    void nothingMoreIsClaimedWhileEverySlotIsTaken() throws Exception {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        String other = addSecondDocument();
        finish(content, "content", "text");
        CountDownLatch embedding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        model.during = () -> {
            embedding.countDown();
            await(release);
        };

        Thread worker = new Thread(processor::processTreatments);
        worker.start();
        try {
            assertThat(embedding.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(processor.processTreatments()).isZero();
        } finally {
            release.countDown();
            worker.join(10_000);
        }
        process();
        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(status(other)).isEqualTo(ItemTreatmentStatus.DONE);
    }

    @Test
    void anInterruptStopsALongDocument() {
        String content = addRow(Treatments.CONTENT);
        String embeddings = addRow(Treatments.EMBEDDINGS);
        finish(content, "content", words(1, 20_000));
        model.during = () -> Thread.currentThread().interrupt();

        try {
            processor.processTreatments();
        } finally {
            Thread.interrupted();
        }

        assertThat(status(embeddings)).isEqualTo(ItemTreatmentStatus.FAILED);
        assertThat(model.embedded).as("stopped after the first batch").hasSize(32);

        model.during = () -> { };
        process();
        assertThat(status(embeddings)).as("its slot is free again").isEqualTo(ItemTreatmentStatus.DONE);
    }

    // ==================== Helpers ====================

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String words(int from, int to) {
        StringBuilder text = new StringBuilder();
        for (int i = from; i <= to; i++) {
            text.append("word").append(i).append(i % 100 == 0 ? "\n\n" : " ");
        }
        return text.toString().strip();
    }

    private void enable(Treatments treatment) {
        treatmentDao.addTreatment(dataSourceId, treatment, null);
    }

    private List<Treatments> enabled() {
        return treatmentDao.getTreatmentsByDataSource(dataSourceId).stream()
                .map(DataSourceTreatment::getTreatment).toList();
    }

    /** A second item, whose text is extracted and which waits to be embedded. */
    private String addSecondDocument() {
        String firstItem = itemId;
        itemId = Utilities.generateHexId();
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, date_scanned)
                VALUES (?, ?, 'second.pdf', 'docs', 10, NOW())
                """, itemId, dataSourceId);
        finish(addRow(Treatments.CONTENT), "content", "text");
        String embeddings = addRow(Treatments.EMBEDDINGS);
        itemId = firstItem;
        return embeddings;
    }

    /** Enable the treatment if needed, and queue the item for it. */
    private String addRow(Treatments treatment) {
        if (!enabled().contains(treatment)) {
            enable(treatment);
        }
        String dataSourceTreatmentId = treatmentDao.getTreatment(dataSourceId, treatment).orElseThrow().getId();
        return treatmentDao.addItemTreatment(dataSourceTreatmentId, itemId, ItemTreatmentStatus.NEW).getId();
    }

    private void finish(String itemTreatmentId, String key, String value) {
        finish(itemTreatmentId, List.of(new TreatmentResult(key, value)));
    }

    private void finish(String itemTreatmentId, List<TreatmentResult> results) {
        treatmentDao.saveItemTreatmentResult(itemTreatmentId, version(itemTreatmentId), ItemTreatmentStatus.DONE,
                results, true);
    }

    private void process() {
        for (int i = 0; processor.processTreatments() > 0; i++) {
            assertThat(i).as("an item is being tried forever").isLessThan(20);
        }
    }

    private List<Treatments> claimable() {
        return treatmentDao.getItemTreatmentsReadyForProcessing(100, MAX_FAILURES, Set.of()).stream()
                .map(ItemTreatmentWithDetails::getTreatmentName)
                .filter(Treatments.EMBEDDINGS::equals)
                .toList();
    }

    private void setStatus(String itemTreatmentId, String status, int failures) {
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = ?, failure_count = ? WHERE id = ?",
                status, failures, itemTreatmentId);
    }

    private ItemTreatment row(String itemTreatmentId) {
        return treatmentDao.getItemTreatmentById(itemTreatmentId).orElseThrow();
    }

    private ItemTreatmentStatus status(String itemTreatmentId) {
        return row(itemTreatmentId).getStatus();
    }

    private int version(String itemTreatmentId) {
        return row(itemTreatmentId).getVersion();
    }

    private int failureCount(String itemTreatmentId) {
        return count("SELECT failure_count FROM ITEM_TREATMENTS WHERE id = ?", itemTreatmentId);
    }

    private List<ItemTreatmentResult> results(String itemTreatmentId) {
        return treatmentDao.getItemTreatmentResults(itemTreatmentId);
    }

    private int vectorCount(String itemTreatmentId) {
        return count("SELECT count(*) FROM chunk_embeddings WHERE item_treatment_id = ?", itemTreatmentId);
    }

    private int count(String sql, Object... args) {
        Integer count = dbAccess.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }
}
