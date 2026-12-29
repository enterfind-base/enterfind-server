package enterfind.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;

import tools.jackson.databind.JsonNode;

import enterfind.server.dao.DataSourceDao;
import enterfind.server.model.DataSourceType;
import enterfind.server.scan.Scanner;
import enterfind.server.scan.TreatmentProcessor;
import enterfind.server.service.SemanticSearchStatusService;
import enterfind.server.service.SemanticSearchStatusService.Status;

/** The whole way from files to results with nothing faked: the real model, pgvector and API. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class SemanticSearchEndToEndTest extends BaseDatabaseTest {

    private static final String SEARCH = """
            { search(searchString: "overnight stay in Hamburg", searchMode: SEMANTIC, %s) {
                totalHits items { name folder score matchedChunk }
            } }""";

    @LocalServerPort
    private int port;
    @Autowired
    private Scanner scanner;
    @Autowired
    private TreatmentProcessor processor;
    @Autowired
    private DataSourceDao dataSourceDao;
    @Autowired
    private SemanticSearchStatusService statusService;

    @TempDir
    private Path files;

    /** Left enabled, the next test class would start up enabled too. */
    @AfterEach
    void disableSemanticSearch() {
        dbAccess.update("DELETE FROM SYSTEM_SETTINGS");
    }

    @Test
    void aGermanHotelInvoiceIsFoundByAnEnglishDescription() throws Exception {
        write("2019/alster.txt", """
                Hotel Alsterblick GmbH, Hamburg
                Rechnung Nr. 4711

                2 Übernachtungen im Einzelzimmer inkl. Frühstück   178,00 EUR
                Kurtaxe                                              6,00 EUR
                Gesamtbetrag                                       184,00 EUR
                """);
        write("2019/tanken.txt", "Tankstelle Nord, Kiel. 41,2 Liter Diesel, 57,30 EUR. Vielen Dank für Ihren Einkauf.");
        write("2020/pumps.txt", "The quarterly maintenance report covers pumps, valves and pressure tests in plant 3.");
        write("2020/bread.txt", "Mix flour, water, salt and yeast. Let the dough rest overnight, then bake for 40 minutes.");
        write("2020/lease.txt", "Lease agreement for office space in Munich between the landlord and the tenant.");

        GraphQLTestClient client = new GraphQLTestClient(port);
        client.executeMutation("mutation { enableSemanticSearch { status } }");
        await().atMost(Duration.ofMinutes(10)).until(() -> statusService.currentStatus().status() == Status.READY);
        client.executeMutation("""
                mutation { createLocalFileSystemDataSource(input: {
                    name: "papers", cronPattern: "0 0 * * *", localPath: "%s"
                }) { name } }""".formatted(files));
        client.executeMutation("""
                mutation { addDataSourceTreatment(input: {
                    dataSourceName: "papers", dataSourceType: LOCAL_FILESYSTEM, treatment: EMBEDDINGS
                }) { treatment } }""");
        scanner.scan(dataSourceDao.findByNameAndType("papers", DataSourceType.LOCAL_FILESYSTEM).orElseThrow());
        await().atMost(Duration.ofMinutes(5)).pollInterval(Duration.ofMillis(200)).until(() -> {
            processor.processTreatments();
            return progress(client).get("done").asInt() == 5;
        });
        assertThat(progress(client).get("pending").asInt()).isZero();

        JsonNode result = client.executeAndParse(SEARCH.formatted("")).get("data").get("search");
        JsonNode items = result.get("items");
        assertThat(result.get("totalHits").asInt()).isEqualTo(5);
        assertThat(items.get(0).get("name").asString()).isEqualTo("alster.txt");
        assertThat(items.get(0).get("matchedChunk").asString()).contains("Übernachtungen im Einzelzimmer");
        assertThat(IntStream.range(1, 5)
                .allMatch(i -> items.get(i).get("score").asDouble() <= items.get(i - 1).get("score").asDouble()))
                .isTrue();

        JsonNode filtered = client.executeAndParse(SEARCH.formatted("folder: \"2020\"")).get("data").get("search");
        assertThat(filtered.get("totalHits").asInt()).isEqualTo(3);
    }

    private static JsonNode progress(GraphQLTestClient client) {
        return client.executeAndParse("{ dataSourceStats(name: \"papers\", type: LOCAL_FILESYSTEM) "
                + "{ semanticSearchDocuments { done pending } } }")
                .get("data").get("dataSourceStats").get("semanticSearchDocuments");
    }

    private void write(String path, String text) throws Exception {
        Path file = files.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
