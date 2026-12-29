package enterfind.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import tools.jackson.databind.JsonNode;

import enterfind.server.dao.BreakablePgvector;
import enterfind.server.dao.DBAccess;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.model.ChunkEmbedding;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.scan.TreatmentOutput;
import enterfind.server.scan.TreatmentResult;
import enterfind.server.scan.Treatments;
import enterfind.server.scan.treatment.BuiltInModelDownload;
import enterfind.server.scan.treatment.TextEmbeddingModel;
import enterfind.server.service.SemanticSearchStatusService;
import enterfind.server.util.Utilities;

/**
 * Semantic search through the API, against the test database's real pgvector. A vector here is a direction
 * given in degrees, so a test decides exactly how close each document is: the query "30" is closest to a
 * document at 30 degrees.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(SemanticSearchIntegrationTest.Fakes.class)
class SemanticSearchIntegrationTest extends BaseDatabaseTest {

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        Compass compass() {
            return new Compass();
        }

        @Bean
        @Primary
        BuiltInModelDownload alreadyDownloaded() {
            return new BuiltInModelDownload() {
                @Override
                public DownloadStatus status() {
                    return new DownloadStatus(State.DOWNLOADED, null);
                }

                @Override
                public void start() {
                    // Nothing to fetch.
                }
            };
        }

        @Bean
        @Primary
        BreakablePgvector breakablePgvector(DBAccess dbAccess) {
            return new BreakablePgvector(dbAccess);
        }
    }

    /** Embeds the first word of a query, a number of degrees. */
    static class Compass implements TextEmbeddingModel {
        volatile int queries;
        volatile boolean broken;
        volatile String identity = "compass/1";

        @Override
        public String identity() {
            return identity;
        }

        @Override
        public int dimensions() {
            return 2;
        }

        @Override
        public int countTokens(String text) {
            return text.length();
        }

        @Override
        public List<float[]> embedChunks(List<String> chunks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public synchronized float[] embedQuery(String query) {
            queries++;
            if (broken) {
                throw new IllegalStateException("model trouble");
            }
            return direction(Double.parseDouble(query.split(" ")[0]));
        }
    }

    private static float[] direction(double degrees) {
        return new float[] {(float) Math.cos(Math.toRadians(degrees)), (float) Math.sin(Math.toRadians(degrees))};
    }

    @LocalServerPort
    private int port;
    @Autowired
    private Compass model;
    @Autowired
    private BreakablePgvector pgvector;
    @Autowired
    private SemanticSearchStatusService statusService;
    @Autowired
    private TreatmentDao treatmentDao;
    @Autowired
    private DataSourceDao dataSourceDao;

    private GraphQLTestClient client;
    private String dataSourceId;

    @BeforeEach
    void enable() {
        client = new GraphQLTestClient(port);
        statusService.enable();
        dataSourceId = ((LocalFileSystemDataSource) dataSourceDao.create(new LocalFileSystemDataSource(null, "docs",
                "0 0 * * *", LocalDateTime.now(), null, DataSourceStatus.IDLE, "/no/such/folder", null))).id();
        treatmentDao.addTreatment(dataSourceId, Treatments.EMBEDDINGS, null);
        treatmentDao.addTreatment(dataSourceId, Treatments.OCR, null);
    }

    /** Left enabled, the next test class would start up enabled, and download the real model. */
    @AfterEach
    void disableSemanticSearch() {
        dbAccess.update("DELETE FROM SYSTEM_SETTINGS");
    }

    // ==================== Ranking ====================

    @Test
    void theClosestDocumentComesFirstWithItsBestChunk() {
        addDocument("far", "about something else", at(170, "about something else"));
        addDocument("near", "intro. the part that matters. outro.",
                at(120, "intro."), at(31, "the part that matters."), at(90, "outro."));
        addDocument("middle", "roughly", at(60, "roughly"));

        JsonNode result = search("30", "");

        assertThat(names(result)).containsExactly("near", "middle", "far");
        JsonNode first = result.get("items").get(0);
        assertThat(first.get("matchedChunk").asString()).isEqualTo("the part that matters.");
        assertThat(first.get("score").asDouble()).isBetween(0.999, 1.0);
        assertThat(result.get("items").get(1).get("score").asDouble()).isBetween(0.86, 0.87);
        assertThat(result.get("searchMode").asString()).isEqualTo("SEMANTIC");
        assertThat(result.get("sortBy").asString()).isEqualTo("RELEVANCE");
        assertThat(result.get("totalHits").asInt()).isEqualTo(3);
    }

    @Test
    void onlyFinishedDocumentsOfTheCurrentModelAreFound() {
        addDocument("found", "text", at(10, "text"));
        String waiting = addDocument("waiting", "text", at(10, "text"));
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = 'UPDATED' WHERE id = ?", waiting);
        String otherModel = addDocument("other model", "text", at(10, "text"));
        dbAccess.update("UPDATE CHUNK_EMBEDDINGS SET model_identity = 'other', embedding = '[1,0,0]'::vector "
                + "WHERE item_treatment_id = ?", otherModel);
        addDocument("no text", null);

        assertThat(names(search("10", ""))).containsExactly("found");
    }

    @Test
    void resultsPagesFacetsAndKeysDescribeTheSameHundred() {
        List<String> byCloseness = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            String name = "doc" + (1000 + i);
            byCloseness.add(name);
            addDocument(name, "text " + i, at(i, "text " + i));
        }

        List<String> paged = new ArrayList<>();
        for (int skip = 0; skip < 160; skip += 40) {
            JsonNode page = search("0", "skip: %d, howmany: 40".formatted(skip));
            assertThat(page.get("totalHits").asInt()).isEqualTo(100);
            paged.addAll(names(page));
        }
        assertThat(paged).containsExactlyElementsOf(byCloseness.subList(0, 100));

        // Every document has a "parity" of its own, written as an ordinary attribute.
        JsonNode facets = data("{ result: getFacets(key: \"parity\", searchString: \"0\", searchMode: SEMANTIC) "
                + "{ value count } }");
        assertThat(facets).hasSize(2).allSatisfy(facet -> assertThat(facet.get("count").asInt()).isEqualTo(50));
        JsonNode keys = data("{ result: availableItemAttributeKeys(searchString: \"0\", searchMode: SEMANTIC) }");
        assertThat(IntStream.range(0, keys.size()).mapToObj(i -> keys.get(i).asString()))
                .contains("parity").doesNotContain("onlyfar");

        assertThat(model.queries).as("one search, ranked once").isOne();
    }

    @Test
    void filtersComeBeforeRanking() {
        for (int i = 0; i < 101; i++) {
            addDocument("near" + i, "common words", at(i / 10.0, "common words"));
        }
        addDocument("last", "invoice from Hamburg", at(150, "invoice from Hamburg"));
        addDocument("farther", "invoice from Bremen", at(160, "invoice from Bremen"));

        assertThat(names(search("0", ""))).doesNotContain("last");
        assertThat(names(search("0", condition("ocr-content", "LIKE", "Hamburg")))).containsExactly("last");
        assertThat(names(search("0", condition("ocr-content", "LIKE", "invoice")))).containsExactly("last", "farther");
        assertThat(names(search("0", condition("ocr-content", "LIKE", "invoice") + ", name: \"farth\"")))
                .containsExactly("farther");
        assertThat(names(search("0", "name: \"farth\""))).containsExactly("farther");
        assertThat(names(search("0", "folder: \"folder/last\""))).containsExactly("last");
        assertThat(names(search("0", condition("parity", "EQUAL", "none")))).isEmpty();
    }

    @Test
    void sortingByDateReordersTheSameDocuments() {
        addDocument("oldest but closest", "a", at(1, "a"));
        addDocument("newest", "b", at(50, "b"));
        addDocument("between", "c", at(90, "c"));
        setModified("oldest but closest", 1);
        setModified("between", 2);
        setModified("newest", 3);

        assertThat(names(search("0", "sortBy: MODIFIED"))).containsExactly("newest", "between", "oldest but closest");
        assertThat(names(search("0", "sortBy: MODIFIED, sortDirection: ASC")))
                .containsExactly("oldest but closest", "between", "newest");
        assertThat(names(search("0", "sortDirection: ASC"))).as("a direction means nothing for relevance")
                .containsExactly("oldest but closest", "newest", "between");
    }

    // ==================== The matched chunk ====================

    /** Java and PostgreSQL count emoji differently, and long text is stored in pieces. */
    @Test
    void theChunkIsCutFromTheRightPlace() {
        String first = "🏨🏨🏨 Hotel ".repeat(50);
        String second = "Rechnung für zwei Nächte.";
        String text = first + second;
        String embeddings = addDocument("emoji", null, new TestChunk(5, text.indexOf(second), text.length()));
        String ocr = treatmentRow(embeddings, Treatments.OCR);
        treatmentDao.saveItemTreatmentResult(ocr, version(ocr), ItemTreatmentStatus.DONE,
                List.of(new TreatmentResult("ocr-content-0", first), new TreatmentResult("ocr-content-1", second),
                        new TreatmentResult("ocr-content-2", "never reached")), true);
        // Saving new text queued the document again; put it back as it was embedded.
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = 'DONE' WHERE id = ?", embeddings);

        assertThat(search("5", "").get("items").get(0).get("matchedChunk").asString()).isEqualTo(second);
    }

    @Test
    void noChunkIsShownOnceTheTextHasChanged() {
        String embeddings = addDocument("doc", "the old text", at(5, "the old text"));
        assertThat(search("5", "").get("items").get(0).get("matchedChunk").asString()).isEqualTo("the old text");

        String ocr = treatmentRow(embeddings, Treatments.OCR);
        treatmentDao.saveItemTreatmentResult(ocr, version(ocr), ItemTreatmentStatus.DONE,
                List.of(new TreatmentResult("ocr-content", "completely new text")), true);

        JsonNode item = search("5", "").get("items").get(0);
        assertThat(item.get("name").asString()).as("still in the ranking kept from before").isEqualTo("doc");
        assertThat(item.get("matchedChunk").isNull()).isTrue();
    }

    // ==================== What is refused ====================

    @Test
    void whatASemanticSearchCantDoIsAnError() {
        assertThat(error(searchQuery("  ", ""))).contains("BAD_REQUEST").contains("needs a search string");
        assertThat(error("{ search(searchMode: SEMANTIC) { totalHits } }")).contains("needs a search string");
        assertThat(error("{ search(searchString: \"\\\"\\\"\", searchMode: SEMANTIC) { totalHits } }"))
                .as("only quotes").contains("needs a search string");
        assertThat(error("{ getFacets(key: \"parity\", searchMode: SEMANTIC) { value } }"))
                .contains("needs a search string");
        assertThat(error("{ availableItemAttributeKeys(searchMode: SEMANTIC) }")).contains("needs a search string");
        assertThat(error("{ search(searchString: \"5\", sortBy: RELEVANCE) { totalHits } }"))
                .contains("BAD_REQUEST").contains("SEMANTIC");
        assertThat(error(searchQuery("5", "howmany: 0"))).contains("BAD_REQUEST");
        assertThat(error(searchQuery("5" + " ".repeat(10) + "x".repeat(1000), ""))).contains("maximum length");
    }

    @Test
    void charactersKeywordSearchRejectsAreAllowed() {
        addDocument("doc", "text", at(5, "text"));

        assertThat(names(search("5 what's (roughly) this? it's: <new> & \\\"odd", ""))).containsExactly("doc");
    }

    @Test
    void keywordSearchHasNoScoreOrChunk() {
        addDocument("doc", "invoice", at(5, "invoice"));

        JsonNode result = data("{ result: search(searchString: \"invoice\") "
                + "{ searchMode sortBy items { name score matchedChunk } } }");

        assertThat(result.get("searchMode").asString()).isEqualTo("KEYWORD");
        assertThat(result.get("sortBy").asString()).isEqualTo("MODIFIED");
        assertThat(names(result)).containsExactly("doc");
        assertThat(result.get("items").get(0).get("score").isNull()).isTrue();
        assertThat(result.get("items").get(0).get("matchedChunk").isNull()).isTrue();
    }

    @Test
    void whileItIsNotReadyTheErrorSaysWhy() {
        addDocument("doc", "5", at(5, "5"));
        dbAccess.update("DELETE FROM SYSTEM_SETTINGS");
        statusService.check();

        assertThat(error(searchQuery("5", ""))).contains("SYSTEM_ISSUE").contains("hasn't enabled it");
        assertThat(error("{ getFacets(key: \"parity\", searchString: \"5\", searchMode: SEMANTIC) { value } }"))
                .contains("SYSTEM_ISSUE").contains("hasn't enabled it");
        assertThat(model.queries).isZero();
    }

    @Test
    void losingPgvectorIsNoticedByTheSearchThatFails() {
        addDocument("doc", "text", at(5, "text"));
        pgvector.setBroken(true);

        assertThat(error(searchQuery("5", ""))).contains("SYSTEM_ISSUE").contains("can no longer load it");
        assertThat(statusService.currentStatus().status())
                .isEqualTo(SemanticSearchStatusService.Status.EXTENSION_NOT_INSTALLED);

        pgvector.setBroken(false);
        statusService.check();
        assertThat(names(search("5", ""))).as("the failure wasn't kept").containsExactly("doc");
    }

    @Test
    void anOrdinaryFailureLeavesTheStatusAlone() {
        addDocument("doc", "text", at(5, "text"));
        model.broken = true;

        assertThat(error(searchQuery("5", ""))).contains("SYSTEM_ISSUE").contains("server log")
                .doesNotContain("model trouble");
        assertThat(statusService.currentStatus().status()).isEqualTo(SemanticSearchStatusService.Status.READY);

        model.broken = false;
        assertThat(names(search("5", ""))).containsExactly("doc");
    }

    // ==================== Documents still to come ====================

    @Test
    void documentsStillToBeEmbeddedAreCounted() {
        addDocument("one", "text", at(5, "text"));
        addDocument("two", "text", at(6, "text"));
        setStatus(addDocument("queued", "text", at(7, "text")), "UPDATED", 0);
        setStatus(addDocument("running", "text", at(7, "text")), "INPROGRESS", 0);
        setStatus(addDocument("will be retried", "text", at(7, "text")), "FAILED", 1);
        setStatus(addDocument("failed for good", "text", at(7, "text")), "FAILED", 4);

        assertThat(pending("SEMANTIC")).isEqualTo(3);
        assertThat(pending("KEYWORD")).as("their text is there, so keyword search is complete").isZero();
        JsonNode documents = stats("docs").get("semanticSearchDocuments");
        assertThat(documents.get("done").asInt()).isEqualTo(2);
        assertThat(documents.get("pending").asInt()).isEqualTo(3);
    }

    @Test
    void documentsWaitingForTheirTextAreCountedOnceForKeywordSearch() {
        addDocument("done", "text", at(5, "text"));
        String both = addDocument("content and OCR", "text", at(5, "text"));
        addRow(Treatments.CONTENT, itemOf(both));
        setStatus(treatmentRow(both, Treatments.OCR), "UPDATED", 0);
        setStatus(treatmentRow(addDocument("running", "text", at(5, "text")), Treatments.OCR), "INPROGRESS", 0);
        setStatus(treatmentRow(addDocument("will be retried", "text", at(5, "text")), Treatments.OCR), "FAILED", 1);
        setStatus(treatmentRow(addDocument("failed for good", "text", at(5, "text")), Treatments.OCR), "FAILED", 4);
        addRow(Treatments.NAME_AND_PATH, itemOf(addDocument("only its name", "text", at(5, "text"))));

        assertThat(pending("KEYWORD")).isEqualTo(3);
        assertThat(data("{ result: pendingDocuments }").asInt()).as("KEYWORD is the default").isEqualTo(3);
        assertThat(pending("SEMANTIC")).isZero();
    }

    private int pending(String searchMode) {
        return data("{ result: pendingDocuments(searchMode: " + searchMode + ") }").asInt();
    }

    @Test
    void theStatsOfASourceCountOnlyItsOwnDocuments() {
        addDocument("one", "text", at(5, "text"));
        setStatus(addDocument("queued", "text", at(7, "text")), "NEW", 0);
        dataSourceDao.create(new LocalFileSystemDataSource(null, "without", "0 0 * * *", LocalDateTime.now(), null,
                DataSourceStatus.IDLE, "/no/such/folder", null));

        JsonNode documents = stats("docs").get("semanticSearchDocuments");
        assertThat(documents.get("done").asInt()).isOne();
        assertThat(documents.get("pending").asInt()).isOne();
        assertThat(stats("without").get("semanticSearchDocuments").isNull()).as("no Embeddings there").isTrue();
    }

    private JsonNode stats(String dataSource) {
        return data("{ result: dataSourceStats(name: \"" + dataSource + "\", type: LOCAL_FILESYSTEM) "
                + "{ semanticSearchDocuments { done pending } } }");
    }

    // ==================== Helpers ====================

    private record TestChunk(double degrees, int start, int end, String text) {
        TestChunk(double degrees, int start, int end) {
            this(degrees, start, end, null);
        }
    }

    private static TestChunk at(double degrees, String text) {
        return new TestChunk(degrees, -1, -1, text);
    }

    private int added;

    /** An item in folder/&lt;name&gt; with this OCR text and these embedded chunks; returns its EMBEDDINGS row. */
    private String addDocument(String name, String text, TestChunk... testChunks) {
        String itemId = Utilities.generateHexId();
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, time_created, time_modified, date_scanned)
                VALUES (?, ?, ?, ?, 10, NOW(), NOW(), NOW())
                """, itemId, dataSourceId, name, "folder/" + name);
        String ocr = addRow(Treatments.OCR, itemId);
        List<TreatmentResult> attributes = new ArrayList<>();
        attributes.add(new TreatmentResult("parity", added % 2 == 0 ? "even" : "odd"));
        if (added++ >= 100) {
            attributes.add(new TreatmentResult("onlyfar", "yes"));
        }
        if (text != null) {
            attributes.add(new TreatmentResult("ocr-content", text));
        }
        treatmentDao.saveItemTreatmentResult(ocr, version(ocr), ItemTreatmentStatus.DONE, attributes, false);

        String embeddings = addRow(Treatments.EMBEDDINGS, itemId);
        List<ChunkEmbedding> chunks = new ArrayList<>();
        for (TestChunk chunk : testChunks) {
            int start = chunk.text() == null ? chunk.start() : Objects.requireNonNull(text).indexOf(chunk.text());
            int end = chunk.text() == null ? chunk.end() : start + chunk.text().length();
            chunks.add(new ChunkEmbedding(start, end, model.identity(), direction(chunk.degrees())));
        }
        treatmentDao.saveTreatmentOutput(embeddings, version(embeddings), ItemTreatmentStatus.DONE, false,
                TreatmentOutput.ofEmbeddings(List.of(), chunks));
        return embeddings;
    }

    private String addRow(Treatments treatment, String itemId) {
        return treatmentDao.addItemTreatment(treatmentDao.getTreatment(dataSourceId, treatment).orElseThrow().getId(),
                itemId, ItemTreatmentStatus.NEW).getId();
    }

    private String itemOf(String itemTreatmentId) {
        return treatmentDao.getItemTreatmentById(itemTreatmentId).orElseThrow().getItemId();
    }

    private String treatmentRow(String sibling, Treatments treatment) {
        return dbAccess.queryForObject("""
                SELECT it.id FROM ITEM_TREATMENTS it JOIN DATASOURCE_TREATMENTS dt ON dt.id = it.datasource_treatment_id
                WHERE dt.treatment = ? AND it.item_id = (SELECT item_id FROM ITEM_TREATMENTS WHERE id = ?)
                """, String.class, treatment.name(), sibling);
    }

    private int version(String itemTreatmentId) {
        return treatmentDao.getItemTreatmentById(itemTreatmentId).orElseThrow().getVersion();
    }

    private void setStatus(String itemTreatmentId, String status, int failures) {
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = ?, failure_count = ? WHERE id = ?",
                status, failures, itemTreatmentId);
    }

    private void setModified(String name, int day) {
        dbAccess.update("UPDATE ITEMS SET time_modified = make_timestamp(2024, 1, ?, 0, 0, 0) WHERE name = ?", day, name);
    }

    private static String condition(String name, String operation, String value) {
        return "searchConditions: [{name: \"%s\", operation: %s, value: \"%s\"}]".formatted(name, operation, value);
    }

    private static String searchQuery(String searchString, String arguments) {
        return """
                { result: search(searchString: "%s", searchMode: SEMANTIC, %s) {
                    totalHits searchMode sortBy items { name score matchedChunk }
                } }""".formatted(searchString, arguments);
    }

    private JsonNode search(String searchString, String arguments) {
        return data(searchQuery(searchString, arguments));
    }

    private JsonNode data(String query) {
        JsonNode response = client.executeAndParse(query);
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        return response.get("data").get("result");
    }

    private String error(String query) {
        JsonNode response = client.executeAndParse(query);
        assertThat(response.has("errors")).as(response.toString()).isTrue();
        return response.get("errors").toString();
    }

    private static List<String> names(JsonNode result) {
        JsonNode items = result.get("items");
        return IntStream.range(0, items.size()).mapToObj(i -> items.get(i).get("name").asString()).toList();
    }
}
