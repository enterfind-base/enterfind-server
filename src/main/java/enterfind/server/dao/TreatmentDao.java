package enterfind.server.dao;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import enterfind.server.exception.InvalidArgumentException;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.DataSourceTreatment;
import enterfind.server.model.DataSourceType;
import enterfind.server.model.FaceDetection;
import enterfind.server.model.FaceEmbedding;
import enterfind.server.model.FaceGroupMutation;
import enterfind.server.model.ItemTreatment;
import enterfind.server.model.ItemTreatmentResult;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.model.ItemTreatmentWithDetails;
import enterfind.server.model.UserSettingName;
import enterfind.server.scan.Item;
import enterfind.server.scan.TreatmentDependency;
import enterfind.server.scan.TreatmentDependency.WaitFor;
import enterfind.server.scan.TreatmentOutput;
import enterfind.server.scan.TreatmentResult;
import enterfind.server.scan.Treatments;
import enterfind.server.util.Utilities;

/**
 * DAO class for datasource treatment database operations using Spring JDBC
 */
@Repository
public class TreatmentDao {

    private static final Logger logger = LoggerFactory.getLogger(TreatmentDao.class);

    /**
     * Maximum size for metadata values (10 KB).
     * Values exceeding this limit must be in the whitelist or will be rejected.
     */
    private static final int MAX_METADATA_VALUE_SIZE = 10000;

    /** Appended to the claim query; see {@link TreatmentDependency}. */
    private static final String DEPENDENCY_CONDITIONS = dependencyConditions();

    /** How many of those conditions take the failure ceiling as a parameter. */
    private static final int PENDING_SOURCE_CONDITIONS = (int) Arrays.stream(Treatments.values())
            .flatMap(treatment -> treatment.getDependency().stream())
            .filter(dependency -> dependency.waitFor() == WaitFor.NOTHING_PENDING)
            .count();

    private final DBAccess dbAccess;
    private final ObjectMapper objectMapper;
    private final FaceDao faceDao;
    private final FaceGroupDao faceGroupDao;
    private final ChunkEmbeddingDao chunkEmbeddingDao;
    private final UserSettingsDao userSettingsDao;
    private final TransactionTemplate transaction;

