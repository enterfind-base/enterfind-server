package enterfind.server.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.scan.treatment.ContentTreatmentHandler;
import enterfind.server.scan.treatment.EmbeddingsTreatmentHandler;
import enterfind.server.scan.treatment.FaceDetectionTreatmentHandler;
import enterfind.server.scan.treatment.FaceRecognitionTreatmentHandler;
import enterfind.server.scan.treatment.ObjectDetectionTreatmentHandler;
import enterfind.server.scan.treatment.OcrTreatmentHandler;
import enterfind.server.scan.treatment.TreatmentHandler;
import enterfind.server.util.Utilities;

/** More threads than a treatment allows at once: the others must do other work, not queue for it. */
class TreatmentConcurrencyTest extends BaseDatabaseTest {

    private static final int THREADS = 6;
    private static final int ITEMS = 8;

    @Autowired
    private TreatmentDao treatmentDao;
    @Autowired
    private DataSourceDao dataSourceDao;
    @Autowired
    private TreatmentProcessor processor;

    @MockitoSpyBean
    private ContentTreatmentHandler content;
    @MockitoSpyBean
    private OcrTreatmentHandler ocr;
    @MockitoSpyBean
    private ObjectDetectionTreatmentHandler objectDetection;
    @MockitoSpyBean
    private FaceDetectionTreatmentHandler faceDetection;
    @MockitoSpyBean
    private FaceRecognitionTreatmentHandler faceRecognition;
    @MockitoSpyBean
    private EmbeddingsTreatmentHandler embeddings;

    @ParameterizedTest
    @EnumSource(names = {"OCR", "OBJECT_DETECTION", "FACE_DETECTION", "FACE_RECOGNITION", "EMBEDDINGS"})
    void threadsBeyondTheLimitDoOtherWork(Treatments limited) throws Exception {
        TreatmentHandler handler = Map.of(
                Treatments.OCR, ocr,
                Treatments.OBJECT_DETECTION, objectDetection,
                Treatments.FACE_DETECTION, faceDetection,
                Treatments.FACE_RECOGNITION, faceRecognition,
                Treatments.EMBEDDINGS, embeddings).get(limited);
        int limit = handler.maxAtOnce();
        assertThat(limit).isBetween(1, THREADS - 1);

        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        doReturn(true).when(handler).canProcess(any());
        doReturn(Optional.empty()).when(handler).whyUnavailable();
        doAnswer(call -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            release.await(30, TimeUnit.SECONDS);
            running.decrementAndGet();
            return new TreatmentOutput(List.of(), List.of());
        }).when(handler).apply(any(), any(), any(), any());
        doReturn(new TreatmentOutput(List.of(), List.of())).when(content).apply(any(), any(), any(), any());

        String dataSourceId = createDataSource();
        // Claims go by item id, so these come first and would keep every thread busy.
        for (int i = 0; i < ITEMS; i++) {
            addItem(dataSourceId, "a" + i, limited);
            addItem(dataSourceId, "b" + i, Treatments.CONTENT);
        }

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            threads.add(Thread.ofPlatform().start(() -> {
                while (processor.processTreatments() > 0) {
                    // until nothing is left
                }
            }));
        }
        try {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(done(Treatments.CONTENT)).isEqualTo(ITEMS);
                assertThat(running).hasValue(limit);
            });
            assertThat(inProgress()).as("none is claimed only to wait").isEqualTo(limit);
        } finally {
            release.countDown();
            for (Thread thread : threads) {
                thread.join(20_000);
            }
        }
        assertThat(done(limited)).as("a finished item makes room for the next").isEqualTo(ITEMS);
        assertThat(most).hasValue(limit);
    }

    private String createDataSource() {
        LocalFileSystemDataSource created = (LocalFileSystemDataSource) dataSourceDao.create(
                new LocalFileSystemDataSource(null, "concurrency", null, null, null, DataSourceStatus.IDLE,
                        "/tmp", null));
        return created.id();
    }

    private void addItem(String dataSourceId, String idPrefix, Treatments treatment) {
        String itemId = idPrefix + Utilities.generateHexId().substring(2);
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, date_scanned)
                VALUES (?, ?, ?, '', 10, NOW())
                """, itemId, dataSourceId, idPrefix + ".jpg");
        if (treatmentDao.getTreatment(dataSourceId, treatment).isEmpty()) {
            treatmentDao.addTreatment(dataSourceId, treatment, null);
        }
        if (treatment == Treatments.FACE_RECOGNITION) {
            addRow(dataSourceId, itemId, Treatments.FACE_DETECTION, ItemTreatmentStatus.DONE);
        }
        addRow(dataSourceId, itemId, treatment, ItemTreatmentStatus.NEW);
    }

    private void addRow(String dataSourceId, String itemId, Treatments treatment, ItemTreatmentStatus status) {
        String id = treatmentDao.getTreatment(dataSourceId, treatment).orElseThrow().getId();
        if (!treatmentDao.itemTreatmentExists(id, itemId)) {
            treatmentDao.addItemTreatment(id, itemId, status);
        }
    }

    private int done(Treatments treatment) {
        return dbAccess.queryForObject("""
                SELECT count(*) FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON it.datasource_treatment_id = dt.id
                WHERE dt.treatment = ? AND it.status = 'DONE'
                """, Integer.class, treatment.name());
    }

    private int inProgress() {
        return dbAccess.queryForObject("SELECT count(*) FROM ITEM_TREATMENTS WHERE status = 'INPROGRESS'",
                Integer.class);
    }
}
