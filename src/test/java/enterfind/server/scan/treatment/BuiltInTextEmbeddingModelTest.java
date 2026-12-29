package enterfind.server.scan.treatment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import enterfind.server.scan.treatment.BuiltInModelDownload.State;
import enterfind.server.scan.treatment.TextChunker.Chunk;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The real model against vectors made with its original PyTorch weights; see
 * {@code src/test/resources/embedding-reference}. The first run on a computer downloads the model (about
 * 430 MB) the way Enterfind does, and later runs use that copy.
 */
class BuiltInTextEmbeddingModelTest {

    private record Reference(String text, long[] ids, int fullTokens, float[] vector) {}

    private static List<Reference> references;
    private static BuiltInTextEmbeddingModel model;

    @BeforeAll
    static void downloadTheModel() throws IOException {
        references = readReferences();
        BuiltInModelDownload download = new BuiltInModelDownload();
        download.start();
        await().atMost(Duration.ofMinutes(10)).until(() -> download.status().state() != State.DOWNLOADING);
        assertThat(download.status()).as(download.status().toString())
                .extracting(BuiltInModelDownload.DownloadStatus::state).isEqualTo(State.DOWNLOADED);
        model = new BuiltInTextEmbeddingModel(download);
    }

    @AfterAll
    static void unload() {
        if (model != null) {
            model.close();
        }
    }

    @Test
    void tokensMatchTheReference() {
        for (Reference reference : references) {
            assertThat(model.inputIds(reference.text())).as(name(reference)).isEqualTo(reference.ids());
            assertThat(model.countTokens(reference.text())).as("without the two special tokens: " + name(reference))
                    .isEqualTo(reference.fullTokens() - 2);
        }
    }

    @Test
    void vectorsMatchTheReference() {
        List<float[]> vectors = model.embedChunks(references.stream().map(Reference::text).toList());

        assertThat(vectors).hasSameSizeAs(references);
        for (int i = 0; i < references.size(); i++) {
            assertSameVector(vectors.get(i), references.get(i));
        }
        assertThat(model.dimensions()).isEqualTo(references.getFirst().vector().length);
    }

    @Test
    void aQueryIsEmbeddedLikeAChunkWhileIndexingRuns() {
        List<String> texts = references.stream().map(Reference::text).toList();
        CompletableFuture<List<float[]>> indexing = CompletableFuture.supplyAsync(() -> {
            List<float[]> all = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                all.addAll(model.embedChunks(texts));
            }
            return all;
        });

        int answeredMeanwhile = 0;
        for (int i = 0; !indexing.isDone(); i++) {
            Reference reference = references.get(i % 10);
            assertSameVector(model.embedQuery(reference.text()), reference);
            answeredMeanwhile += indexing.isDone() ? 0 : 1;
        }