    public TreatmentDao(DBAccess dbAccess, ObjectMapper objectMapper, FaceDao faceDao,
            FaceGroupDao faceGroupDao, ChunkEmbeddingDao chunkEmbeddingDao, UserSettingsDao userSettingsDao,
            PlatformTransactionManager transactionManager) {
        this.dbAccess = dbAccess;
        this.objectMapper = objectMapper;
        this.faceDao = faceDao;
        this.faceGroupDao = faceGroupDao;
        this.chunkEmbeddingDao = chunkEmbeddingDao;
        this.userSettingsDao = userSettingsDao;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * Determines if a field is classified as a large content field that should go to the content table.
     * Uses explicit whitelist approach: only known large fields go to content table.
     *
     * Whitelist includes:
     * - content (main extracted content)
     * - content-N (numbered content chunks: content-0, content-1, etc.)
     * - ocr-content* (all OCR chunks: ocr-content, ocr-content-0, etc.)
     * - icc_red_trc, icc_green_trc, icc_blue_trc (ICC color profile tone curves)
     *
     * NOT in whitelist (metadata fields):
     * - content-type (MIME type)
     * - content-encoding (character encoding)
     * - content-language (language code)
     * - content-type-hint (suggested MIME type)
     *
     * @param key the field name to classify
     * @return true if field should go to content table, false for metadata table
     */
    private boolean isKnownLargeField(String key) {
        if (key == null) {
            return false;
        }
        // Exact match for 'content' or numbered chunks like 'content-0', 'content-1', etc.
        // Must NOT match metadata fields: content-type, content-encoding, content-language, content-type-hint
        if (key.equals("content") || key.matches("^content-[0-9]+$")) {
            return true;
        }
        return key.startsWith("ocr-content") ||
               key.equals("icc_red_trc") ||
               key.equals("icc_green_trc") ||
               key.equals("icc_blue_trc");
    }

    /**
     * Add a treatment to a datasource
     */
    public DataSourceTreatment addTreatment(String dataSourceId, Treatments treatment, JsonNode config) {
        // Without any of its sources a dependent treatment would never have anything to work on, and its
        // rows would stay NEW with no error. Whether it can run at all (a model, pgvector) is checked by
        // the caller: only the operator can supply that, so it is a guard there, not an auto-enable here.
        treatment.getDependency().map(TreatmentDependency::sources).ifPresent(sources -> {
            if (sources.stream().noneMatch(source -> treatmentExists(dataSourceId, source))) {
                addTreatment(dataSourceId, sources.getFirst(), null);
            }
        });

        String id = Utilities.generateHexId();
        LocalDateTime dateCreated = LocalDateTime.now();

        String sql = """
                INSERT INTO DATASOURCE_TREATMENTS (id, datasource_id, treatment, config, date_created)
                VALUES (?, ?, ?, ?::jsonb, ?)
                """;

        try {
            String configJson = config != null ? objectMapper.writeValueAsString(config) : null;
            dbAccess.update(sql, id, dataSourceId, treatment.name(), configJson,
                    Timestamp.valueOf(dateCreated));

            return new DataSourceTreatment(id, dataSourceId, treatment, config, dateCreated, null);
        } catch (JacksonException e) {
            throw new SystemIssueException("Failed to serialize treatment config", e);
        }
    }

    /**
     * Remove a treatment from a datasource, with everything it produced. This is also how an operator stops a
     * long run: unfinished rows go first. Until the last of them is gone, more are claimed, and their results
     * discarded or deleted. Usually that is short, but rows waiting to be redone still have their old results.
     *
     * <p>Not atomic, and deliberately not {@code @Transactional}: that would make all batches one transaction,
     * and processing would go on until the end of it. The treatment itself goes last, so after an interruption
     * it is still listed and can be removed again; if it is kept instead, the next scan queues the items that
     * have lost their row.
     */
    public boolean removeTreatment(String dataSourceId, Treatments treatment) {
        if (treatment == Treatments.NAME_AND_PATH) {
            throw new InvalidArgumentException("NAME_AND_PATH treatment is required and cannot be removed");
        }

        // Mirror of the auto-enable: a dependent goes with its last source rather than being stranded.
        // The removal confirm text warns the operator that it goes too. It goes first, so that stopping
        // in between leaves a source without its dependent, which is an ordinary setup.
        List<Treatments> remainingDependents = new ArrayList<>();
        for (Treatments dependent : treatment.getDependents()) {
            boolean anotherSourceRemains = dependent.getDependency().orElseThrow().sources().stream()
                    .anyMatch(source -> source != treatment && treatmentExists(dataSourceId, source));
            if (anotherSourceRemains) {
                remainingDependents.add(dependent);
            } else {
                removeTreatment(dataSourceId, dependent);
            }
        }

        Optional<DataSourceTreatment> removed = getTreatment(dataSourceId, treatment);
        if (removed.isEmpty()) {
            return false;
        }
        String id = removed.get().getId();
        deleteItemTreatments(id, remainingDependents);
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            // Once more, for rows that a scan has added meanwhile.
            deleteItemTreatments(id, remainingDependents);
            return dbAccess.update("DELETE FROM DATASOURCE_TREATMENTS WHERE id = ?", id) > 0;
        }));
    }

    /**
     * Delete all rows of a treatment, and have {@code dependents} redo those items with what remains.
     *
     * <p>Both in one transaction for each batch. If the rows were gone but the dependents not told, their
     * results would stay, made from input that no longer exists, and nothing would show it.
     */
    private void deleteItemTreatments(String dataSourceTreatmentId, List<Treatments> dependents) {
        List<String> ids = dbAccess.queryForList("""
                SELECT id FROM ITEM_TREATMENTS
                WHERE datasource_treatment_id = ?
                ORDER BY status = 'DONE', id
                """, String.class, dataSourceTreatmentId);
        DBAccess.forEachBatch(ids, batch -> transaction.executeWithoutResult(tx -> {
            // The source's rows before the dependents', in the order in which a save locks them.
            List<String> itemIds = dbAccess.queryWithPreparedStatement(connection -> {
                var statement = connection.prepareStatement(
                        "DELETE FROM ITEM_TREATMENTS WHERE id = ANY(?) RETURNING item_id");
                statement.setArray(1, connection.createArrayOf("varchar", batch.toArray()));
                return statement;
            }, (rs, rowNum) -> rs.getString("item_id"));
            for (Treatments dependent : dependents) {
                runAgain(dependent, itemIds);
            }
        }));
    }

    /** Have these items go through {@code treatment} again. Rows still waiting to be processed stay as they are. */
    private void runAgain(Treatments treatment, List<String> itemIds) {
        dbAccess.updateInBatches(itemIds, """
                UPDATE ITEM_TREATMENTS it
                SET status = 'UPDATED', date_modified = ?, version = it.version + 1
                FROM DATASOURCE_TREATMENTS dt
                WHERE dt.id = it.datasource_treatment_id AND dt.treatment = ?
                  AND it.status IN ('DONE', 'INPROGRESS')
                  AND it.item_id = ANY(?)
                """, Timestamp.valueOf(LocalDateTime.now()), treatment.name());
    }

    /**
     * Get all treatments for a specific datasource
     */
    public List<DataSourceTreatment> getTreatmentsByDataSource(String dataSourceId) {
        String sql = """
                SELECT id, datasource_id, treatment, config, date_created, date_modified
                FROM DATASOURCE_TREATMENTS
                WHERE datasource_id = ?
                ORDER BY treatment
                """;

        return dbAccess.query(sql, new DataSourceTreatmentRowMapper(), dataSourceId);
    }

    /**
     * Get a specific treatment for a datasource
     */
    public Optional<DataSourceTreatment> getTreatment(String dataSourceId, Treatments treatment) {
        String sql = """
                SELECT id, datasource_id, treatment, config, date_created, date_modified
                FROM DATASOURCE_TREATMENTS
                WHERE datasource_id = ? AND treatment = ?
                """;

        try {
            DataSourceTreatment result = dbAccess.queryForObject(sql,
                    new DataSourceTreatmentRowMapper(), dataSourceId, treatment.name());
            return Optional.of(result);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * Update treatment configuration
     */
    public Optional<DataSourceTreatment> updateTreatmentConfig(String dataSourceId, Treatments treatment,
            JsonNode config) {
        LocalDateTime dateModified = LocalDateTime.now();

        String sql = """
                UPDATE DATASOURCE_TREATMENTS
                SET config = ?::jsonb, date_modified = ?
                WHERE datasource_id = ? AND treatment = ?
                """;

        try {
            String configJson = config != null ? objectMapper.writeValueAsString(config) : null;
            int rowsAffected = dbAccess.update(sql, configJson, Timestamp.valueOf(dateModified),
                    dataSourceId, treatment.name());

            if (rowsAffected > 0) {
                return getTreatment(dataSourceId, treatment);
            }
            return Optional.empty();
        } catch (JacksonException e) {
            throw new SystemIssueException("Failed to serialize treatment config", e);
        }
    }

    /**
     * Check if a treatment exists for a datasource
     */
    public boolean treatmentExists(String dataSourceId, Treatments treatment) {
        String sql = """
                SELECT COUNT(*) FROM DATASOURCE_TREATMENTS
                WHERE datasource_id = ? AND treatment = ?
                """;

        Integer count = dbAccess.queryForObject(sql, Integer.class, dataSourceId, treatment.name());
        return count != null && count > 0;
    }

    // Item Treatment methods

    /**
     * Add an item treatment
     */
    public ItemTreatment addItemTreatment(String datasourceTreatmentId, String itemId, ItemTreatmentStatus status) {
        String id = Utilities.generateHexId();
        LocalDateTime dateCreated = LocalDateTime.now();

        String sql = """
                INSERT INTO ITEM_TREATMENTS (id, datasource_treatment_id, item_id, status, date_created)
                VALUES (?, ?, ?, ?, ?)
                """;

        dbAccess.update(sql, id, datasourceTreatmentId, itemId, status.name(),
                Timestamp.valueOf(dateCreated));

        return new ItemTreatment(id, datasourceTreatmentId, itemId, status, dateCreated, null, 1);
    }

    /**
     * Get all item treatments for a specific datasource treatment
     */
    public List<ItemTreatment> getItemTreatmentsByDatasourceTreatment(String datasourceTreatmentId) {
        String sql = """
                SELECT id, datasource_treatment_id, item_id, status, date_created, date_modified, version
                FROM ITEM_TREATMENTS
                WHERE datasource_treatment_id = ?
                ORDER BY date_created
                """;

        return dbAccess.query(sql, new ItemTreatmentRowMapper(), datasourceTreatmentId);
    }

    /**
     * Get all item treatments for a specific item
     */
    public List<ItemTreatment> getItemTreatmentsByItem(String itemId) {
        String sql = """
                SELECT id, datasource_treatment_id, item_id, status, date_created, date_modified, version
                FROM ITEM_TREATMENTS
                WHERE item_id = ?
                ORDER BY date_created
                """;

        return dbAccess.query(sql, new ItemTreatmentRowMapper(), itemId);
    }

    /**
     * Get item treatments for multiple items in batches.
     * Uses chunking to handle large folders efficiently without memory spikes.
     *
     * @param itemIds list of item IDs to fetch treatments for
     * @return map of item_id to list of ItemTreatment
     */
    public Map<String, List<ItemTreatment>> getItemTreatmentsByItemBatch(List<String> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return new HashMap<>();
        }

        final int BATCH_SIZE = 500; // Conservative chunk size to avoid memory spikes
        Map<String, List<ItemTreatment>> allResults = new HashMap<>();

        // Process in chunks to avoid memory spikes and query performance issues
        for (int i = 0; i < itemIds.size(); i += BATCH_SIZE) {
            int end = Math.min(i + BATCH_SIZE, itemIds.size());
            List<String> batch = itemIds.subList(i, end);

            String sql = """
                SELECT id, datasource_treatment_id, item_id, status, date_created, date_modified, version
                FROM ITEM_TREATMENTS
                WHERE item_id = ANY(?)
                ORDER BY item_id, date_created
                """;

            // Use DBAccess's new method for custom PreparedStatementCreator
            List<ItemTreatment> batchResults = dbAccess.queryWithPreparedStatement(
                connection -> {
                    var ps = connection.prepareStatement(sql);
                    java.sql.Array sqlArray = connection.createArrayOf("varchar", batch.toArray(new String[0]));
                    ps.setArray(1, sqlArray);
                    return ps;
                },
                new ItemTreatmentRowMapper()
            );

            // Merge results into map
            for (ItemTreatment treatment : batchResults) {
                allResults.computeIfAbsent(treatment.getItemId(), k -> new ArrayList<>())
                         .add(treatment);
            }
        }

        return allResults;
    }

    /**
     * Get all item treatments with a specific status
     */
    public List<ItemTreatment> getItemTreatmentsByStatus(ItemTreatmentStatus status) {
        String sql = """
                SELECT id, datasource_treatment_id, item_id, status, date_created, date_modified, version
                FROM ITEM_TREATMENTS
                WHERE status = ?
                ORDER BY date_created
                """;

        return dbAccess.query(sql, new ItemTreatmentRowMapper(), status.name());
    }

    /**
     * Get item treatments ready for processing (status NEW, UPDATED, or FAILED)
     * with full item details and treatment names, sorted by item id.
     * Limited to specified number of records and excludes last item if limit is
     * reached to avoid incomplete processing.
     *
     * @param unavailable treatments that can't run now, whose rows stay pending
     */
    public List<ItemTreatmentWithDetails> getItemTreatmentsReadyForProcessing(int limit, int maxFailureCount,
            Set<Treatments> unavailable) {
        // Rows that can't be processed yet are left out here, so that they never reach LIMIT: the
        // processor claims one row at a time, ordered by item id, and would otherwise re-select and
        // re-skip the same row forever. FOR UPDATE OF it names only the outer alias, so the subqueries
        // over ITEM_TREATMENTS are legal beside it.
        //
        // The status list below is mirrored by the partial index idx_item_treatments_pending_item
        // (Schema.createItemTreatmentsTable), which is what keeps this claim off a full walk of
        // ITEM_TREATMENTS. Editing the list here without editing the index predicate silently
        // reverts the plan — no error, just a scan that worsens as the queue drains.
        String sql = """
                SELECT it.id as item_treatment_id, dt.treatment as treatment_name, ds.type as datasource_type,
                    it.status, it.version, i.id, i.datasource_id, i.name, i.path, i.time_created, i.time_modified,
                    i.size_bytes, i.content_hash, i.mime_type, i.date_scanned
                FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON it.datasource_treatment_id = dt.id
                JOIN ITEMS i ON it.item_id = i.id
                JOIN DATA_SOURCES ds ON i.datasource_id = ds.id
                WHERE it.status IN ('NEW', 'UPDATED', 'FAILED')
                  AND it.failure_count < ?
                  AND dt.treatment <> ALL (?)
                  %s
                ORDER BY i.id
                LIMIT ?
                FOR UPDATE OF it SKIP LOCKED
                """.formatted(DEPENDENCY_CONDITIONS);

        List<Object> args = new ArrayList<>();
        args.add(maxFailureCount);
        args.add(unavailable.stream().map(Treatments::name).toArray(String[]::new));
        args.addAll(Collections.nCopies(PENDING_SOURCE_CONDITIONS, maxFailureCount));
        args.add(limit);
        return dbAccess.query(sql, new ItemTreatmentWithDetailsRowMapper(), args.toArray());
    }

    /**
     * The data sources with an item that is being processed, or that is waiting and could be claimed now.
     * Items that will never be claimed as things are, such as those that failed too often, don't count.
     *
     * @param unavailable treatments that can't run now
     */
    public Set<String> findDataSourcesWithWork(int maxFailureCount, Set<Treatments> unavailable) {
        // The conditions for waiting items are those of the claim above.
        String sql = """
                SELECT ds.id
                FROM DATA_SOURCES ds
                WHERE ds.id IN (
                    SELECT dt.datasource_id
                    FROM ITEM_TREATMENTS it
                    JOIN DATASOURCE_TREATMENTS dt ON it.datasource_treatment_id = dt.id
                    WHERE it.status = 'INPROGRESS'
                ) OR EXISTS (
                    SELECT 1
                    FROM ITEM_TREATMENTS it
                    JOIN DATASOURCE_TREATMENTS dt ON it.datasource_treatment_id = dt.id
                    WHERE dt.datasource_id = ds.id
                      AND it.status IN ('NEW', 'UPDATED', 'FAILED')
                      AND it.failure_count < ?
                      AND dt.treatment <> ALL (?)
                      %s
                )
                """.formatted(DEPENDENCY_CONDITIONS);

        List<Object> args = new ArrayList<>();
        args.add(maxFailureCount);
        args.add(unavailable.stream().map(Treatments::name).toArray(String[]::new));
        args.addAll(Collections.nCopies(PENDING_SOURCE_CONDITIONS, maxFailureCount));
        return new HashSet<>(dbAccess.query(sql, (rs, rowNum) -> rs.getString("id"), args.toArray()));
    }

    /** One claim condition for each treatment that declares a {@link TreatmentDependency}. */
    private static String dependencyConditions() {
        return Arrays.stream(Treatments.values())
                .filter(treatment -> treatment.getDependency().isPresent())
                .map(treatment -> {
                    TreatmentDependency dependency = treatment.getDependency().orElseThrow();
                    String sources = dependency.sources().stream()
                            .map(source -> "'" + source.name() + "'")
                            .collect(Collectors.joining(", "));
                    return switch (dependency.waitFor()) {
                        case SUCCESS -> condition(treatment, "EXISTS", sources, "src.status = 'DONE'");
                        case NOTHING_PENDING -> condition(treatment, "NOT EXISTS", sources, """
                                (src.status = 'INPROGRESS'
                                 OR (src.status IN ('NEW', 'UPDATED', 'FAILED') AND src.failure_count < ?))""");
                    };
                })
                .collect(Collectors.joining("\n"));
    }

    private static String condition(Treatments dependent, String exists, String sources, String sourceStatus) {
        return """
                AND (dt.treatment <> '%s' OR %s (
                    SELECT 1 FROM ITEM_TREATMENTS src
                    JOIN DATASOURCE_TREATMENTS sdt ON src.datasource_treatment_id = sdt.id
                    WHERE src.item_id = it.item_id
                      AND sdt.datasource_id = dt.datasource_id
                      AND sdt.treatment IN (%s)
                      AND %s
                ))""".formatted(dependent.name(), exists, sources, sourceStatus);
    }

    /**
     * Get a specific item treatment
     */
    public Optional<ItemTreatment> getItemTreatment(String datasourceTreatmentId, String itemId) {
        String sql = """
                SELECT id, datasource_treatment_id, item_id, status, date_created, date_modified, version
                FROM ITEM_TREATMENTS
                WHERE datasource_treatment_id = ? AND item_id = ?
                """;

        try {
            ItemTreatment result = dbAccess.queryForObject(sql,
                    new ItemTreatmentRowMapper(), datasourceTreatmentId, itemId);
            return Optional.of(result);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * Get a specific item treatment by ID
     */
    public Optional<ItemTreatment> getItemTreatmentById(String itemTreatmentId) {
        String sql = """
                SELECT id, datasource_treatment_id, item_id, status, date_created, date_modified, version
                FROM ITEM_TREATMENTS
                WHERE id = ?
                """;

        try {
            ItemTreatment result = dbAccess.queryForObject(sql,
                    new ItemTreatmentRowMapper(), itemTreatmentId);
            return Optional.of(result);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * Update item treatment status
     */
    public Optional<ItemTreatment> updateItemTreatmentStatus(String itemTreatmentId, ItemTreatmentStatus status,
            int currentVersion) {
        LocalDateTime dateModified = LocalDateTime.now();
        String sql = status == ItemTreatmentStatus.FAILED ? """
                UPDATE ITEM_TREATMENTS
                SET status = ?, date_modified = ?, version = version + 1, failure_count = failure_count + 1
                WHERE id = ? AND version = ?
                """ : """
                UPDATE ITEM_TREATMENTS
                SET status = ?, date_modified = ?, version = version + 1
                WHERE id = ? AND version = ?
                """;
        int rowsAffected = dbAccess.update(sql, status.name(), Timestamp.valueOf(dateModified), itemTreatmentId,
                currentVersion);
        if (rowsAffected > 0) {
            return getItemTreatmentById(itemTreatmentId);
        }
        return Optional.empty();
    }

    /**
     * Have an item go through a treatment again because its file has changed. The failures are forgotten: they
     * were those of the old content, and a row that has reached the limit would never be claimed.
     *
     * @return false if the row was changed or deleted since {@code currentVersion}
     */
    public boolean runAgainForChangedFile(String itemTreatmentId, int currentVersion) {
        return dbAccess.update("""
                UPDATE ITEM_TREATMENTS
                SET status = 'UPDATED', date_modified = ?, version = version + 1, failure_count = 0
                WHERE id = ? AND version = ?
                """, Timestamp.valueOf(LocalDateTime.now()), itemTreatmentId, currentVersion) > 0;
    }

    /**
     * Delete an item treatment
     */
    public boolean deleteItemTreatment(String datasourceTreatmentId, String itemId) {
        String sql = """
                DELETE FROM ITEM_TREATMENTS
                WHERE datasource_treatment_id = ? AND item_id = ?
                """;

        int rowsAffected = dbAccess.update(sql, datasourceTreatmentId, itemId);
        return rowsAffected > 0;
    }

    /**
     * Check if an item treatment exists
     */
    public boolean itemTreatmentExists(String datasourceTreatmentId, String itemId) {
        String sql = """
                SELECT COUNT(*) FROM ITEM_TREATMENTS
                WHERE datasource_treatment_id = ? AND item_id = ?
                """;

        Integer count = dbAccess.queryForObject(sql, Integer.class, datasourceTreatmentId, itemId);
        return count != null && count > 0;
    }

    // Item Treatment Results methods

    /**
     * Bulk insert item treatment results into appropriate tables (metadata or content).
     * Uses explicit whitelist approach to route fields:
     * - Known large fields (content*, ocr-content*, icc_*_trc) → ITEM_TREATMENT_RESULTS_CONTENT
     * - All other fields → ITEM_TREATMENT_RESULTS (with 10KB size limit)
     * - Oversized metadata fields are rejected with error logging
     */
    public List<ItemTreatmentResult> bulkInsertItemTreatmentResults(String itemTreatmentId,
            List<TreatmentResult> treatmentResults) {
        if (treatmentResults == null || treatmentResults.isEmpty()) {
            return new ArrayList<>();
        }

        // Separate results by destination table
        List<TreatmentResult> metadataResults = new ArrayList<>();
        List<TreatmentResult> contentResults = new ArrayList<>();
        List<TreatmentResult> rejectedResults = new ArrayList<>();

        for (TreatmentResult result : treatmentResults) {
            if (isKnownLargeField(result.getKey())) {
                contentResults.add(result);
            } else {
                // Metadata field - check size limit
                int valueSize = result.getValue() != null ? result.getValue().length() : 0;
                if (valueSize > MAX_METADATA_VALUE_SIZE) {
                    rejectedResults.add(result);
                    String valueSample = result.getValue() != null
                            ? result.getValue().substring(0, Math.min(100, result.getValue().length()))
                            : "";
                    logger.error("Rejected oversized metadata field '{}': {} bytes (max {}). " +
                                "Sample: {}... Add to whitelist if this is expected large content.",
                                result.getKey(), valueSize, MAX_METADATA_VALUE_SIZE, valueSample);
                } else {
                    metadataResults.add(result);
                }
            }
        }

        // Log summary if any rejections
        if (!rejectedResults.isEmpty()) {
            List<String> rejectedKeys = rejectedResults.stream()
                    .map(TreatmentResult::getKey)
                    .toList();
            logger.warn("Rejected {} oversized metadata fields for item_treatment_id {}: {}",
                       rejectedResults.size(), itemTreatmentId, String.join(", ", rejectedKeys));
        }

        List<ItemTreatmentResult> insertedResults = new ArrayList<>();

        // Insert metadata results
        if (!metadataResults.isEmpty()) {
            insertedResults.addAll(insertMetadataResults(itemTreatmentId, metadataResults));
        }

        // Insert content results
        if (!contentResults.isEmpty()) {
            insertedResults.addAll(insertContentResults(itemTreatmentId, contentResults));
        }

        return insertedResults;
    }

    /**
     * Insert metadata results into ITEM_TREATMENT_RESULTS table
     */
    private List<ItemTreatmentResult> insertMetadataResults(String itemTreatmentId,
            List<TreatmentResult> metadataResults) {
        String sql = """
                INSERT INTO ITEM_TREATMENT_RESULTS (id, item_treatment_id, key, value, date_created)
                VALUES (?, ?, ?, ?, ?)
                """;

        LocalDateTime dateCreated = LocalDateTime.now();
        List<ItemTreatmentResult> insertedResults = new ArrayList<>();

        List<Object[]> batchArgs = new ArrayList<>();
        for (TreatmentResult result : metadataResults) {
            String id = Utilities.generateHexId();
            String normalizedKey = result.getKey().toLowerCase();
            batchArgs.add(new Object[] {
                    id,
                    itemTreatmentId,
                    normalizedKey,
                    result.getValue(),
                    Timestamp.valueOf(dateCreated)
            });

            insertedResults.add(new ItemTreatmentResult(id, itemTreatmentId,
                    normalizedKey, result.getValue(), dateCreated));
        }

        dbAccess.batchUpdate(sql, batchArgs);
        return insertedResults;
    }

    /**
     * Insert content results into ITEM_TREATMENT_RESULTS_CONTENT table
     */
    private List<ItemTreatmentResult> insertContentResults(String itemTreatmentId,
            List<TreatmentResult> contentResults) {
        String sql = """
                INSERT INTO ITEM_TREATMENT_RESULTS_CONTENT (id, item_treatment_id, key, value, date_created)
                VALUES (?, ?, ?, ?, ?)
                """;

        LocalDateTime dateCreated = LocalDateTime.now();
        List<ItemTreatmentResult> insertedResults = new ArrayList<>();

        List<Object[]> batchArgs = new ArrayList<>();
        for (TreatmentResult result : contentResults) {
            String id = Utilities.generateHexId();
            String normalizedKey = result.getKey().toLowerCase();
            batchArgs.add(new Object[] {
                    id,
                    itemTreatmentId,
                    normalizedKey,
                    result.getValue(),
                    Timestamp.valueOf(dateCreated)
            });

            insertedResults.add(new ItemTreatmentResult(id, itemTreatmentId,
                    normalizedKey, result.getValue(), dateCreated));
        }

        dbAccess.batchUpdate(sql, batchArgs);
        return insertedResults;
    }

    /**
     * Get all item treatment results for a specific item treatment from both metadata and content tables
     */
    public List<ItemTreatmentResult> getItemTreatmentResults(String itemTreatmentId) {
        List<ItemTreatmentResult> results = new ArrayList<>();

        // Get metadata results
        String metadataSql = """
                SELECT id, item_treatment_id, key, value, date_created
                FROM ITEM_TREATMENT_RESULTS
                WHERE item_treatment_id = ?
                """;
        results.addAll(dbAccess.query(metadataSql, new ItemTreatmentResultRowMapper(), itemTreatmentId));

        // Get content results
        String contentSql = """
                SELECT id, item_treatment_id, key, value, date_created
                FROM ITEM_TREATMENT_RESULTS_CONTENT
                WHERE item_treatment_id = ?
                """;
        results.addAll(dbAccess.query(contentSql, new ItemTreatmentResultRowMapper(), itemTreatmentId));

        // Sort combined results
        results.sort((a, b) -> {
            int dateCompare = a.getDateCreated().compareTo(b.getDateCreated());
            return dateCompare != 0 ? dateCompare : a.getKey().compareTo(b.getKey());
        });

        return results;
    }

    /** Item treatments still to finish, which leaves out those that failed for good. Takes maxFailureCount(). */
    private static final String IS_PENDING = """
            (it.status IN ('NEW', 'UPDATED', 'INPROGRESS')
                OR (it.status = 'FAILED' AND it.failure_count < ?))""";

    /** How many items any of these treatments still has work for. An item counts once. */
    public int countPendingItems(List<Treatments> treatments) {
        String sql = """
                SELECT count(DISTINCT it.item_id)
                FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON dt.id = it.datasource_treatment_id
                WHERE %s AND dt.treatment = ANY (?)
                """.formatted(IS_PENDING);
        return dbAccess.queryForObject(sql, Integer.class, maxFailureCount(),
                treatments.stream().map(Treatments::name).toArray(String[]::new));
    }

    /** How far a treatment has got. Items that failed for good are in neither number. */
    public record Progress(int done, int pending) {}

    /** In one data source. */
    public Progress getProgress(Treatments treatment, String dataSourceId) {
        String sql = """
                SELECT count(*) FILTER (WHERE it.status = 'DONE') AS done,
                       count(*) FILTER (WHERE %s) AS pending
                FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON dt.id = it.datasource_treatment_id
                WHERE dt.treatment = ? AND dt.datasource_id = ?
                """.formatted(IS_PENDING);
        return dbAccess.queryForObject(sql,
                (rs, rowNum) -> new Progress(rs.getInt("done"), rs.getInt("pending")),
                maxFailureCount(), treatment.name(), dataSourceId);
    }

    private int maxFailureCount() {
        try {
            return Integer.parseInt(
                    userSettingsDao.getSetting(UserSettingName.TREATMENT_MAX_FAILURE_COUNT).orElse("4"));
        } catch (NumberFormatException e) {
            return 4;
        }
    }

    /**
     * An item's whole text, as CONTENT and OCR extracted it: content first, then a blank line and the
     * OCR text. Empty if there is none.
     *
     * <p>Chunk offsets in CHUNK_EMBEDDINGS count characters of exactly this string, so changing how it is
     * put together means embedding everything again.
     */
    public String getExtractedText(String itemId) {
        return getExtractedText(itemId, Integer.MAX_VALUE);
    }

    /**
     * The start of {@link #getExtractedText(String)}, without reading a whole book for one chunk of it.
     * The first {@code end} characters are right; what comes after them, if anything, may not be.
     */
    public String getExtractedText(String itemId, int end) {
        // Long text is stored in numbered pieces that lose nothing, so within one source they are joined
        // as they are. The pattern leaves out the ICC curves, which share this table.
        // A piece that left() cuts still has at least `end` Java characters: PostgreSQL counts an emoji as
        // one character, Java as two.
        String sql = """
                SELECT c.key LIKE 'ocr-%' AS from_ocr, left(c.value, ?) AS value
                FROM ITEM_TREATMENT_RESULTS_CONTENT c
                JOIN ITEM_TREATMENTS it ON c.item_treatment_id = it.id
                WHERE it.item_id = ?
                  AND c.key ~ '^(ocr-)?content(-[0-9]+)?$'
                ORDER BY from_ocr, COALESCE(substring(c.key FROM '[0-9]+$')::int, 0)
                """;
        StringBuilder content = new StringBuilder();
        StringBuilder ocr = new StringBuilder();
        dbAccess.query(sql, (rs, rowNum) -> (rs.getBoolean("from_ocr") ? ocr : content).append(rs.getString("value")),
                end, itemId);
        if (!content.isEmpty() && !ocr.isEmpty()) {
            content.append("\n\n");
        }
        return content.append(ocr).toString();
    }

    /**
     * Delete all item treatment results for a specific item treatment from both metadata and content tables
     */
    public int deleteItemTreatmentResults(String itemTreatmentId) {
        int deleted = 0;

        // Delete from metadata table
        String metadataSql = """
                DELETE FROM ITEM_TREATMENT_RESULTS
                WHERE item_treatment_id = ?
                """;
        deleted += dbAccess.update(metadataSql, itemTreatmentId);

        // Delete from content table
        String contentSql = """
                DELETE FROM ITEM_TREATMENT_RESULTS_CONTENT
                WHERE item_treatment_id = ?
                """;
        deleted += dbAccess.update(contentSql, itemTreatmentId);

        return deleted;
    }

    /**
     * Claim a batch of items for processing in a short transaction.
     * Uses FOR UPDATE SKIP LOCKED to prevent contention between threads.
     * Marks all claimed items as INPROGRESS before committing.
     * @param batchSize maximum number of items to claim
     * @param unavailable treatments that can't run now, whose rows stay pending
     * @return list of claimed items with details
     */
    @Transactional
    public List<ItemTreatmentWithDetails> claimItemsForProcessing(int batchSize, int maxFailureCount,
            Set<Treatments> unavailable) {
        List<ItemTreatmentWithDetails> results =
                getItemTreatmentsReadyForProcessing(batchSize, maxFailureCount, unavailable);
        logger.info("Selected {} item treatments for processing", results.size());

        if (results.isEmpty()) {
            return results;
        }

        // Mark all claimed items as INPROGRESS in this short transaction
        for (ItemTreatmentWithDetails itemTreatment : results) {
            boolean locked = updateItemTreatmentStatus(
                    itemTreatment.getItemTreatmentId(), ItemTreatmentStatus.INPROGRESS,
                    itemTreatment.getVersion())
                    .isPresent();
            if (!locked) {
                // This should be rare with FOR UPDATE SKIP LOCKED, but handle it
                logger.warn("Optimistic lock failed for item treatment {}: another thread/process updated this item",
                        itemTreatment.getItemTreatmentId());
                // Mark this item as null so we can filter it out later
                results.set(results.indexOf(itemTreatment), null);
            } else {
                // Increment version since we updated the status
                itemTreatment.setVersion(itemTreatment.getVersion() + 1);
            }
        }

        // Remove any items that failed to lock
        results.removeIf(item -> item == null);

        logger.info("Successfully claimed {} item treatments", results.size());
        return results;
    }

    /**
     * Undo a claim: the row is pending again and its failure count is unchanged. Does nothing if the row
     * has been changed or deleted since it was claimed.
     */
    public void returnToPending(ItemTreatmentWithDetails claimed) {
        // Not back to FAILED, which would count a failure. UPDATED is retried just the same.
        ItemTreatmentStatus status = claimed.getStatus() == ItemTreatmentStatus.NEW
                ? ItemTreatmentStatus.NEW : ItemTreatmentStatus.UPDATED;
        updateItemTreatmentStatus(claimed.getItemTreatmentId(), status, claimed.getVersion());
    }

    /**
     * Save the results of processing a single item treatment in a short transaction.
     * @param itemTreatmentId the item treatment ID
     * @param version the current version for optimistic locking
     * @param status the status to update (DONE or FAILED)
     * @param treatmentResults the results to save (can be null)
     * @param deleteExistingResults whether to delete existing results first
     */
    // @Transactional in its own right, not merely by delegation: this is a self-invocation, so it
    // does not pass back through the Spring proxy and would otherwise run without a transaction.
    @Transactional
    public void saveItemTreatmentResult(String itemTreatmentId, int version,
            ItemTreatmentStatus status, List<TreatmentResult> treatmentResults, boolean deleteExistingResults) {
        saveItemTreatmentResult(itemTreatmentId, version, status, treatmentResults, deleteExistingResults,
                null, null);
    }

    /**
     * Save the results of processing a single item treatment in a short transaction, including any
     * face geometry the treatment produced.
     *
     * <p>The face rows are written here rather than by the handler so that they and
     * {@code facecount} become visible together: the count is what tells the item view how many
     * crops to request, and a reader that catches the two mid-update asks for a face whose row is
     * not there yet.
     *
     * @param faceDetections face geometry this run produced, or <b>null</b> to publish none and
     *        leave the stored rows alone. Null and empty differ, and the difference is the FAILED
     *        path: a failed run keeps the previous results, so it must keep the geometry that
     *        matches them, whereas an empty list from a run that completed means "no face here now"
     *        and clears what a previous run stored. Rows are scoped to this item treatment, so a
     *        treatment that produces no faces cannot disturb another's.
     */
    @Transactional
    public void saveItemTreatmentResult(String itemTreatmentId, int version,
            ItemTreatmentStatus status, List<TreatmentResult> treatmentResults, boolean deleteExistingResults,
            List<FaceDetection> faceDetections) {
        saveItemTreatmentResult(itemTreatmentId, version, status, treatmentResults, deleteExistingResults,
                faceDetections, null);
    }

    @Transactional
    public void saveItemTreatmentResult(String itemTreatmentId, int version,
            ItemTreatmentStatus status, List<TreatmentResult> treatmentResults, boolean deleteExistingResults,
            List<FaceDetection> faceDetections, List<FaceEmbedding> faceEmbeddings) {
        saveItemTreatmentResult(itemTreatmentId, version, status, treatmentResults, deleteExistingResults,
                faceDetections, faceEmbeddings, null);
    }

    /** Persist a handler's full output (results and all typed side data) in one transaction. */
    @Transactional
    public void saveTreatmentOutput(String itemTreatmentId, int version, ItemTreatmentStatus status,
            boolean deleteExistingResults, TreatmentOutput output) {
        saveItemTreatmentResult(itemTreatmentId, version, status, output.results(), deleteExistingResults,
                output.faceDetections(), output.faceEmbeddings(), output.groupMutations());
        if (output.chunkEmbeddings() != null) {
            chunkEmbeddingDao.replaceChunkEmbeddings(itemTreatmentId, output.chunkEmbeddings());
        }
    }

    /**
     * Save one item treatment's output in one transaction: results, face geometry (FACE_DETECTION),
     * face embeddings and the FACE_GROUPS upserts (FACE_RECOGNITION).
     *
     * <p>A dumb applier. The grouping decision — which group each face joined, the new centroids, the
     * {@code detectedface} labels — was made by the handler and handed here as {@code faceEmbeddings}
     * (already carrying group ids), {@code groupMutations} and {@code detectedface} entries already
     * in {@code treatmentResults}. There is no cosine, no threshold and no label logic here.
     *
     * <p>Any grouping lock the handler holds spans this commit and is released by the
     * {@code TreatmentProcessor} in the {@code finally} around the apply→save lifecycle — after this
     * external {@code @Transactional} call returns, i.e. after the commit. This method knows nothing
     * about locks.
     *
     * @param faceDetections face geometry, or <b>null</b> to leave stored rows alone (FAILED path)
     * @param faceEmbeddings embeddings with assigned group ids, or <b>null</b> to leave them alone
     * @param groupMutations FACE_GROUPS upserts to apply, or null/empty for none
     * @throws StaleItemTreatmentException if the row was changed or deleted since {@code version};
     *         nothing is saved then
     */
    @Transactional
    public void saveItemTreatmentResult(String itemTreatmentId, int version,
            ItemTreatmentStatus status, List<TreatmentResult> treatmentResults, boolean deleteExistingResults,
            List<FaceDetection> faceDetections, List<FaceEmbedding> faceEmbeddings,
            List<FaceGroupMutation> groupMutations) {

        // First, because it also locks the row: from here on nobody can change it before the commit.
        if (updateItemTreatmentStatus(itemTreatmentId, status, version).isEmpty()) {
            throw new StaleItemTreatmentException(itemTreatmentId, version);
        }

        if (deleteExistingResults) {
            deleteItemTreatmentResults(itemTreatmentId);
        }

        // Apply the group upserts the handler decided before writing the embeddings that reference
        // them (order is cosmetic — FACE_EMBEDDINGS.face_group_id is a soft reference, no FK).
        if (groupMutations != null) {
            for (FaceGroupMutation mutation : groupMutations) {
                faceGroupDao.upsertGroup(mutation);
            }
        }

        if (treatmentResults != null && !treatmentResults.isEmpty()) {
            bulkInsertItemTreatmentResults(itemTreatmentId, treatmentResults);
        }

        // The face rows live in FaceDao but are written from here, inside this transaction — Spring
        // propagation is per-thread, so a collaborating bean joins it rather than opening its own.
        // That is what keeps geometry, embeddings and the facecount/detectedface results that
        // address them atomic, exactly as the faceGroupDao call above is.
        if (faceDetections != null) {
            faceDao.replaceFaceDetections(itemTreatmentId, faceDetections);
        }

        if (faceEmbeddings != null) {
            faceDao.replaceFaceEmbeddings(itemTreatmentId, faceEmbeddings);
        }

        // In the same transaction, so that a dependent treatment never looks finished beside newer input.
        for (Treatments dependent : treatmentOf(itemTreatmentId).getDependents()) {
            if (status == ItemTreatmentStatus.DONE) {
                runAgainAfterSource(dependent, itemTreatmentId);
            } else if (status == ItemTreatmentStatus.FAILED
                    && dependent.getDependency().orElseThrow().waitFor() == WaitFor.SUCCESS) {
                failWithSource(dependent, itemTreatmentId);
            }
        }
    }

    private Treatments treatmentOf(String itemTreatmentId) {
        return Treatments.valueOf(dbAccess.queryForObject("""
                SELECT dt.treatment FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON it.datasource_treatment_id = dt.id
                WHERE it.id = ?
                """, String.class, itemTreatmentId));
    }

    /**
     * A source has new output for its item, so what {@code dependent} made of the old output is stale.
     *
     * <p>A row being processed is included. The version moves on, so its save is refused
     * ({@link StaleItemTreatmentException}) and it runs again.
     */
    private void runAgainAfterSource(Treatments dependent, String sourceItemTreatmentId) {
        // The dependent's datasource treatment is matched by EXISTS, not by another FROM join: Postgres
        // forbids referencing the UPDATE target (dep) from a join's ON in the FROM clause, but allows it
        // anywhere in WHERE.
        String sql = """
                UPDATE ITEM_TREATMENTS dep
                SET status = 'UPDATED', date_modified = ?, version = dep.version + 1
                FROM ITEM_TREATMENTS src
                WHERE src.id = ?
                  AND dep.item_id = src.item_id
                  AND dep.status IN ('DONE', 'INPROGRESS')
                  AND EXISTS (
                      SELECT 1 FROM DATASOURCE_TREATMENTS ddt
                      WHERE ddt.id = dep.datasource_treatment_id AND ddt.treatment = ?
                  )
                """;
        dbAccess.update(sql, Timestamp.valueOf(LocalDateTime.now()), sourceItemTreatmentId, dependent.name());
    }

    /** How many items have this treatment, whatever its status. */
    public int countItemTreatments(Treatments treatment) {
        return dbAccess.queryForObject("""
                SELECT count(*) FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON dt.id = it.datasource_treatment_id
                WHERE dt.treatment = ?
                """, Integer.class, treatment.name());
    }

    /**
     * Have every item go through a treatment again, those that had failed for good included. No status is
     * left out: a row claimed at this very moment looks pending to this statement until it waits for it.
     *
     * <p>In batches, but in one transaction: a caller that stores a setting with it needs both or neither.
     *
     * @return how many
     */
    @Transactional
    public int runAllAgain(Treatments treatment) {
        List<String> ids = dbAccess.queryForList("""
                SELECT it.id FROM ITEM_TREATMENTS it
                JOIN DATASOURCE_TREATMENTS dt ON dt.id = it.datasource_treatment_id
                WHERE dt.treatment = ?
                ORDER BY it.id
                """, String.class, treatment.name());
        return dbAccess.updateInBatches(ids, """
                UPDATE ITEM_TREATMENTS
                SET status = 'UPDATED', date_modified = ?, version = version + 1, failure_count = 0
                WHERE id = ANY(?)
                """, Timestamp.valueOf(LocalDateTime.now()));
    }

    /**
     * Have documents embedded again whose vectors are another model's, because a search can't find them.
     * Normal after an update of Enterfind that brings a new built-in model.
     *
     * <p>Batches are committed one by one: the next check finds what an interrupted run has left.
     *
     * @return how many
     */
    public int runAgainForOtherModels(String modelIdentity) {
        // All vectors of an item come from one model, so looking at the first is enough.
        String otherModel = """
                it.status = 'DONE'
                  AND EXISTS (
                      SELECT 1 FROM CHUNK_EMBEDDINGS ce
                      WHERE ce.item_treatment_id = it.id AND ce.chunk_index = 0 AND ce.model_identity <> ?
                  )
                """;
        List<String> ids = dbAccess.queryForList("SELECT it.id FROM ITEM_TREATMENTS it WHERE " + otherModel
                + "ORDER BY it.id", String.class, modelIdentity);
        // The condition again, because a document may have been embedded since.
        return dbAccess.updateInBatches(ids, """
                UPDATE ITEM_TREATMENTS it
                SET status = 'UPDATED', date_modified = ?, version = it.version + 1
                WHERE %s
                  AND it.id = ANY(?)
                """.formatted(otherModel), Timestamp.valueOf(LocalDateTime.now()), modelIdentity);
    }

    /**
     * When the source has reached the failure ceiling it will never be DONE, so {@code dependent} could
     * never be claimed. Fail it too, pinning its failure_count at the ceiling so it is not retried.
     */
    private void failWithSource(Treatments dependent, String sourceItemTreatmentId) {
        int maxFailureCount = maxFailureCount();
        // EXISTS rather than a FROM join, for the reason given in runAgainAfterSource.
        String sql = """
                UPDATE ITEM_TREATMENTS dep
                SET status = 'FAILED', date_modified = ?, version = dep.version + 1,
                    failure_count = GREATEST(dep.failure_count, ?)
                FROM ITEM_TREATMENTS src
                WHERE src.id = ?
                  AND src.failure_count >= ?
                  AND dep.item_id = src.item_id
                  AND dep.status <> 'FAILED'
                  AND EXISTS (
                      SELECT 1 FROM DATASOURCE_TREATMENTS ddt
                      WHERE ddt.id = dep.datasource_treatment_id AND ddt.treatment = ?
                  )
                """;
        dbAccess.update(sql, Timestamp.valueOf(LocalDateTime.now()), maxFailureCount,
                sourceItemTreatmentId, maxFailureCount, dependent.name());
    }

    /**
     * Row mapper for DataSourceTreatment
     */
    private class DataSourceTreatmentRowMapper implements RowMapper<DataSourceTreatment> {
        @Override
        public DataSourceTreatment mapRow(@NonNull ResultSet rs, int rowNum) throws SQLException {
            DataSourceTreatment treatment = new DataSourceTreatment();
            treatment.setId(rs.getString("id"));
            treatment.setDataSourceId(rs.getString("datasource_id"));
            treatment.setTreatment(Treatments.valueOf(rs.getString("treatment")));

            // Handle date_created
            Timestamp dateCreated = rs.getTimestamp("date_created");
            if (dateCreated != null) {
                treatment.setDateCreated(dateCreated.toLocalDateTime());
            }

            // Handle date_modified
            Timestamp dateModified = rs.getTimestamp("date_modified");
            if (dateModified != null) {
                treatment.setDateModified(dateModified.toLocalDateTime());
            }

            // Handle config JSON
            String configJson = rs.getString("config");
            if (configJson != null && !configJson.isEmpty()) {
                try {
                    JsonNode config = objectMapper.readTree(configJson);
                    treatment.setConfig(config);
                } catch (JacksonException e) {
                    throw new SQLException("Failed to parse treatment config JSON", e);
                }
            }

            return treatment;
        }
    }

    /**
     * Row mapper for ItemTreatment
     */
    private class ItemTreatmentRowMapper implements RowMapper<ItemTreatment> {
        @Override
        public ItemTreatment mapRow(@NonNull ResultSet rs, int rowNum) throws SQLException {
            ItemTreatment itemTreatment = new ItemTreatment();
            itemTreatment.setId(rs.getString("id"));
            itemTreatment.setDatasourceTreatmentId(rs.getString("datasource_treatment_id"));
            itemTreatment.setItemId(rs.getString("item_id"));
            itemTreatment.setStatus(ItemTreatmentStatus.valueOf(rs.getString("status")));

            // Handle date_created
            Timestamp dateCreated = rs.getTimestamp("date_created");
            if (dateCreated != null) {
                itemTreatment.setDateCreated(dateCreated.toLocalDateTime());
            }

            // Handle date_modified
            Timestamp dateModified = rs.getTimestamp("date_modified");
            if (dateModified != null) {
                itemTreatment.setDateModified(dateModified.toLocalDateTime());
            }

            itemTreatment.setVersion(rs.getInt("version"));

            return itemTreatment;
        }
    }

    /**
     * Row mapper for ItemTreatmentWithDetails
     */
    private class ItemTreatmentWithDetailsRowMapper implements RowMapper<ItemTreatmentWithDetails> {
        @Override
        public ItemTreatmentWithDetails mapRow(@NonNull ResultSet rs, int rowNum) throws SQLException {
            // Map the item first
            Item item = new Item();
            item.setId(rs.getString("id"));
            item.setDatasourceId(rs.getString("datasource_id"));
            item.setName(rs.getString("name"));
            item.setPath(rs.getString("path"));

            Timestamp timeCreated = rs.getTimestamp("time_created");
            if (timeCreated != null) {
                item.setTimeCreated(timeCreated.toLocalDateTime());
            }

            Timestamp timeModified = rs.getTimestamp("time_modified");
            if (timeModified != null) {
                item.setTimeModified(timeModified.toLocalDateTime());
            }

            item.setSizeBytes(rs.getLong("size_bytes"));
            if (rs.wasNull()) {
                item.setSizeBytes(null);
            }

            item.setContentHash(rs.getString("content_hash"));
            item.setMimeType(rs.getString("mime_type"));
            item.setDateScanned(rs.getTimestamp("date_scanned").toLocalDateTime());

            // Create the result object
            ItemTreatmentWithDetails result = new ItemTreatmentWithDetails();
            result.setItemTreatmentId(rs.getString("item_treatment_id"));
            result.setTreatmentName(Treatments.valueOf(rs.getString("treatment_name")));
            result.setDataSourceType(DataSourceType.valueOf(rs.getString("datasource_type")));
            result.setDataSourceId(rs.getString("datasource_id"));
            result.setStatus(ItemTreatmentStatus.valueOf(rs.getString("status")));
            result.setVersion(rs.getInt("version"));
            result.setItem(item);

            return result;
        }
    }

    /**
     * Row mapper for ItemTreatmentResult
     */
    private class ItemTreatmentResultRowMapper implements RowMapper<ItemTreatmentResult> {
        @Override
        public ItemTreatmentResult mapRow(@NonNull ResultSet rs, int rowNum) throws SQLException {
            ItemTreatmentResult result = new ItemTreatmentResult();
            result.setId(rs.getString("id"));
            result.setItemTreatmentId(rs.getString("item_treatment_id"));
            result.setKey(rs.getString("key"));
            result.setValue(rs.getString("value"));

            // Handle date_created
            Timestamp dateCreated = rs.getTimestamp("date_created");
            if (dateCreated != null) {
                result.setDateCreated(dateCreated.toLocalDateTime());
            }

            return result;
        }
    }

    /**
     * Reset all INPROGRESS item treatments to FAILED status.
     * Used on startup to recover from crashed/interrupted processing.
     * 
     * @return the number of treatments reset
     */
    public int resetInProgressToFailed() {
        String sql = """
                UPDATE ITEM_TREATMENTS
                SET status = 'FAILED', date_modified = ?, version = version + 1, failure_count = failure_count + 1
                WHERE status = 'INPROGRESS'
                """;

        return dbAccess.update(sql, Timestamp.valueOf(LocalDateTime.now()));
    }
}
