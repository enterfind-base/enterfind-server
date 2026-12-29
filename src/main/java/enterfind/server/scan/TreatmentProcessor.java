package enterfind.server.scan;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.StaleItemTreatmentException;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.dao.UserSettingsDao;
import enterfind.server.model.DataSourceInterface;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.model.ItemTreatmentWithDetails;
import enterfind.server.model.UserSettingName;
import enterfind.server.scan.treatment.FaceEmbeddingModelService;
import enterfind.server.util.NamedLockRegistry;

@Component
public class TreatmentProcessor {


    public TreatmentProcessor(TreatmentDao treatmentDao, DataSourceDao dataSourceDao,
            UserSettingsDao userSettingsDao, FaceEmbeddingModelService faceEmbeddingModelService,
            NamedLockRegistry namedLockRegistry, ItemTimeLimit itemTimeLimit) {
        this.treatmentDao = treatmentDao;
        this.dataSourceDao = dataSourceDao;
        this.userSettingsDao = userSettingsDao;
        this.faceEmbeddingModelService = faceEmbeddingModelService;
        this.namedLockRegistry = namedLockRegistry;
        this.itemTimeLimit = itemTimeLimit;
    }

    private final TreatmentDao treatmentDao;
    private final DataSourceDao dataSourceDao;
    private final UserSettingsDao userSettingsDao;
    private final FaceEmbeddingModelService faceEmbeddingModelService;
    private final NamedLockRegistry namedLockRegistry;
    private final ItemTimeLimit itemTimeLimit;

    /** Items that were claimed and are not finished yet, by treatment. */
    private final Map<Treatments, Integer> inProgress = new EnumMap<>(Treatments.class);

    private static final Logger logger = LoggerFactory.getLogger(TreatmentProcessor.class);

    /**
     * Claims one item and processes it. Locks in the database are held only while claiming and while
     * saving, not during the work itself, which can take minutes.
     *
     * <p>Callers repeat this until it returns 0.
     *
     * @return 1 if an item was dealt with, even if it failed. 0 if there is nothing to do now, or if the
     *         item was handed back because its treatment can't run at the moment: trying again at once
     *         would most likely hand it back again
     */
    public int processTreatments() {
        Optional<ItemTreatmentWithDetails> claimed = claim();
        if (claimed.isEmpty()) {
            return 0;
        }
        try {
            return process(claimed.get()) ? 1 : 0;
        } finally {
            finished(claimed.get().getTreatmentName());
        }
    }

    /**
     * One item at a time, so that a server restart counts as a failure only for items that were really
     * being processed.
     *
     * <p>Synchronized, because threads start together: without it, all of them would see the same free
     * place of a treatment, take an item each, and then wait for each other instead of doing other work.
     */
    private synchronized Optional<ItemTreatmentWithDetails> claim() {
        int maxFailureCount = maxFailureCount();

        // SQL can't see whether a model or pgvector is usable, or how much is being processed. Rows of
        // these treatments are never handed out, so they stay pending rather than fail.
        Set<Treatments> unavailable = Arrays.stream(Treatments.values())
                .filter(treatment -> inProgress.getOrDefault(treatment, 0) >= treatment.maxAtOnce()
                        || treatment.whyUnavailable().isPresent())
                .collect(Collectors.toSet());

        Optional<ItemTreatmentWithDetails> claimed =
                treatmentDao.claimItemsForProcessing(1, maxFailureCount, unavailable).stream().findFirst();
        claimed.ifPresent(item -> inProgress.merge(item.getTreatmentName(), 1, Integer::sum));
        return claimed;
    }

    /**
     * The data sources whose items are being processed, or are waiting and can be. A treatment that is only
     * at its limit counts as well: its items are next.
     */
    public Set<String> dataSourcesWithWork() {
        Set<Treatments> unavailable = Arrays.stream(Treatments.values())
                .filter(treatment -> treatment.whyUnavailable().isPresent())
                .collect(Collectors.toSet());
        return treatmentDao.findDataSourcesWithWork(maxFailureCount(), unavailable);
    }

    private int maxFailureCount() {
        return Integer.parseInt(userSettingsDao.getSetting(UserSettingName.TREATMENT_MAX_FAILURE_COUNT).orElse("4"));
    }

    private synchronized void finished(Treatments treatment) {
        inProgress.merge(treatment, -1, Integer::sum);
    }

