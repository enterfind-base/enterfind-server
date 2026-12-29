package enterfind.server.scan;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import enterfind.server.config.ApplianceMode;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.Schema;
import enterfind.server.dao.UserSettingsDao;
import enterfind.server.model.UserSettingName;

@Configuration
@EnableScheduling
@Profile("!alpha")  // Enable scheduling for all profiles except 'alpha'
public class TreatmentProcessorScheduler {
    private static final Logger logger = LoggerFactory.getLogger(TreatmentProcessorScheduler.class);

    private final TreatmentProcessor treatmentProcessor;
    private final Schema schema;
    private final UserSettingsDao userSettingsDao;
    private final ApplianceMode applianceMode;
    private final ItemTimeLimit itemTimeLimit;
    private final DataSourceDao dataSourceDao;
    private final List<Thread> activeThreads = new ArrayList<>();

    @Autowired
    public TreatmentProcessorScheduler(TreatmentProcessor treatmentProcessor, Schema schema, UserSettingsDao userSettingsDao, ApplianceMode applianceMode, ItemTimeLimit itemTimeLimit, DataSourceDao dataSourceDao) {
        this.treatmentProcessor = treatmentProcessor;
        this.schema = schema;
        this.userSettingsDao = userSettingsDao;
        this.applianceMode = applianceMode;
        this.itemTimeLimit = itemTimeLimit;
        this.dataSourceDao = dataSourceDao;
    }

    /**
     * Clean up dead threads and return the count of threads still alive.
     */
    private synchronized int cleanupAndCountAliveThreads() {
        Iterator<Thread> iterator = activeThreads.iterator();
        while (iterator.hasNext()) {
            Thread thread = iterator.next();
            if (!thread.isAlive()) {
                logger.info("Removing finished thread: {}", thread.getName());
                iterator.remove();
            }
        }
        return activeThreads.size();
    }

    /**
     * Interrupts treatments that have spent too long on one item. A thread that doesn't respond is no
     * longer counted, so that a replacement can be started.
     */
    @Scheduled(fixedDelay = 30000)
    public synchronized void monitorAndKillStuckThreads() {
        activeThreads.removeAll(itemTimeLimit.interruptOverdue());
    }

    /**
     * Shows which data sources are being processed. On its own schedule, because processing is skipped in
     * appliance mode, and a status from before would then stay for good.
     */
    @Scheduled(fixedDelay = 10000)
    public void updateDataSourceStatuses() {
        dataSourceDao.updateProcessingStatuses(treatmentProcessor.dataSourcesWithWork());
    }

    // Runs every 10 seconds after previous run completes
    @Scheduled(fixedDelay = 10000)
    public synchronized void runProcessTreatmentsPeriodically() {
        if (applianceMode.isEnabled()) {
            logger.warn("Appliance mode: skipping scheduled treatment processing");
            return;
        }
        if (schema.isSchemaUpdateInProgress()) {
            logger.info("Skipping scheduled treatment processing: schema update in progress");
            return;
        }

        // Clean up finished threads and count how many are still alive
        int aliveThreads = cleanupAndCountAliveThreads();

        // Determine desired thread count
        int desiredThreads = desiredThreads();

        // Calculate how many new threads to start (less conservative approach)
        int threadsToStart = desiredThreads - aliveThreads;

        if (threadsToStart <= 0) {
            logger.info("All {} treatment processor threads are still running. No new threads to start.", aliveThreads);
            return;
        }

        logger.info("Starting {} new TreatmentProcessor thread(s). ({} already running, {} desired)",
                    threadsToStart, aliveThreads, desiredThreads);

        for (int i = 0; i < threadsToStart; i++) {
            final int threadNum = activeThreads.size() + i;
            Thread thread = new Thread(() -> {
                logger.info("Thread {} started.", threadNum);
                try {
                    int processed;
                    do {
                        processed = treatmentProcessor.processTreatments();
                        logger.info("Thread {} processed {} treatments in this iteration.", threadNum, processed);
                    } while (processed > 0 && mayContinue());
                } catch (Exception e) {
                    logger.error("Exception in TreatmentProcessor thread {}: ", threadNum, e);
                }
                logger.info("Thread {} finished.", threadNum);
            }, "TreatmentProcessorThread-" + threadNum);

            thread.setDaemon(true); // Don't prevent JVM shutdown if stuck
            thread.start();
            activeThreads.add(thread);
        }
    }

    /**
     * Whether the current thread may go on to another item. It works until nothing is left, which can take
     * days, so whatever should stop it has to be noticed between two items.
     */
    private synchronized boolean mayContinue() {
        if (schema.isSchemaUpdateInProgress()) {
            logger.info("{} stops: schema update in progress", Thread.currentThread().getName());
            return false;
        }
        // No longer in the list: it was given up as stuck, and another thread has taken its place.
        if (!activeThreads.contains(Thread.currentThread())) {
            return false;
        }
        if (activeThreads.size() > desiredThreads()) {
            logger.info("{} stops: more threads than the setting allows", Thread.currentThread().getName());
            activeThreads.remove(Thread.currentThread());
            return false;
        }
        return true;
    }

    private int desiredThreads() {
        return Math.max(1, Integer.parseInt(
            userSettingsDao.getSetting(UserSettingName.CONCURRENT_TREATMENT_PROCESSORS)
                .orElse("3")
        ));
    }
}
