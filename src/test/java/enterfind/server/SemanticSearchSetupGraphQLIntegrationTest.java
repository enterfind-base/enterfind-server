package enterfind.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;

import tools.jackson.databind.JsonNode;

import enterfind.server.dao.DataSourceDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.model.UserLevel;
import enterfind.server.scan.Treatments;
import enterfind.server.service.AuthenticationService;
import enterfind.server.service.SemanticSearchStatusService;
import enterfind.server.service.SemanticSearchStatusService.Status;

/**
 * The semantic search setup API against the test database's real pgvector. The states a working pgvector
 * can't produce are covered by {@code SemanticSearchStatusServiceTest}.
 *
 * <p>Enable really downloads the model (about 430 MB) unless this computer already has it.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class SemanticSearchSetupGraphQLIntegrationTest extends BaseDatabaseTest {

    private static final String STATUS = "query { result: semanticSearchStatus%s { status detail } }";
    private static final String ENABLE = "mutation { result: enableSemanticSearch%s { status detail } }";
    private static final String CHECK = "mutation { result: checkSemanticSearch%s { status detail } }";

    private static final String ADD_EMBEDDINGS = """
            mutation { addDataSourceTreatment(input: {
                dataSourceName: "papers", dataSourceType: LOCAL_FILESYSTEM, treatment: EMBEDDINGS
            }) { treatment } }
            """;

    @LocalServerPort
    private int port;

    @Autowired
    private AuthenticationService authenticationService;

    @Autowired
    private DataSourceDao dataSourceDao;

    @Autowired
    private TreatmentDao treatmentDao;

    @Autowired
    private SemanticSearchStatusService statusService;

    private GraphQLTestClient client;

    @BeforeEach
    void createClient() {
        client = new GraphQLTestClient(port);
        // Startup read the Enable choice before the wipe, and an earlier test may have made it.
        statusService.check();
    }

    @Test
    void anAdministratorEnablesItOnceAndItStaysEnabled() {
        assertThat(statusOf(STATUS)).isEqualTo("NOT_ENABLED");
        assertThat(statusOf(CHECK)).isEqualTo("NOT_ENABLED");

        assertThat(statusOf(ENABLE)).isIn("DOWNLOADING_MODEL", "READY");

        await().atMost(Duration.ofMinutes(10)).pollInterval(Duration.ofMillis(500)).untilAsserted(
                () -> assertThat(statusOf(STATUS)).isEqualTo("READY"));
        assertThat(statusOf(CHECK)).isEqualTo("READY");
    }

@Test
void embeddingsCanBeAddedToASourceOnlyOnceSemanticSearchIsReady() {
    LocalFileSystemDataSource source = (LocalFileSystemDataSource) dataSourceDao.create(
            new LocalFileSystemDataSource(null, "papers", "0 0 * * *", LocalDateTime.now(), null,
                    DataSourceStatus.IDLE, "/no/such/folder", null));

    assertThat(client.executeAndParse(ADD_EMBEDDINGS).path("errors").toString())
            .contains("INVALID_ARGUMENT", "An administrator hasn't enabled it");
    assertThat(treatmentDao.treatmentExists(source.id(), Treatments.EMBEDDINGS)).isFalse();
    assertThat(treatmentDao.treatmentExists(source.id(), Treatments.CONTENT)).isFalse();

    run(ENABLE, null);
    await().atMost(Duration.ofMinutes(10)).pollInterval(Duration.ofMillis(500)).untilAsserted(
            () -> assertThat(statusOf(STATUS)).isEqualTo("READY"));

    assertThat(client.executeAndParse(ADD_EMBEDDINGS)
            .path("data").path("addDataSourceTreatment").path("treatment").asString()).isEqualTo("EMBEDDINGS");
    assertThat(treatmentDao.treatmentExists(source.id(), Treatments.CONTENT)).isTrue();
}

@Test
void readersSeeTheStatusButCannotChangeIt() {
        String reader = createReaderAndLogIn();

        assertThat(run(STATUS, reader).path("data").path("result").path("status").asString())
                .isEqualTo("NOT_ENABLED");
        assertThat(run(ENABLE, reader).path("errors").toString()).contains("FORBIDDEN");
        assertThat(run(CHECK, reader).path("errors").toString()).contains("FORBIDDEN");
        assertThat(run(STATUS, null).path("errors").toString()).contains("UNAUTHORIZED");
    }

    @Test
    void readersSeeHowManyDocumentsAreStillToCome() {
        String count = "query { result: pendingDocuments%s }";
        String reader = createReaderAndLogIn();

        assertThat(run(count, reader).path("data").path("result").asInt(-1)).isZero();
        assertThat(run(count, null).path("errors").toString()).contains("UNAUTHORIZED");
    }

    /** A status missing from the schema would only fail once an instance got into that state. */
    @Test
    void theSchemaKnowsEveryStatus() {
        JsonNode values = client.executeAndParse(
                "query { __type(name: \"SemanticSearchSetupStatus\") { enumValues { name } } }")
                .path("data").path("__type").path("enumValues");

        assertThat(values.findValuesAsString("name"))
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(Status.values()).map(Enum::name).toList());
    }

    private String statusOf(String operation) {
        JsonNode response = run(operation, null);
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        JsonNode result = response.path("data").path("result");
        String status = result.path("status").asString();
        assertThat(status).as(result.toString()).isNotEqualTo("MODEL_DOWNLOAD_FAILED");
        return status;
    }

    private JsonNode run(String operation, String token) {
        return client.executeAndParse(operation.formatted(token == null ? "" : "(token: \"" + token + "\")"));
    }

    private String createReaderAndLogIn() {
        authenticationService.createUser("admin", UserLevel.ADMIN, null);
        String code = authenticationService.createUser("reader", UserLevel.READER, null).recoveryCodes().getFirst();
        JsonNode response = client.executeAndParse("""
                mutation { loginWithRecoveryCode(input: { nickname: "reader", recoveryCode: "%s" }) { token } }
                """.formatted(code));
        return response.path("data").path("loginWithRecoveryCode").path("token").asString();
    }
}
