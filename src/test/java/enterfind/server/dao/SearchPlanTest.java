package enterfind.server.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.dao.SearchDAO.SqlWithParams;
import enterfind.server.model.input.SearchConditionInput;
import enterfind.server.scan.Item;

/**
 * How PostgreSQL runs searches over many items. The results are the same whichever plan it picks, so only
 * these tests notice when a change brings back one that takes seconds on a large collection.
 */
class SearchPlanTest extends BaseDatabaseTest {

    private static final int ITEMS = 3000;
    private static final int OLDEST = 100;

    @Autowired
    private Schema schema;

    @Autowired
    private SearchDAO searchDao;

    @Autowired
    private ChunkEmbeddingDao chunkEmbeddingDao;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** Every item has the word "harbour" in its text; the oldest 100 have another source than the rest. */
    @BeforeEach
    void createItems() {
        DaoTestFixtures fixtures = new DaoTestFixtures(dbAccess, "PLANTEST01");
        fixtures.insertDataSource("Plan test");
        fixtures.insertDatasourceTreatment("plan-dt", "CONTENT");
        dbAccess.update("""
            INSERT INTO ITEMS (id, datasource_id, name, size_bytes, date_scanned, time_modified)
            SELECT 'i' || n, 'PLANTEST01', 'file' || n, 0, NOW(), TIMESTAMP '2020-01-01' + n * INTERVAL '1 hour'
            FROM generate_series(1, ?) n""", ITEMS);
        dbAccess.update("""
            INSERT INTO ITEM_TREATMENTS (id, datasource_treatment_id, item_id, status, version)
            SELECT 't' || n, 'plan-dt', 'i' || n, 'DONE', 1 FROM generate_series(1, ?) n""", ITEMS);
        dbAccess.update("""
            INSERT INTO ITEM_TREATMENT_RESULTS (id, item_treatment_id, key, value)
            SELECT 'r' || k || n, 't' || n, CASE k WHEN 0 THEN 'datasourcename' ELSE 'attribute' || k END,
                   CASE WHEN k > 0 THEN 'value' || n WHEN n <= ? THEN 'old source' ELSE 'new source' END
            FROM generate_series(1, ?) n, generate_series(0, 9) k""", OLDEST, ITEMS);
        dbAccess.update("""
            INSERT INTO ITEM_TREATMENT_RESULTS_CONTENT (id, item_treatment_id, key, value)
            SELECT 'c' || n, 't' || n, 'content',
                   'harbour ' || (SELECT string_agg(md5(n || '-' || w), ' ') FROM generate_series(1, 20) w)
            FROM generate_series(1, ?) n""", ITEMS);
        // VACUUM because new entries of the text index first go to a list that makes using it look expensive.
        for (String table : List.of("ITEMS", "ITEM_TREATMENTS", "ITEM_TREATMENT_RESULTS",
                "ITEM_TREATMENT_RESULTS_CONTENT")) {
            dbAccess.executeAdmin("VACUUM ANALYZE " + table);
        }
    }

    private String plan(SqlWithParams query) {
        return String.join("\n", dbAccess.queryForList("EXPLAIN " + query.getSql(), String.class,
                query.getParametersArray()));
    }

    private static SearchConditionInput source(String value) {
        return condition("datasourcename", SearchOperation.EQUAL, value);
    }

    private static SearchConditionInput condition(String name, SearchOperation operation, String value) {
        SearchConditionInput condition = new SearchConditionInput();
        condition.setName(name);
        condition.setOperation(operation);
        condition.setValue(value);
        return condition;
    }

    private int expectedRows(String key, String value) {
        String plan = plan(new SqlWithParams("SELECT 1 FROM ITEM_TREATMENT_RESULTS WHERE key = ? AND value = ?",
                List.of(key, value)));
        Matcher rows = Pattern.compile("rows=(\\d+)").matcher(plan);
        assertTrue(rows.find(), plan);
        return Integer.parseInt(rows.group(1));
    }

