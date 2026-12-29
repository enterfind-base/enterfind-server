package enterfind.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import enterfind.server.BaseDatabaseTest;
import enterfind.server.dao.ChunkEmbeddingDao;
import enterfind.server.dao.DBAccess;
import enterfind.server.dao.QueryPerformanceEvaluator;
import enterfind.server.dao.Schema;
import enterfind.server.dao.SystemSettingsDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.scan.treatment.TextEmbeddingModel;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.service.SemanticSearchStatusService.SemanticSearchStatus;
import enterfind.server.service.SemanticSearchStatusService.Status;

/**
 * Errors from the real PostgreSQL and its driver, and the status each one leads to.
 * {@code SemanticSearchStatusServiceTest} covers all the states but simulates the errors; this class
 * shows that those simulations match what PostgreSQL does.
 */
class SemanticSearchPgvectorErrorsTest extends BaseDatabaseTest {

    @Value("${spring.datasource.url}")
    private String url;
    @Value("${spring.datasource.username}")
    private String username;
    @Value("${spring.datasource.password}")
    private String password;

    @Autowired
    private SystemSettingsDao systemSettingsDao;
    @Autowired
    private Schema schema;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private AiProviderFactory aiProviderFactory;
    @Autowired
    private TextEmbeddingModel selectedModel;
    @Autowired
    private TreatmentDao treatmentDao;

    @Test
    void aWorkingPgvectorIsRecognised() {
        ChunkEmbeddingDao dao = new ChunkEmbeddingDao(dbAccess);

        assertThat(dao.isExtensionAvailable()).isTrue();
        assertThat(dao.findExtensionVersion()).isPresent();
        assertThat(serviceWith(dao).enable().status()).isEqualTo(Status.READY);
    }

    /** The maintenance database has pgvector available but not switched on, and we may not change that. */
    @Test
    void beingRefusedPermissionNeedsAnAdministrator() {
        assumeFalse(Boolean.TRUE.equals(dbAccess.queryForObject(
                "SELECT rolsuper FROM pg_roles WHERE rolname = current_user", Boolean.class)),
                "a superuser would be allowed to");
        ChunkEmbeddingDao dao = new ChunkEmbeddingDao(connectTo(url.replaceFirst("/[^/?]+(\\?.*)?$", "/postgres")));
        SemanticSearchStatusService service = serviceWith(dao);

        assertThat(service.check().status()).isEqualTo(Status.NOT_ENABLED);
        assertThat(service.enable().status()).isEqualTo(Status.ADMINISTRATOR_NEEDED);
        assertThat(dao.findExtensionVersion()).isEmpty();
    }

    @Test
    void pgvectorOutsideTheSearchPathIsExplained() {
        String separator = url.contains("?") ? "&" : "?";
        ChunkEmbeddingDao dao = new ChunkEmbeddingDao(connectTo(url + separator + "currentSchema=pg_catalog"));

        SemanticSearchStatus status = serviceWith(dao).check();

        assertThat(status.status()).isEqualTo(Status.EXTENSION_NOT_INSTALLED);
        assertThat(status.detail()).contains("search path");
    }

    /** Loading any missing library gives the error that pgvector gives when its own library has gone. */
    @Test
    void aMissingLibraryIsNotMistakenForADatabaseOutage() {
        ChunkEmbeddingDao dao = new ChunkEmbeddingDao(dbAccess) {
            @Override
            public void runTestQuery() {
                dbAccess.execute("LOAD '$libdir/plugins/no_such_library'");
            }
        };

        SemanticSearchStatus status = serviceWith(dao).check();

        assertThat(status.status()).isEqualTo(Status.EXTENSION_NOT_INSTALLED);
        assertThat(status.detail()).contains("can no longer load it");
    }

    @Test
    void anUnreachableDatabaseIsNotMistakenForAMissingPgvector() {
        DBAccess unreachable = connectTo("jdbc:postgresql://localhost:1/none");
        ChunkEmbeddingDao dao = new ChunkEmbeddingDao(dbAccess) {
            private boolean stopped;

            @Override
            public void runTestQuery() {
                if (stopped) {
                    new ChunkEmbeddingDao(unreachable).runTestQuery();
                }
                stopped = true;
            }
        };
        SemanticSearchStatusService service = serviceWith(dao);
        assertThat(service.enable().status()).isEqualTo(Status.READY);

        assertThatThrownBy(service::check).isInstanceOf(SystemIssueException.class);

        assertThat(service.currentStatus().status()).isEqualTo(Status.READY);
    }

    private SemanticSearchStatusService serviceWith(ChunkEmbeddingDao dao) {
        return new SemanticSearchStatusService(
                dao, systemSettingsDao, schema, new FakeModelDownload(), transactionManager, aiProviderFactory,
                selectedModel, treatmentDao);
    }

    private DBAccess connectTo(String otherUrl) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(new DriverManagerDataSource(otherUrl, username, password));
        return new DBAccess(jdbcTemplate, new QueryPerformanceEvaluator(jdbcTemplate));
    }
}
