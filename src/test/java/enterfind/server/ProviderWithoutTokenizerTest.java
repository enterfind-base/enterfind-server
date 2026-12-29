package enterfind.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import enterfind.server.dao.SystemSettingsDao;
import enterfind.server.model.AiSettingName;

/**
 * An AI provider has to work on computers that the tokenizer library has no build for. So this runs a
 * whole second server without that library, from scanning files to a search result.
 */
class ProviderWithoutTokenizerTest extends BaseDatabaseTest {

    @Autowired
    private SystemSettingsDao systemSettingsDao;

    @TempDir
    private Path folder;

    /** Left enabled, the next test class would start up enabled, and download the real model. */
    @AfterEach
    void disableSemanticSearch() {
        dbAccess.update("DELETE FROM SYSTEM_SETTINGS");
    }

    @Test
    void fromFilesToSearchResults() throws Exception {
        Path files = Files.createDirectory(folder.resolve("files"));
        Files.writeString(files.resolve("hotel.txt"), "Two nights in a hotel room in Hamburg");
        Files.writeString(files.resolve("pumps.txt"), "Pressure valves of the pumps");
        List<String> all = List.of(System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path")).split(File.pathSeparator));
        List<String> classpath = all.stream().filter(entry -> !entry.contains("tokenizers")).toList();
        assertThat(classpath).as("the library was there to leave out").hasSizeLessThan(all.size());

        try (FakeEmbeddingServer provider = new FakeEmbeddingServer()) {
            systemSettingsDao.setSetting("SemanticSearchEnabled", "true");
            systemSettingsDao.setSetting(AiSettingName.AI_PROVIDER, "OLLAMA");
            systemSettingsDao.setSetting(AiSettingName.OLLAMA_API_URL, provider.url());
            systemSettingsDao.setSetting(AiSettingName.OLLAMA_EMBEDDING_MODEL_NAME, "bge-m3");

            int port;
            try (ServerSocket free = new ServerSocket(0)) {
                port = free.getLocalPort();
            }
            Path log = folder.resolve("server.log");
            Process server = new ProcessBuilder(Stream.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx1g",
                    "-cp", String.join(File.pathSeparator, classpath),
                    "enterfind.server.EnterfindServerApplication", "--server.port=" + port).toList())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                GraphQLTestClient client = new GraphQLTestClient(port);
                await("the server to start", log, server, () -> status(client).contains("READY"));

                String source = "name: \"files\", type: LOCAL_FILESYSTEM";
                client.executeAndGetData("mutation { createLocalFileSystemDataSource(input: { name: \"files\", "
                        + "cronPattern: \"0 0 1 1 *\", localPath: \"" + files + "\" }) { name } }");
                client.executeAndGetData("mutation { addDataSourceTreatment(input: { dataSourceName: \"files\", "
                        + "dataSourceType: LOCAL_FILESYSTEM, treatment: EMBEDDINGS }) { treatment } }");
                client.executeAndGetData("mutation { scanDataSource(" + source + ") { name } }");
                await("both documents", log, server, () -> client.executeAndGetData("{ dataSourceStats(" + source
                        + ") { semanticSearchDocuments { done } } }").toString().contains("\"done\":2"));

                String found = client.executeAndGetData("{ search(searchString: \"hotel\", searchMode: SEMANTIC, "
                        + "howmany: 1) { items { name matchedChunk } } }").toString();
                assertThat(found).contains("hotel.txt", "Two nights");
            } finally {
                server.destroy();
                if (!server.waitFor(20, TimeUnit.SECONDS)) {
                    server.destroyForcibly().waitFor();
                }
            }
        }
    }

    private static String status(GraphQLTestClient client) {
        try {
            return client.executeAndGetData("{ semanticSearchStatus { status } }").toString();
        } catch (RuntimeException e) {
            return "not there yet";
        }
    }

    private static void await(String what, Path log, Process server, BooleanSupplier done) throws Exception {
        for (int i = 0; i < 300; i++) {
            if (done.getAsBoolean()) {
                return;
            }
            if (!server.isAlive()) {
                break;
            }
            Thread.sleep(200);
        }
        String output = Files.readString(log);
        throw new AssertionError("Waited in vain for " + what + ". The server's log ends with:\n"
                + output.substring(Math.max(0, output.length() - 5000)));
    }
}