        assertThat(answeredMeanwhile).isPositive();
        List<float[]> vectors = indexing.join();
        for (int i = 0; i < vectors.size(); i++) {
            assertSameVector(vectors.get(i), references.get(i % references.size()));
        }
    }

    @Test
    void itFindsAGermanHotelInvoiceByAnEnglishDescription() {
        float[] query = model.embedQuery("overnight stay in Hamburg");
        List<float[]> documents = model.embedChunks(List.of(
                "Hotel Alster, Hamburg. Rechnung Nr. 4711. Übernachtung mit Frühstück, 2 Nächte.",
                "Recibo de gasolina, estación de servicio Repsol, 40 litros de diésel",
                "The quarterly maintenance report covers pumps, valves and pressure tests."));

        assertThat(cosine(query, documents.get(0)))
                .isGreaterThan(cosine(query, documents.get(1)))
                .isGreaterThan(cosine(query, documents.get(2)));
    }

    /** The chunker adds up counts of parts. The whole chunk must still fit, or its end would be ignored. */
    @Test
    void everyChunkFitsInTheModel() {
        String everything = references.stream().map(Reference::text).collect(Collectors.joining("\n\n"));
        String oneParagraph = references.stream().map(Reference::text).collect(Collectors.joining(" "));
        String numbers = IntStream.range(0, 3_000).mapToObj(i -> i * 7919 + ",00 €").collect(Collectors.joining("\t"));
        String noSpaces = "aGVsbG8gd29ybGQK/+9".repeat(500);

        for (String text : List.of(everything, oneParagraph, numbers, noSpaces)) {
            List<Chunk> chunks = TextChunker.chunk(text, 1_000, model::countTokens).chunks();
            assertThat(chunks).hasSizeGreaterThan(1).allSatisfy(chunk ->
                    assertThat(model.countTokens(chunk.text())).isBetween(1, BuiltInTextEmbeddingModel.MAX_INPUT_TOKENS - 2));
        }
    }

    @Test
    void itUnloadsWhenIdleAndLoadsAgain() {
        BuiltInTextEmbeddingModel own = new BuiltInTextEmbeddingModel(new BuiltInModelDownload());
        try {
            assertThat(own.isLoaded()).as("not before it is needed").isFalse();
            own.identity();
            own.dimensions();
            own.closeIfIdle();
            assertThat(own.isLoaded()).isFalse();

            own.embedQuery("hello");
            own.closeIfIdle();
            assertThat(own.isLoaded()).as("just used").isTrue();

            own.setIdleTimeoutMsForTest(-1);
            own.closeIfIdle();
            assertThat(own.isLoaded()).isFalse();

            assertSameVector(own.embedQuery(references.getFirst().text()), references.getFirst());
        } finally {
            own.close();
        }
    }

    @Test
    void unloadingWaitsForCallsInProgress() {
        BuiltInTextEmbeddingModel own = new BuiltInTextEmbeddingModel(new BuiltInModelDownload());
        try {
            own.embedQuery("hello");
            List<CompletableFuture<Void>> callers = IntStream.range(0, 3).mapToObj(n -> CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 20; i++) {
                    assertSameVector(own.embedQuery(references.get(n).text()), references.get(n));
                }
            })).toList();
            for (int i = 0; i < 3; i++) {
                own.close();
            }
            callers.forEach(CompletableFuture::join);
        } finally {
            own.close();
        }
    }

    @Test
    void withoutItsFilesItFailsInsteadOfDownloading() {
        BuiltInModelDownload missing = new BuiltInModelDownload(
                new BuiltInModelDownload.PinnedFile("http://127.0.0.1:1/model.onnx", "not-here", "model.onnx"),
                new BuiltInModelDownload.PinnedFile("http://127.0.0.1:1/tokenizer.json", "not-here", "tokenizer.json"),
                Optional::empty);

        assertThatThrownBy(() -> new BuiltInTextEmbeddingModel(missing).embedQuery("hello"))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("The built-in embedding model can't be used: MISSING");
        assertThat(missing.status().state()).isEqualTo(State.MISSING);
    }

    @Test
    void theIdentityNamesTheModelAndTheChunker() {
        assertThat(model.identity())
                .contains(BuiltInTextEmbeddingModel.MODEL_FILE.sha256())
                .endsWith("chunker-" + TextChunker.VERSION)
                .hasSizeLessThanOrEqualTo(128);
    }

    // ==================== Helpers ====================

    private static void assertSameVector(float[] actual, Reference reference) {
        assertThat(actual).as(name(reference)).hasSameSizeAs(reference.vector());
        for (int i = 0; i < actual.length; i++) {
            assertThat(actual[i]).as(name(reference)).isCloseTo(reference.vector()[i], within(1e-5f));
        }
    }

    private static double cosine(float[] a, float[] b) {
        return IntStream.range(0, a.length).mapToDouble(i -> (double) a[i] * b[i]).sum();
    }

    private static String name(Reference reference) {
        return "'" + reference.text().substring(0, Math.min(30, reference.text().length())) + "'";
    }

    private static List<Reference> readReferences() throws IOException {
        try (InputStream in = BuiltInTextEmbeddingModelTest.class
                .getResourceAsStream("/embedding-reference/granite-107m-multilingual.json")) {
            List<Reference> all = new ArrayList<>();
            for (JsonNode node : new ObjectMapper().readTree(in)) {
                JsonNode vector = node.path("vector");
                float[] values = new float[vector.size()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = (float) vector.get(i).asDouble();
                }
                all.add(new Reference(node.path("text").asString(),
                        node.path("ids").valueStream().mapToLong(JsonNode::asLong).toArray(),
                        node.path("fullTokens").asInt(), values));
            }
            return all;
        }
    }
}
