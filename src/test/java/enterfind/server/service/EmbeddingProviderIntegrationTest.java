package enterfind.server.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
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

import enterfind.server.BaseDatabaseTest;
import enterfind.server.FailingRow;
import enterfind.server.FakeEmbeddingServer;
import enterfind.server.GraphQLTestClient;
import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.ItemTreatment;
import enterfind.server.model.ItemTreatmentStatus;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.scan.TreatmentProcessor;
import enterfind.server.scan.TreatmentResult;
import enterfind.server.scan.Treatments;
import enterfind.server.scan.treatment.BuiltInModelDownload.State;
import enterfind.server.service.SemanticSearchStatusService.Status;
import enterfind.server.util.Utilities;
import tools.jackson.databind.JsonNode;

/**
 * Semantic search with an AI provider's model: choosing and changing it through the API, processing,
 * searching, and outages. The provider is a fake one, reached over HTTP like a real one.
 *
 * <p>The built-in model counts as not supported here, as on an Intel Mac, so nothing in these tests can
 * use it unnoticed.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(EmbeddingProviderIntegrationTest.Fakes.class)
class EmbeddingProviderIntegrationTest extends BaseDatabaseTest {

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        FakeModelDownload fakeModelDownload() {
            FakeModelDownload download = new FakeModelDownload();
            download.state = State.UNSUPPORTED;
            return download;
        }
    }

    @LocalServerPort
    private int port;
    @Autowired
    private TreatmentProcessor processor;
    @Autowired
    private TreatmentDao treatmentDao;
    @Autowired
    private DataSourceDao dataSourceDao;
    @Autowired
    private SemanticSearchStatusService statusService;
    @Autowired
    private FakeModelDownload download;

    private FakeEmbeddingServer provider;
    private GraphQLTestClient client;
    private String dataSourceId;

    @BeforeEach
    void start() throws IOException {
        provider = new FakeEmbeddingServer();
        client = new GraphQLTestClient(port);
        dataSourceId = ((LocalFileSystemDataSource) dataSourceDao.create(new LocalFileSystemDataSource(null, "docs",
                "0 0 * * *", LocalDateTime.now(), null, DataSourceStatus.IDLE, "/no/such/folder", null))).id();
        statusService.enable();
        setting("OllamaApiUrl", provider.url());
    }

    /** Left enabled, the next test class would start up enabled, and download the real model. */
    @AfterEach
    void stop() {
        provider.close();
        FailingRow.remove(dbAccess);
        dbAccess.update("DELETE FROM SYSTEM_SETTINGS");
    }

    // ==================== Choosing a model ====================

    @Test
    void aProviderMakesSemanticSearchPossibleWhereTheBuiltInModelCannotRun() {
        assertThat(statusService.currentStatus().status()).isEqualTo(Status.BUILT_IN_MODEL_UNSUPPORTED);

        change("OLLAMA", "bge-m3", null, true);

        assertThat(statusService.currentStatus().status()).isEqualTo(Status.READY);
        assertThat(download.starts).as("asked for the built-in model once, by Enable").isOne();
    }

    @Test
    void fromTextToSearchResult() {
        change("OLLAMA", "snowflake-arctic-embed2", null, true);
        addDocument("hotel", "Two nights in a hotel room in Hamburg");
        addDocument("pumps", "Pressure valves of the pumps");
        process();
        provider.requests.clear();

        JsonNode items = data("{ result: search(searchString: \"hotel in Hamburg\", searchMode: SEMANTIC) "
                + "{ items { name matchedChunk } } }").get("items");

        assertThat(items.get(0).get("name").asString()).isEqualTo("hotel");
        assertThat(items.get(0).get("matchedChunk").asString()).isEqualTo("Two nights in a hotel room in Hamburg");
        assertThat(provider.texts()).as("with the prefix this model is known to need")
                .containsExactly("query: hotel in Hamburg");
    }

    @Test
    void anUnconfirmedChangeIsTestedAndReportedButHasNoEffect() {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("hotel", "Two nights in a hotel");
        process();
        Map<String, String> settings = settings();
        ItemTreatment row = row(document);
        provider.requests.clear();

        JsonNode change = change("OLLAMA", "qwen3-embedding:0.6b", null, false);

        assertThat(change.get("applied").asBoolean()).isFalse();
        assertThat(change.get("documents").asInt()).isOne();
        assertThat(change.get("modelName").asString()).isEqualTo("qwen3-embedding:0.6b");
        assertThat(change.get("queryPrefix").asString()).startsWith("Instruct:").contains("\n");
        assertThat(change.get("textSentTo").asString()).isEqualTo("localhost");
        assertThat(provider.requests).allSatisfy(r -> assertThat(r.model()).isEqualTo("qwen3-embedding:0.6b"));
        assertThat(settings()).isEqualTo(settings);
        assertThat(row(document).getVersion()).isEqualTo(row.getVersion());
        assertThat(names("hotel")).containsExactly("hotel");
    }

    @Test
    void aChangeToConfirmSaysWhatTheVectorSizeMeans() {
        provider.dimensions = 3072;

        JsonNode empty = change("OLLAMA", "large", null, false).get("storage");

        assertThat(empty.get("dimensions").asInt()).isEqualTo(3072);
        assertThat(empty.get("bytesPerMillionChunks").asDouble()).isBetween(8.0e9, 8.5e9);
        assertThat(empty.get("bytesForStoredChunks").isNull()).as("nothing is stored yet").isTrue();
        assertThat(empty.get("searchCost").asDouble()).isBetween(2.8, 3.1);
        assertThat(empty.get("fitsInRow").asBoolean()).isTrue();

        JsonNode applied = change("OLLAMA", "large", null, true);
        assertThat(applied.get("storage").isNull()).as("nothing left to decide").isTrue();
        addDocument("hotel", "Two nights in a hotel");
        process();
        provider.dimensions = 4096;

        JsonNode huge = change("OLLAMA", "huge", null, false).get("storage");

        assertThat(huge.get("fitsInRow").asBoolean()).isFalse();
        assertThat(huge.get("bytesForStoredChunks").asDouble()).as("one chunk").isBetween(8_000.0, 10_000.0);
        assertThat(change("OLLAMA", "", null, false).get("storage").get("dimensions").asInt())
                .as("the built-in model").isEqualTo(384);
        assertThat(change("OLLAMA", "large", "a prefix", false).get("storage").isNull())
                .as("the same model needs no confirming").isTrue();
    }

    @Test
    void aConfirmedChangeProcessesEveryDocumentAgain() {
        change("OLLAMA", "bge-m3", null, true);
        String finished = addDocument("hotel", "Two nights in a hotel");
        process();
        String failed = addDocument("broken", "Text that the old model couldn't take");
        dbAccess.update("UPDATE ITEM_TREATMENTS SET status = 'FAILED', failure_count = 4 WHERE id = ?", failed);

        JsonNode change = change("OLLAMA", "other", null, true);

        assertThat(change.get("applied").asBoolean()).isTrue();
        assertThat(change.get("documents").asInt()).isEqualTo(2);
        assertThat(row(finished).getStatus()).isEqualTo(ItemTreatmentStatus.UPDATED);
        assertThat(names("hotel")).as("the old vectors are no use to the new model").isEmpty();
        process();
        assertThat(names("a hotel")).as("another query, because results are kept for a minute")
                .containsExactlyInAnyOrder("hotel", "broken");
        assertThat(count("SELECT count(DISTINCT model_identity) FROM chunk_embeddings")).isOne();
    }

    @Test
    void aChangeThatFailsWhileQueueingDocumentsChangesNothing() {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("hotel", "Two nights in a hotel");
        process();
        Map<String, String> settings = settings();
        FailingRow.install(dbAccess, "UPDATE", "ITEM_TREATMENTS", document);

        assertThat(changeError("OLLAMA", "other")).isNotBlank();

        assertThat(settings()).isEqualTo(settings);
        assertThat(row(document).getStatus()).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(names("hotel")).containsExactly("hotel");
    }

    /** Otherwise it would be finished with vectors that no search can use. */
    @Test
    void aChangeCoversADocumentThatIsBeingEmbedded() {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("hotel", "Two nights in a hotel");
        provider.requests.clear();
        provider.during = () -> {
            provider.during = () -> { };
            change("OLLAMA", "other", null, true);
        };

        assertThat(processor.processTreatments()).isOne();
        assertThat(row(document).getStatus()).isEqualTo(ItemTreatmentStatus.UPDATED);
        assertThat(count("SELECT count(*) FROM chunk_embeddings")).isZero();

        process();
        assertThat(row(document).getStatus()).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(dbAccess.queryForObject("SELECT model_identity FROM chunk_embeddings", String.class))
                .contains("other");
    }

    @Test
    void aModelThatFailsItsTestIsNeverStored() {
        Map<String, String> settings = settings();

        provider.errorStatus = 404;
        assertThat(changeError("OLLAMA", "missing")).contains("doesn't have the model missing");
        provider.errorStatus = 0;
        provider.useless = true;
        assertThat(changeError("OLLAMA", "useless")).contains("related texts");
        assertThat(changeError("ANTHROPIC", "claude")).contains("no embedding models");
        assertThat(changeError("NONE", "bge-m3")).contains("Choose an AI provider");
        assertThat(changeError("OPENAI", "text-embedding-3-small")).contains("API key is missing");

        assertThat(settings()).isEqualTo(settings);
    }

    @Test
    void changingOnlyThePrefixAppliesAtOnceAndProcessesNothingAgain() {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("hotel", "Two nights in a hotel");
        process();
        names("hotel");
        provider.requests.clear();

        JsonNode change = change("OLLAMA", null, "find:\\n ", false);

        assertThat(change.get("applied").asBoolean()).isTrue();
        assertThat(row(document).getStatus()).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(names("hotel")).containsExactly("hotel");
        assertThat(provider.texts()).as("not answered from the results kept for a minute").contains("find:\n hotel");
    }

    @Test
    void anotherProviderWithoutAnEmbeddingModelMeansTheBuiltInOne() {
        change("OLLAMA", "bge-m3", null, true);
        addDocument("hotel", "Two nights in a hotel");

        JsonNode change = change("ANTHROPIC", null, null, false);
        assertThat(change.get("applied").asBoolean()).as("the model changes, so it has to be confirmed").isFalse();
        assertThat(change.get("modelName").isNull()).isTrue();
        assertThat(change.get("textSentTo").isNull()).isTrue();
        assertThat(settings()).containsEntry("AiProvider", "OLLAMA");

        assertThat(change("ANTHROPIC", null, null, true).get("applied").asBoolean()).isTrue();
        assertThat(statusService.currentStatus().status()).isEqualTo(Status.BUILT_IN_MODEL_UNSUPPORTED);
        assertThat(change("NONE", null, null, false).get("applied").asBoolean())
                .as("built-in before and after").isTrue();

        assertThat(change("OLLAMA", null, null, true).get("modelName").asString())
                .as("each provider keeps its own").isEqualTo("bge-m3");
        assertThat(change("OLLAMA", "", null, true).get("modelName").isNull()).isTrue();
    }

    @Test
    void theGeneralSettingsMutationCannotChangeTheModel() {
        change("OLLAMA", "bge-m3", null, true);

        assertThat(settingError("OllamaEmbeddingModelName", "other")).contains("changeEmbeddingModel");
        assertThat(settingError("OllamaEmbeddingQueryPrefix", "x")).contains("changeEmbeddingModel");
        assertThat(settingError("AiProvider", "NONE")).contains("changeEmbeddingModel");
        assertThat(settings()).containsEntry("AiProvider", "OLLAMA")
                .containsEntry("OllamaEmbeddingModelName", "bge-m3");
    }

    @Test
    void openAiCompatibleServersWorkToo() {
        setting("OpenAiApiKey", "key");
        setting("OpenAiBaseUrl", provider.url() + "/v1");
        change("OPENAI", "some-model", "", true);
        addDocument("hotel", "Two nights in a hotel");
        process();

        assertThat(names("hotel")).containsExactly("hotel");
        assertThat(provider.requests).allSatisfy(r -> assertThat(r.path()).isEqualTo("/v1/embeddings"));
    }

    // ==================== Processing ====================

    @Test
    void chunksTheModelFindsTooLongAreSplitWithoutLosingText() {
        change("OLLAMA", "tiny", null, true);
        String text = IntStream.range(0, 300).mapToObj(i -> "word" + i).collect(Collectors.joining(" "));
        String document = addDocument("long", text);
        provider.maxCharacters = 200;

        process();

        assertThat(row(document).getStatus()).isEqualTo(ItemTreatmentStatus.DONE);
        assertThat(failures(document)).isZero();
        boolean[] covered = new boolean[text.length()];
        dbAccess.query("SELECT start_offset, end_offset FROM chunk_embeddings", (rs, n) -> {
            assertThat(rs.getInt(2) - rs.getInt(1)).isBetween(1, 200);
            for (int i = rs.getInt(1); i < rs.getInt(2); i++) {
                covered[i] = true;
            }
            return null;
        });
        for (int i = 0; i < covered.length; i++) {
            assertThat(covered[i] || text.charAt(i) == ' ').as("character " + i).isTrue();
        }
        assertThat(count("SELECT count(DISTINCT chunk_index) FROM chunk_embeddings"))
                .isEqualTo(count("SELECT count(*) FROM chunk_embeddings"));
    }

    @Test
    void anOutagePausesWithoutCountingFailuresAndEndsByItself() throws Exception {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("hotel", "Two nights in a hotel");
        statusService.firstRetry = Duration.ofMillis(300);
        int port = provider.port();
        provider.close();

        assertThat(processor.processTreatments()).as("handed back, so the caller stops").isZero();

        assertThat(row(document).getStatus()).isIn(ItemTreatmentStatus.NEW, ItemTreatmentStatus.UPDATED);
        assertThat(failures(document)).isZero();
        assertThat(statusService.currentStatus().status()).isEqualTo(Status.PROVIDER_UNAVAILABLE);
        assertThat(statusService.currentStatus().detail()).contains("isn't answering");
        assertThat(processor.processTreatments()).as("nothing is claimed meanwhile").isZero();
        assertThat(searchError("hotel")).contains("isn't answering");

        provider = new FakeEmbeddingServer(port);
        for (int i = 0; i < 100 && statusService.currentStatus().status() != Status.READY; i++) {
            Thread.sleep(100);
        }
        assertThat(statusService.currentStatus().status()).isEqualTo(Status.READY);
        process();
        assertThat(names("hotel")).containsExactly("hotel");
    }

    /** The provider's small test request would often succeed, and the document would be blamed. */
    @Test
    void aRateLimitPausesToo() {
        change("OLLAMA", "bge-m3", null, true);
        provider.errorStatus = 429;
        provider.errorsLeft = 1;

        assertThat(searchError("hotel")).contains("rate limit");

        assertThat(statusService.currentStatus().status()).isEqualTo(Status.PROVIDER_UNAVAILABLE);
        assertThat(statusService.check().status()).as("Retry").isEqualTo(Status.READY);
    }

    @Test
    void anErrorForOneDocumentCountsAgainstThatDocument() {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("odd", "Something it can't digest");
        provider.errorStatus = 500;
        provider.errorsLeft = 1;

        assertThat(processor.processTreatments()).isOne();

        assertThat(row(document).getStatus()).isEqualTo(ItemTreatmentStatus.FAILED);
        assertThat(failures(document)).isOne();
        assertThat(statusService.currentStatus().status()).isEqualTo(Status.READY);
    }

    @Test
    void aMissingAddressIsAnErrorAndNeverTheBuiltInModel() {
        change("OLLAMA", "bge-m3", null, true);
        String document = addDocument("hotel", "Two nights in a hotel");
        process();
        int version = row(document).getVersion();

        setting("OllamaApiUrl", "");

        assertThat(statusService.currentStatus().status()).isEqualTo(Status.PROVIDER_UNAVAILABLE);
        assertThat(statusService.currentStatus().detail()).contains("address is missing");
        assertThat(row(document).getVersion()).as("nothing is processed again").isEqualTo(version);

        setting("OllamaApiUrl", provider.url());
        assertThat(names("hotel")).containsExactly("hotel");
    }

    /** As after an update of Enterfind that brings another built-in model. */
    @Test
    void vectorsOfAnotherModelAreFoundAndReplacedAtStartup() {
        change("OLLAMA", "bge-m3", null, true);
        String old = addDocument("old", "Two nights in a hotel");
        String current = addDocument("current", "One night in a hotel");
        process();
        dbAccess.update("UPDATE chunk_embeddings SET model_identity = 'older' WHERE item_treatment_id = ?", old);

        statusService.checkAtStartup();

        assertThat(row(old).getStatus()).isEqualTo(ItemTreatmentStatus.UPDATED);
        assertThat(row(current).getStatus()).isEqualTo(ItemTreatmentStatus.DONE);
    }

    // ==================== Settings page ====================

    @Test
    void theTestReportsChatAndEmbeddingsSeparately() {
        String query = "mutation { result: testAiProvider { chat { status working detail } "
                + "embeddings { status working detail } } }";
        assertThat(data(query).toString()).as("no provider").contains("NO_PROVIDER").doesNotContain("true");

        change("OLLAMA", "bge-m3", null, true);
        JsonNode result = data(query);
        assertThat(result.get("chat").get("status").asString()).isEqualTo("NO_MODEL");
        assertThat(result.get("chat").get("working").isNull()).isTrue();
        assertThat(result.get("embeddings").get("working").asBoolean()).isTrue();

        setting("OllamaModelName", "llama");
        provider.errorStatus = 404;
        result = data(query);
        assertThat(result.get("chat").get("working").asBoolean()).isTrue();
        assertThat(result.get("embeddings").get("working").asBoolean(true)).isFalse();
        assertThat(result.get("embeddings").get("detail").asString()).contains("doesn't have the model");

        JsonNode capabilities = data("{ result: aiCapabilities { chat embeddings } }");
        assertThat(capabilities.get("chat").asString()).isEqualTo("CONFIGURED");
        assertThat(capabilities.get("embeddings").asString()).isEqualTo("CONFIGURED");
    }

    // ==================== Helpers ====================

    private JsonNode data(String query) {
        return client.executeAndGetData(query).get("result");
    }

    private String error(String query) {
        JsonNode errors = client.executeAndParse(query).get("errors");
        assertThat(errors).as("an error").isNotNull();
        return errors.get(0).get("message").asString();
    }

    private static String changeMutation(String provider, String model, String prefix, boolean confirmed) {
        return "mutation { result: changeEmbeddingModel(provider: " + provider
                + (model == null ? "" : ", modelName: \\\"" + model + "\\\"")
                + (prefix == null ? "" : ", queryPrefix: \\\"" + prefix + "\\\"") + ", confirmed: " + confirmed
                + ") { applied documents modelName queryPrefix textSentTo "
                + "storage { dimensions bytesPerMillionChunks bytesForStoredChunks searchCost fitsInRow } } }";
    }

    private JsonNode change(String provider, String model, String prefix, boolean confirmed) {
        return data(changeMutation(provider, model, prefix, confirmed).replace("\\\"", "\""));
    }

    private String changeError(String provider, String model) {
        return error(changeMutation(provider, model, null, true).replace("\\\"", "\""));
    }

    private void setting(String name, String value) {
        data("mutation { result: setAiSetting(settingName: \"" + name + "\", value: \"" + value + "\") { value } }");
    }

    private String settingError(String name, String value) {
        return error("mutation { setAiSetting(settingName: \"" + name + "\", value: \"" + value + "\") { value } }");
    }

    private Map<String, String> settings() {
        JsonNode settings = data("{ result: aiSettings { settingName value } }");
        return IntStream.range(0, settings.size()).mapToObj(settings::get).collect(Collectors.toMap(
                it -> it.get("settingName").asString(), it -> it.get("value").asString()));
    }

    private static String searchQuery(String text) {
        return "{ result: search(searchString: \"" + text + "\", searchMode: SEMANTIC) { items { name } } }";
    }

    private List<String> names(String text) {
        JsonNode items = data(searchQuery(text)).get("items");
        return IntStream.range(0, items.size()).mapToObj(i -> items.get(i).get("name").asString()).toList();
    }

    private String searchError(String text) {
        return error(searchQuery(text));
    }

    /** An item whose text is extracted and which is queued for EMBEDDINGS. Returns that row's id. */
    private String addDocument(String name, String text) {
        if (!treatmentDao.treatmentExists(dataSourceId, Treatments.EMBEDDINGS)) {
            treatmentDao.addTreatment(dataSourceId, Treatments.EMBEDDINGS, null);
        }
        String itemId = Utilities.generateHexId();
        dbAccess.update("""
                INSERT INTO ITEMS (id, datasource_id, name, path, size_bytes, date_scanned)
                VALUES (?, ?, ?, 'docs', 10, NOW())
                """, itemId, dataSourceId, name);
        String content = treatmentDao.addItemTreatment(rowOf(Treatments.CONTENT), itemId, ItemTreatmentStatus.NEW)
                .getId();
        treatmentDao.saveItemTreatmentResult(content, row(content).getVersion(), ItemTreatmentStatus.DONE,
                List.of(new TreatmentResult("content", text)), false);
        return treatmentDao.addItemTreatment(rowOf(Treatments.EMBEDDINGS), itemId, ItemTreatmentStatus.NEW).getId();
    }

    private String rowOf(Treatments treatment) {
        return treatmentDao.getTreatment(dataSourceId, treatment).orElseThrow().getId();
    }

    private ItemTreatment row(String id) {
        return treatmentDao.getItemTreatmentById(id).orElseThrow();
    }

    private int failures(String id) {
        return dbAccess.queryForObject("SELECT failure_count FROM ITEM_TREATMENTS WHERE id = ?", Integer.class, id);
    }

    private void process() {
        for (int i = 0; processor.processTreatments() > 0; i++) {
            assertThat(i).as("an item is being tried forever").isLessThan(20);
        }
    }

    private int count(String sql) {
        Integer count = dbAccess.queryForObject(sql, Integer.class);
        return count == null ? 0 : count;
    }
}
