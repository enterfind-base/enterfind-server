package enterfind.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import tools.jackson.databind.JsonNode;

import enterfind.server.dao.ChunkEmbeddingDao;
import enterfind.server.dao.DBAccess;

/**
 * The whole application on a PostgreSQL without pgvector, as every installation from before semantic
 * search has it: it starts, keyword search works, and only semantic search is unavailable.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class StartupWithoutPgvectorIntegrationTest extends BaseDatabaseTest {

    @TestConfiguration
    static class WithoutPgvector {
        @Bean
        @Primary
        ChunkEmbeddingDao chunkEmbeddingDaoWithoutPgvector(DBAccess dbAccess) {
            // Left by other tests, and impossible on such a server. Later contexts create it again.
            dbAccess.execute("DROP TABLE IF EXISTS chunk_embeddings");
            return new ChunkEmbeddingDao(dbAccess) {
                @Override
                public Optional<String> findExtensionVersion() {
                    return Optional.empty();
                }

                @Override
                public boolean isExtensionAvailable() {
                    return false;
                }
            };
        }
    }

    @LocalServerPort
    private int port;

    private GraphQLTestClient client;

    @BeforeEach
    void createClient() {
        client = new GraphQLTestClient(port);
    }

    @Test
    void keywordSearchWorksAndTheTableIsNotCreated() {
        dbAccess.update("""
                INSERT INTO data_sources (id, name, cron_pattern, type, config)
                VALUES ('NOVEC', 'no pgvector', '0 0 * * *', 'LOCAL_FILESYSTEM', '{"localPath":"/test"}'::jsonb)
                """);
        dbAccess.update("""
                INSERT INTO items (id, datasource_id, name, size_bytes, date_scanned)
                VALUES ('NOVEC1', 'NOVEC', 'invoice.txt', 0, NOW())
                """);

        JsonNode response = client.executeAndParse("query { search(name: \"invoice\") { items { name } } }");

        assertThat(response.path("data").path("search").path("items").findValuesAsString("name"))
                .as(response.toString()).containsExactly("invoice.txt");
        assertThat(dbAccess.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_name = 'chunk_embeddings'",
                Integer.class)).isZero();
    }

    @Test
    void theStatusExplainsWhyAndEnablingChangesNothing() {
        String notInstalled = "{\"status\":\"EXTENSION_NOT_INSTALLED\","
                + "\"detail\":\"The pgvector extension isn't installed on the PostgreSQL server.\"}";

        assertThat(run("query { result: semanticSearchStatus { status detail } }")).isEqualTo(notInstalled);
        assertThat(run("mutation { result: enableSemanticSearch { status detail } }")).isEqualTo(notInstalled);
        assertThat(run("mutation { result: checkSemanticSearch { status detail } }")).isEqualTo(notInstalled);
    }

    private String run(String operation) {
        return client.executeAndParse(operation).path("data").path("result").toString();
    }
}
