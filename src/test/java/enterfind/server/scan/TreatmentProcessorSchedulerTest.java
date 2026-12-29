package enterfind.server.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.config.ApplianceMode;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.Schema;
import enterfind.server.dao.UserSettingsDao;
import enterfind.server.model.UserSettingName;

/** The scheduler isn't a bean in the alpha profile that tests run in, so it is built here by hand. */
class TreatmentProcessorSchedulerTest extends BaseDatabaseTest {

    @Autowired
    private Schema schema;
    @Autowired
    private UserSettingsDao userSettingsDao;
    @Autowired
    private ApplianceMode applianceMode;
    @Autowired
    private DataSourceDao dataSourceDao;

    @Test
    void aThreadThatIgnoresItsInterruptIsReplaced() {
        userSettingsDao.setSetting(UserSettingName.CONCURRENT_TREATMENT_PROCESSORS, "1");
        AtomicLong now = new AtomicLong();
        ItemTimeLimit limit = new ItemTimeLimit(now::get);
        AtomicInteger started = new AtomicInteger();
        AtomicBoolean interrupted = new AtomicBoolean();
        CountDownLatch release = new CountDownLatch(1);
        TreatmentProcessor stuck = new TreatmentProcessor(null, null, null, null, null, limit) {
            @Override
            public int processTreatments() {
                limit.start("item");
                started.incrementAndGet();
                while (release.getCount() > 0) {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        interrupted.set(true);
                    }
                }
                limit.finish();
                return 0;
            }
        };
        TreatmentProcessorScheduler scheduler =
                new TreatmentProcessorScheduler(stuck, schema, userSettingsDao, applianceMode, limit, dataSourceDao);
        try {
            scheduler.runProcessTreatmentsPeriodically();
            await().atMost(Duration.ofSeconds(10)).until(() -> started.get() == 1);

            now.addAndGet(ItemTimeLimit.LIMIT.plusSeconds(1).toNanos());
            scheduler.monitorAndKillStuckThreads();
            await().atMost(Duration.ofSeconds(10)).untilTrue(interrupted);
            scheduler.runProcessTreatmentsPeriodically();
            assertThat(started).as("it gets a chance to respond first").hasValue(1);

            scheduler.monitorAndKillStuckThreads();
            scheduler.runProcessTreatmentsPeriodically();
            await().atMost(Duration.ofSeconds(10)).until(() -> started.get() == 2);
        } finally {
            release.countDown();
        }
    }

    /** It used to stop after 100 items and wait for the next run, up to 10 seconds later. */
    @Test
    void aThreadGoesOnUntilNothingIsLeft() {
        userSettingsDao.setSetting(UserSettingName.CONCURRENT_TREATMENT_PROCESSORS, "1");
        AtomicInteger left = new AtomicInteger(250);
        TreatmentProcessorScheduler scheduler = scheduler(() -> left.getAndDecrement() > 0 ? 1 : 0);

        scheduler.runProcessTreatmentsPeriodically();

        await().atMost(Duration.ofSeconds(10)).until(() -> left.get() < 0);
    }

    @Test
    void loweringTheSettingStopsThreadsThatAreBusy() {
        userSettingsDao.setSetting(UserSettingName.CONCURRENT_TREATMENT_PROCESSORS, "3");
        Set<Thread> threads = ConcurrentHashMap.newKeySet();
        AtomicBoolean stop = new AtomicBoolean();
        TreatmentProcessorScheduler scheduler = scheduler(() -> {
            threads.add(Thread.currentThread());
            pause();
            return stop.get() ? 0 : 1;
        });
        try {
            scheduler.runProcessTreatmentsPeriodically();
            await().atMost(Duration.ofSeconds(10)).until(() -> threads.size() == 3);

            userSettingsDao.setSetting(UserSettingName.CONCURRENT_TREATMENT_PROCESSORS, "1");

            await().atMost(Duration.ofSeconds(10)).until(() -> alive(threads) == 1);
            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).until(() -> alive(threads) == 1);
        } finally {
            stop.set(true);
        }
    }

    /** Otherwise there would be one thread too many for as long as there is work. */
    @Test
    void aThreadThatWasGivenUpDoesNotGoOn() {
        userSettingsDao.setSetting(UserSettingName.CONCURRENT_TREATMENT_PROCESSORS, "1");
        AtomicLong now = new AtomicLong();
        ItemTimeLimit limit = new ItemTimeLimit(now::get);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Thread> stuck = new AtomicReference<>();
        TreatmentProcessorScheduler scheduler = scheduler(limit, () -> {
            stuck.set(Thread.currentThread());
            calls.incrementAndGet();
            limit.start("item");
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    // ignores it
                }
            }
            limit.finish();
            return 1;
        });
        try {
            scheduler.runProcessTreatmentsPeriodically();
            await().atMost(Duration.ofSeconds(10)).until(() -> calls.get() == 1);
            now.addAndGet(ItemTimeLimit.LIMIT.plusSeconds(1).toNanos());
            scheduler.monitorAndKillStuckThreads();
            scheduler.monitorAndKillStuckThreads();
        } finally {
            release.countDown();
        }

        await().atMost(Duration.ofSeconds(10)).until(() -> !stuck.get().isAlive());
        assertThat(calls).hasValue(1);
    }

    /** Processing is skipped in appliance mode, but a status from before must not stay. */
    @Test
    void theStatusIsUpdatedInApplianceModeToo() {
        dbAccess.update("""
                INSERT INTO DATA_SOURCES (id, name, type, config, status)
                VALUES ('STATUS1', 'status', 'LOCAL_FILESYSTEM', '{"localPath":"/test"}', 'PROCESSING')
                """);

        new TreatmentProcessorScheduler(mock(TreatmentProcessor.class), schema, userSettingsDao, new ApplianceMode(true),
                new ItemTimeLimit(), dataSourceDao).updateDataSourceStatuses();

        assertThat(dbAccess.queryForObject("SELECT status FROM DATA_SOURCES", String.class)).isEqualTo("IDLE");
    }

    private TreatmentProcessorScheduler scheduler(IntSupplier processTreatments) {
        return scheduler(new ItemTimeLimit(), processTreatments);
    }

    private TreatmentProcessorScheduler scheduler(ItemTimeLimit limit, IntSupplier processTreatments) {
        TreatmentProcessor processor = new TreatmentProcessor(null, null, null, null, null, limit) {
            @Override
            public int processTreatments() {
                return processTreatments.getAsInt();
            }
        };
        return new TreatmentProcessorScheduler(processor, schema, userSettingsDao, applianceMode, limit, dataSourceDao);
    }

    private static long alive(Set<Thread> threads) {
        return threads.stream().filter(Thread::isAlive).count();
    }

    private static void pause() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
