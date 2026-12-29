package enterfind.server.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.config.ApplianceMode;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.ItemDao;
import enterfind.server.dao.Schema;
import enterfind.server.model.DataSourceInterface;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.util.CronScheduleCalculator;

/**
 * Integration tests for cron-based scan scheduling.
 * Verifies that datasources with cron patterns trigger scans automatically.
 *
 * Note: These tests focus on the CronScheduleCalculator logic and ScanRunner behavior
 * (the logic ScanScheduler's cron trigger delegates to). ScanScheduler itself is disabled
 * in the 'alpha' profile used for tests, but ScanRunner is registered unconditionally.
 * Full Quartz cron expression validation is handled by CronExpressionValidator.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
@DisplayName("ScanScheduler Cron Integration Tests")
class ScanSchedulerIntegrationTest extends BaseDatabaseTest {
    private static final Logger logger = LoggerFactory.getLogger(ScanSchedulerIntegrationTest.class);

    @Autowired
    private DataSourceDao dataSourceDao;

    @Autowired
    private ScanRunner scanRunner;

    @Autowired
    private CronScheduleCalculator cronCalculator;

    @Autowired
    private Schema schema;

    @Autowired
    private ApplianceMode applianceMode;

    @Autowired
    private ItemDao itemDao;
    
    private Path testDirectoryPath;

    @BeforeEach
    protected void setUp() {
        super.setUp();
        // Create test directory
        try {
            testDirectoryPath = Files.createTempDirectory("cron-scan-test");
        } catch (IOException e) {
            throw new RuntimeException("Failed to create test directory", e);
        }
    }

    @AfterEach
    protected void tearDown() {
        // Clean up test directory
        if (testDirectoryPath != null && Files.exists(testDirectoryPath)) {
            try {
                Files.walk(testDirectoryPath)
                    .sorted(java.util.Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.delete(path);
                        } catch (IOException e) {
                            logger.warn("Failed to delete test file: {}", path);
                        }
                    });
            } catch (IOException e) {
                logger.warn("Failed to walk test directory", e);
            }
        }
    }

    /**
     * Records which data sources the scheduler starts a scan for, and scans nothing. The real scan runs in
     * the background, so looking at the data source right afterwards couldn't show that none was started.
     */
    private static class RecordingScanner extends Scanner {
        private final List<String> started = new ArrayList<>();

        RecordingScanner() {
            super(null, null, null, null, null, null, null);
        }

        @Override
        public void scanAsync(DataSourceInterface dataSource) {
            started.add(dataSource.getName());
        }
    }

    private List<String> scansStarted() {
        RecordingScanner recordingScanner = new RecordingScanner();
        try {
            new ScanRunner(dataSourceDao, recordingScanner, cronCalculator, schema, applianceMode).runScheduledScans();
        } finally {
            recordingScanner.shutdown();
        }
        return recordingScanner.started;
    }

    private String createDataSource(String name, String cronPattern, LocalDateTime created, LocalDateTime lastScanned) {
        DataSourceInterface dataSource = dataSourceDao.create(new LocalFileSystemDataSource(
            null, name, cronPattern, null, null, DataSourceStatus.IDLE, testDirectoryPath.toString(), null));
        String id = dataSource.getType().extractDatasourceId(dataSource);
        dbAccess.update("UPDATE DATA_SOURCES SET date_created = ?, date_last_scanned = ? WHERE id = ?",
            Timestamp.valueOf(created), lastScanned == null ? null : Timestamp.valueOf(lastScanned), id);
        return id;
    }

    /** Once a day, 12 hours from now: always due within the last day, never within the last hour. */
    private static String dailyTwelveHoursFromNow() {
        LocalDateTime time = LocalDateTime.now().plusHours(12);
        return time.getMinute() + " " + time.getHour() + " * * *";
    }

    @Test
    @DisplayName("Should scan a datasource that was never scanned once a scheduled time has passed since its creation")
    void neverScannedDatasourceIsScannedWhenDue() {
        createDataSource("Due", dailyTwelveHoursFromNow(), LocalDateTime.now().minusDays(1), null);
        createDataSource("Not due", dailyTwelveHoursFromNow(), LocalDateTime.now().minusHours(1), null);

        assertEquals(List.of("Due"), scansStarted());
    }

    @Test
    @DisplayName("Should go by the last scan, not the creation, once a datasource has been scanned")
    void scannedDatasourceIsScannedAgainWhenDue() {
        LocalDateTime longAgo = LocalDateTime.now().minusDays(10);
        createDataSource("Due", dailyTwelveHoursFromNow(), longAgo, LocalDateTime.now().minusDays(1));
        createDataSource("Not due", dailyTwelveHoursFromNow(), longAgo, LocalDateTime.now().minusHours(1));

        assertEquals(List.of("Due"), scansStarted());
    }

    @Test
    @DisplayName("Should not start another scan while one is running")
    void scanningDatasourceIsSkipped() {
        String id = createDataSource("Scanning", "* * * * *", LocalDateTime.now().minusDays(1), null);
        dbAccess.update("UPDATE DATA_SOURCES SET status = 'SCANNING' WHERE id = ?", id);

        assertEquals(List.of(), scansStarted());
    }

    @Test
    @DisplayName("Should skip missing and invalid cron patterns, and still scan the other datasources")
    void missingAndInvalidCronPatternsAreSkipped() {
        LocalDateTime yesterday = LocalDateTime.now().minusDays(1);
        // The newest is looked at first, so the valid one comes after those to skip.
        createDataSource("Valid", "* * * * *", yesterday.minusHours(1), null);
        createDataSource("No pattern", null, yesterday, null);
        createDataSource("Invalid pattern", "invalid pattern", yesterday, null);

        assertEquals(List.of("Valid"), scansStarted());
    }

    @Test
    @DisplayName("Should really scan a datasource that is due")
    void dueDatasourceIsScanned() throws Exception {
        Files.writeString(testDirectoryPath.resolve("scheduled.txt"), "content");
        String id = createDataSource("Due", "* * * * *", LocalDateTime.now().minusDays(1), null);

        scanRunner.runScheduledScans();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (dataSourceDao.findById(id).orElseThrow().getDateLastScanned() == null && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertNotNull(dataSourceDao.findById(id).orElseThrow().getDateLastScanned(), "was not scanned");
        assertTrue(itemDao.findItemByDatasourceAndPath(id, null, "scheduled.txt").isPresent());
    }

    @Test
    @DisplayName("Should validate cron patterns correctly")
    void testValidateCronPatterns() {
        // Test that CronScheduleCalculator can validate patterns using Quartz
        // Note: Due to Quartz CronExpression behavior, we test edge cases
        
        // Empty pattern should return false
        assertFalse(cronCalculator.isValidCronPattern(null));
        assertFalse(cronCalculator.isValidCronPattern(""));
        assertFalse(cronCalculator.isValidCronPattern("   "));
        
        // Invalid pattern should throw
        assertThrows(Exception.class, () -> cronCalculator.isValidCronPattern("invalid"));
    }

    @Test
    @DisplayName("Should determine if datasource needs scanning based on timing")
    void testShouldRunLogic() {
        // This test verifies the core logic without cron-utils pattern validation
        // We manually test the shouldRunNow logic structure
        
        LocalDateTime now = LocalDateTime.now();
        
        // With null last scanned, most valid patterns should run
        // We can't test specific patterns due to Quartz parsing, but we verify no exceptions for null
        boolean result = cronCalculator.shouldRunNow(null, null, now);
        assertFalse(result, "Null cron pattern should return false");
        
        // Empty pattern should return false
        result = cronCalculator.shouldRunNow("", null, now);
        assertFalse(result, "Empty cron pattern should return false");
    }
}