    /** @return false if the item was handed back */
    private boolean process(ItemTreatmentWithDetails itemTreatment) {
        Treatments treatment = itemTreatment.getTreatmentName();
        Item item = itemTreatment.getItem();
        String dataSourceId = itemTreatment.getDataSourceId();

        DataSourceInterface dataSource = dataSourceDao.findById(dataSourceId).orElse(null);
        if (dataSource == null) {
            logger.error("Data source not found for ID: {}, marking treatment as FAILED", dataSourceId);
            saveFailure(itemTreatment);
            return true;
        }

        // Get data provider (cached in DataSourceType)
        DataProviderInterface dataProvider = itemTreatment.getDataSourceType().getDataProviderForTypeAndSource(dataSource);

        // Any locks a handler acquired in apply() and handed back on its output are held until
        // this item is fully persisted, then released in the finally below. Because the save is
        // an external @Transactional call, control returns here only after it has committed (or
        // rolled back), so the release happens post-commit — which is what a grouping lock needs
        // to keep its read-decide-persist span serialized. Acquisition is the handler's (a domain
        // decision); release is the processor's (it owns the apply→save lifecycle). Empty for
        // every treatment that returns no locks, so this is a no-op for them.
        TreatmentOutput output = null;
        try {
            // Re-check canProcessItem in case the item no longer meets requirements
            // (e.g. size limit added after the item_treatment row was already created)
            if (!treatment.canProcessItem(item)) {
                logger.info("Skipping treatment {} for item {} (canProcess returned false), marking DONE",
                    treatment, item.getFullPath());
                // An item that has stopped qualifying (e.g. it grew past the size limit) may
                // still carry geometry from when it did. The handler never runs on this path,
                // so the clear has to be requested here or those rows outlive their facecount.
                // Safe to ask for unconditionally: the clear is scoped to this item treatment,
                // which for any treatment but FACE_DETECTION owns no face rows to begin with.
                treatmentDao.saveItemTreatmentResult(itemTreatment.getItemTreatmentId(),
                    itemTreatment.getVersion(), ItemTreatmentStatus.DONE, null, false,
                    List.of(), List.of());
                return true;
            }

            // This is the slow part (OCR, etc.) - happens outside transaction. A handler that
            // acquires a lock releases it itself if it throws here, so output stays null.
            itemTimeLimit.start(treatment + " for " + item.getFullPath());
            try {
                output = treatment.applyTreatment(item, dataProvider, dataSource);
            } finally {
                itemTimeLimit.finish();
            }

            // Save results in a short transaction (via DAO to ensure @Transactional works)
            // A FAILED row can have results as well: those of its last success, before an update.
            boolean deleteExistingResults = (itemTreatment.getStatus() != ItemTreatmentStatus.NEW);
            treatmentDao.saveTreatmentOutput(itemTreatment.getItemTreatmentId(),
                itemTreatment.getVersion(), ItemTreatmentStatus.DONE, deleteExistingResults, output);

            // After a recognition item drains, carry human labels across a model change once the
            // whole drain completes. Cheap no-op when no label snapshot is pending.
            if (treatment == Treatments.FACE_RECOGNITION) {
                faceEmbeddingModelService.finalizeCarryoverIfDrained();
            }

        } catch (StaleItemTreatmentException e) {
            logger.info("Discarding the results of {} for item {}: it changed or was deleted meanwhile",
                treatment, item.getFullPath());

        } catch (UnsupportedOperationException e) {
            logger.warn("Unsupported operation for data source ID: {}", dataSourceId);
            saveFailure(itemTreatment);

        } catch (Throwable e) {
            if (treatment.isOutage(e)) {
                logger.warn("{} can't run at the moment; item {} stays pending", treatment, item.getFullPath(), e);
                treatmentDao.returnToPending(itemTreatment);
                return false;
            } else {
                logger.error("Error processing treatment for data source ID: {}", dataSourceId, e);
                saveFailure(itemTreatment);
            }

        } finally {
            if (output != null) {
                for (String lockKey : output.locks()) {
                    namedLockRegistry.unlock(lockKey);
                }
            }
        }
        return true;
    }

    /** Saves a failure in a short transaction of its own (via DAO to ensure @Transactional works). */
    private void saveFailure(ItemTreatmentWithDetails itemTreatment) {
        try {
            treatmentDao.saveItemTreatmentResult(itemTreatment.getItemTreatmentId(),
                itemTreatment.getVersion(), ItemTreatmentStatus.FAILED, null, false);
        } catch (StaleItemTreatmentException e) {
            logger.info("Not recording a failure of {} for item {}: it changed or was deleted meanwhile",
                itemTreatment.getTreatmentName(), itemTreatment.getItem().getFullPath());
        }
    }
}
