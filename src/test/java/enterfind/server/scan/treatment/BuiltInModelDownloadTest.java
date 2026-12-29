package enterfind.server.scan.treatment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.google.common.hash.Hashing;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import enterfind.server.TestFileUtils;
import ai.djl.engine.EngineException;
import enterfind.server.scan.treatment.BuiltInModelDownload.DownloadStatus;
import enterfind.server.scan.treatment.BuiltInModelDownload.PinnedFile;
import enterfind.server.scan.treatment.BuiltInModelDownload.State;

/**
 * Downloading in the background, against a local server with small files. The real files are downloaded
 * by {@link BuiltInTextEmbeddingModelTest}.
 */
class BuiltInModelDownloadTest {

    private final byte[] modelBytes = randomBytes(300_000);
    private final byte[] tokenizerBytes = randomBytes(100_000);
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final Map<String, Integer> errors = new ConcurrentHashMap<>();
    /** Holds the model back after its first half until released. */
    private final CountDownLatch secondHalf = new CountDownLatch(1);

    private HttpServer server;
    private PinnedFile model;
    private PinnedFile tokenizer;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/model.onnx", exchange -> serve(exchange, modelBytes, secondHalf));
        server.createContext("/tokenizer.json", exchange -> serve(exchange, tokenizerBytes, null));
        server.start();
        model = pinned("model.onnx", modelBytes);
        tokenizer = pinned("tokenizer.json", tokenizerBytes);
    }

    @AfterEach
    void cleanUp() throws IOException {
        secondHalf.countDown();
        server.stop(0);
        for (PinnedFile file : List.of(model, tokenizer)) {
            var dir = TreatmentUtils.MODEL_CACHE_DIR.resolve(file.sha256());
            if (Files.exists(dir)) {
                TestFileUtils.deleteDirectoryRecursively(dir);
            }
        }
    }

    @Test
    void itDownloadsInTheBackground() {
        BuiltInModelDownload download = download();
        assertThat(download.status().state()).isEqualTo(State.MISSING);

        download.start();

        await().untilAsserted(() -> assertThat(requests).contains("/model.onnx"));
        assertThat(download.status().state()).isEqualTo(State.DOWNLOADING);
        assertThatThrownBy(download::modelDirectory).isInstanceOf(IllegalStateException.class);

        download.start();
        secondHalf.countDown();
        awaitState(download, State.DOWNLOADED);

        assertThat(requests).as("a second start joins the first").hasSize(2);
        assertThat(download.modelDirectory().resolve("model.onnx")).hasBinaryContent(modelBytes);
        assertThat(download.tokenizerFile()).hasBinaryContent(tokenizerBytes);
    }

    @Test
    void aSecondStartOfEnterfindMakesNoRequest() {
        secondHalf.countDown();
        BuiltInModelDownload first = download();
        first.start();
        awaitState(first, State.DOWNLOADED);
        requests.clear();

        BuiltInModelDownload second = download();
        second.start();

        assertThat(second.status().state()).isEqualTo(State.DOWNLOADED);
        assertThat(second.modelDirectory()).exists();
        assertThat(requests).isEmpty();
    }

    @Test
    void aFailureSaysWhyAndARetryFetchesOnlyWhatIsMissing() {
        secondHalf.countDown();
        errors.put("/model.onnx", 503);
        BuiltInModelDownload download = download();

        download.start();
        awaitState(download, State.FAILED);

        assertThat(download.status().error()).contains("503");
        assertThatThrownBy(download::tokenizerFile).isInstanceOf(IllegalStateException.class);

        errors.clear();
        download.start();
        awaitState(download, State.DOWNLOADED);

        assertThat(requests).containsExactly("/tokenizer.json", "/model.onnx", "/model.onnx");
    }

    @Test
    void aFileThatIsNotThePinnedOneIsNeverUsed() throws IOException {
        secondHalf.countDown();
        byte[] expected = randomBytes(300_000);
        model = pinned("model.onnx", expected);
        BuiltInModelDownload download = download();

        download.start();
        awaitState(download, State.FAILED);

        assertThat(download.status().error()).contains("expected sha256 " + model.sha256());
        assertThat(TreatmentUtils.isFileCachedByHash(sha256(modelBytes), "model.onnx"))
                .as("a wrong file isn't kept either").isFalse();
    }

    @Test
    void anUnknownHostIsExplained() {
        tokenizer = new PinnedFile("http://no-such-host.invalid/tokenizer.json",
                tokenizer.sha256(), "tokenizer.json");
        BuiltInModelDownload download = download();

        download.start();
        awaitState(download, State.FAILED);

        assertThat(download.status().error()).isEqualTo("The address no-such-host.invalid couldn't be found.");
    }

    @Test
    void anUnsupportedComputerNeverDownloads() {
        BuiltInModelDownload download = new BuiltInModelDownload(model, tokenizer, () -> Optional.of("Too old."));

        download.start();

        assertThat(download.status()).isEqualTo(new DownloadStatus(State.UNSUPPORTED, "Too old."));
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "Linux,      amd64,   true",
            "Linux,      aarch64, true",
            "Linux,      arm,     false",
            "Mac OS X,   aarch64, true",
            "Mac OS X,   x86_64,  false",
            "Windows 11, amd64,   true",
            "Windows 11, aarch64, false",
            "FreeBSD,    amd64,   false",
    })
    void supportIsDecidedByName(String os, String arch, boolean supported) {
        assertThat(BuiltInModelDownload.isSupportedPlatform(os, arch)).isEqualTo(supported);
    }

    @ParameterizedTest
    @CsvSource({
            "2.34,   true",
            "2.39,   true",
            "2.100,  true",
            "3.0,    true",
            "2.34.9, true",
            "2.33,   false",
            "2.31,   false",
            "2.4,    false",
    })
    void linuxNeedsANewEnoughGlibc(String version, boolean supported) {
        Optional<String> reason = BuiltInModelDownload.whyUnsupported("Linux", "amd64", () -> Optional.of(version));

        assertThat(reason.isEmpty()).isEqualTo(supported);
        reason.ifPresent(it -> assertThat(it).contains("glibc 2.34 or newer", "this computer has glibc " + version));
    }

    @Test
    void linuxWithoutGlibcIsUnsupported() {
        assertThat(BuiltInModelDownload.whyUnsupported("Linux", "aarch64", Optional::empty)).get().asString()
                .contains("glibc 2.34 or newer", "a different C library");
    }

    @Test
    void aGlibcVersionThatCannotBeFoundOutRulesNothingOut() {
        assertThat(BuiltInModelDownload.whyUnsupported("Linux", "amd64", () -> {
            throw new IllegalStateException("native access is off");
        })).isEmpty();
        assertThat(BuiltInModelDownload.whyUnsupported("Linux", "amd64", () -> Optional.of("unknown"))).isEmpty();
    }

    @Test
    void glibcIsAskedForOnlyOnLinux() {
        assertThat(BuiltInModelDownload.whyUnsupported("Mac OS X", "aarch64", () -> {
            throw new AssertionError("asked");
        })).isEmpty();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void theVersionOfThisComputerCanBeRead() {
        assertThat(Glibc.version()).get().asString().matches("2\\.\\d+.*");
    }

    @Test
    void aTokenizerLibraryThatDoesNotLoadMakesTheModelUnsupported() {
        assertUnsupportedAfter(new UnsatisfiedLinkError("version `GLIBC_2.99' not found"), "`GLIBC_2.99' not found");
    }

    @Test
    void soDoesOneThatDjlCouldNotUnpack() {
        assertUnsupportedAfter(new EngineException("Failed to load", new IllegalStateException("read-only folder")),
                "read-only folder");
    }

    @Test
    void anErrorWithoutAMessageIsNamed() {
        assertUnsupportedAfter(new NoClassDefFoundError(), "NoClassDefFoundError");
    }

    private void assertUnsupportedAfter(Throwable failure, String reason) {
        BuiltInModelDownload download = download();
        secondHalf.countDown();
        download.start();
        awaitState(download, State.DOWNLOADED);
        AtomicInteger attempts = new AtomicInteger();
        BuiltInTextEmbeddingModel embeddingModel = new BuiltInTextEmbeddingModel(download, () -> {
            attempts.incrementAndGet();
            if (failure instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) failure;
        });

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> embeddingModel.embedQuery("text")).isInstanceOf(IllegalStateException.class);
        }

        assertThat(attempts).as("not tried again").hasValue(1);
        assertThat(download.status().state()).isEqualTo(State.UNSUPPORTED);
        assertThat(download.status().error()).contains(reason, "restart Enterfind");
    }

    // ==================== Helpers ====================

    private BuiltInModelDownload download() {
        return new BuiltInModelDownload(model, tokenizer, Optional::empty);
    }

    private static void awaitState(BuiltInModelDownload download, State state) {
        await().untilAsserted(() -> assertThat(download.status().state()).isEqualTo(state));
    }

    private void serve(HttpExchange exchange, byte[] body, CountDownLatch gate) throws IOException {
        String path = exchange.getRequestURI().getPath();
        requests.add(path);
        try (exchange) {
            if (errors.containsKey(path)) {
                exchange.sendResponseHeaders(errors.get(path), -1);
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body, 0, body.length / 2);
                out.flush();
                if (gate != null) {
                    gate.await();
                }
                out.write(body, body.length / 2, body.length - body.length / 2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private PinnedFile pinned(String name, byte[] content) {
        return new PinnedFile("http://127.0.0.1:" + server.getAddress().getPort() + "/" + name,
                sha256(content), name);
    }

    private static String sha256(byte[] content) {
        return Hashing.sha256().hashBytes(content).toString();
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        ThreadLocalRandom.current().nextBytes(bytes);
        return bytes;
    }
}