    @Test
    void upgradeTeachesPostgresHowManyItemsHaveAValue() {
        dbAccess.executeAdmin("DROP STATISTICS " + Schema.ITEM_ATTRIBUTE_STATISTICS);
        int without = expectedRows("datasourcename", "new source");
        assertTrue(without < ITEMS / 3, "the statistics are needed: expected " + without);

        schema.createSchema();

        int with = expectedRows("datasourcename", "new source");
        assertEquals(ITEMS - OLDEST, with, ITEMS * 0.15, "rows expected with the statistics");
    }

    @Test
    void startAfterARestoreFillsTheStatistics() {
        // A dump has the definition only.
        dbAccess.executeAdmin("DROP STATISTICS " + Schema.ITEM_ATTRIBUTE_STATISTICS);
        dbAccess.executeAdmin("CREATE STATISTICS " + Schema.ITEM_ATTRIBUTE_STATISTICS
                + " (mcv, dependencies) ON key, value FROM ITEM_TREATMENT_RESULTS");
        assertTrue(expectedRows("datasourcename", "new source") < ITEMS / 3);

        schema.createSchema();

        assertEquals(ITEMS - OLDEST, expectedRows("datasourcename", "new source"), ITEMS * 0.15);
    }

    @Test
    void filteredListFindsTheMatchesFirst() {
        List<SearchConditionInput> conditions = List.of(source("old source"));
        String plan = plan(searchDao.buildSearchSqlWithoutFTS(conditions, null, null, 0, 20, null));
        assertTrue(plan.contains("CTE matched_items"), plan);

        assertEquals(List.of("file100", "file99", "file98"),
                searchDao.search(conditions, null, null, null, 0, 3).stream().map(Item::getName).toList());
        assertEquals(List.of("file2", "file1"),
                searchDao.search(conditions, null, null, null, 98, 20).stream().map(Item::getName).toList());
        assertEquals(List.of("file42"),
                searchDao.search(conditions, "file42", null, null, 0, 20).stream().map(Item::getName).toList());
    }

    private void assertUsesTextIndex(List<SearchConditionInput> conditions, String searchString) {
        String plan = plan(searchDao.matchingItems(conditions, null, null, searchString));
        assertTrue(plan.contains("idx_itr_content_value_tsv"), plan);
        assertFalse(plan.contains("Seq Scan on item_treatment_results_content"), plan);
    }

    @Test
    void wordInEveryDocumentUsesTheTextIndex() {
        assertUsesTextIndex(List.of(), "harbour");
        assertUsesTextIndex(List.of(), "harb");
        assertUsesTextIndex(List.of(), "\"harbour\"");
        assertUsesTextIndex(List.of(condition("content", SearchOperation.LIKE, "harbour")), null);
        assertUsesTextIndex(List.of(condition("content", SearchOperation.LIKE, "\"harbour\" harbour")), null);
        assertUsesTextIndex(List.of(condition("content", SearchOperation.NOT_LIKE, "harbour")), null);

        assertEquals(ITEMS, searchDao.countSearchResults(List.of(), null, null, "harbour"));
        assertEquals(0, searchDao.countSearchResults(
                List.of(condition("content", SearchOperation.NOT_LIKE, "harbour")), null, null, null));
    }

    @Test
    void semanticSearchIsPlannedEveryTime() {
        schema.createChunkEmbeddingsTable();
        SqlWithParams books = searchDao.matchingItems(List.of(source("new source")), null, null, null);
        String ordinary = "SELECT name FROM ITEMS WHERE id = ?";
        // In a transaction, so that all of it runs on one connection.
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            for (int i = 0; i < 12; i++) {
                chunkEmbeddingDao.findNearestItems(new float[] {1, 0}, "plan-test", books);
                dbAccess.query(ordinary, (rs, rowNum) -> rs.getString(1), "i1");
            }
            List<String> kept = dbAccess.queryForList("SELECT statement FROM pg_prepared_statements", String.class);
            assertTrue(kept.stream().anyMatch(sql -> sql.startsWith("SELECT name FROM ITEMS")), "the check works");
            assertFalse(kept.stream().anyMatch(sql -> sql.contains("CHUNK_EMBEDDINGS")), String.join("\n", kept));
        });
    }
}
