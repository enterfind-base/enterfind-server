package enterfind.server.scan.treatment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import enterfind.server.FakeEmbeddingServer;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.AiProvider;
import enterfind.server.model.ProviderEmbeddingSettings;
import enterfind.server.scan.treatment.ProviderTextEmbeddingModel.RateLimitedException;
import enterfind.server.scan.treatment.TextEmbeddingModel.TextTooLongException;

/** Requests, answers and errors of both kinds of provider, against a fake one. */
class ProviderTextEmbeddingModelTest {

    private static final String KEY = "secret-key";

    private FakeEmbeddingServer server;

    @BeforeEach
    void start() throws IOException {
        server = new FakeEmbeddingServer();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private ProviderTextEmbeddingModel model(AiProvider provider, String prefix) {
        return new ProviderTextEmbeddingModel(new ProviderEmbeddingSettings(provider,
                provider == AiProvider.OLLAMA ? server.url() : server.url() + "/v1", KEY, "some-model", prefix),
                Duration.ofMillis(1));
    }

    @ParameterizedTest
    @EnumSource(names = {"OLLAMA", "OPENAI"})
    void aBatchIsOneRequestAndKeepsItsOrder(AiProvider provider) {
        ProviderTextEmbeddingModel model = model(provider, "");
        List<float[]> together = model.embedChunks(List.of("red apple", "green pear", "blue plum"));

        assertThat(server.requests).hasSize(1);
        assertThat(server.requests.getFirst().model()).isEqualTo("some-model");
        assertThat(together).hasSize(3);
        assertThat(together.get(0)).isEqualTo(model.embedChunks(List.of("red apple")).getFirst());
        assertThat(together.get(2)).isEqualTo(model.embedChunks(List.of("blue plum")).getFirst());
        double length = 0;
        for (float value : together.get(0)) {
            length += value * value;
        }
        assertThat(length).isCloseTo(1, within(1e-5));
    }

    @ParameterizedTest
    @EnumSource(names = {"OLLAMA", "OPENAI"})
    void thePrefixGoesBeforeQueriesOnlyExactlyAsItIs(AiProvider provider) {
        ProviderTextEmbeddingModel model = model(provider, "Instruct: find\nQuery: ");
        model.embedQuery("hotel");
        model.embedChunks(List.of("hotel"));

        assertThat(server.texts()).containsExactly("Instruct: find\nQuery: hotel", "hotel");
    }

    @Test
    void ollamaMustNotCutTextsSilently() {
        model(AiProvider.OLLAMA, "").embedChunks(List.of("text"));

        assertThat(server.requests.getFirst().body().get("truncate").asBoolean(true)).isFalse();
    }

    @Test
    void openAiGetsTheKey() {
        model(AiProvider.OPENAI, "").embedChunks(List.of("text"));

        assertThat(server.requests.getFirst().authorization()).isEqualTo("Bearer " + KEY);
    }

    // ==================== Errors ====================

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "400 | the input length exceeds the context length",
        "400 | This model's maximum context length is 512 tokens, however you requested 600 tokens",
        "500 | input is too large to process. increase the physical batch size",
        "413 | Input validation error: `inputs` must have less than 512 tokens. Given: 600",
    })
    void everyKindOfServerCanSayThatATextIsTooLong(int status, String message) {
        server.errorStatus = status;
        server.errorBody = "{\"error\":{\"message\":\"" + message + "\"}}";

        for (AiProvider provider : List.of(AiProvider.OLLAMA, AiProvider.OPENAI)) {
            assertThatThrownBy(() -> model(provider, "").embedChunks(List.of("text")))
                    .as(provider.name()).isInstanceOf(TextTooLongException.class);
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"OLLAMA", "OPENAI"})
    void aRateLimitIsWaitedOutForDocumentsButNotForQueries(AiProvider provider) {
        ProviderTextEmbeddingModel model = model(provider, "");
        server.errorStatus = 429;
        server.errorsLeft = 3;
        assertThat(model.embedChunks(List.of("text"))).hasSize(1);
        assertThat(server.requests).hasSize(4);

        server.errorsLeft = Integer.MAX_VALUE;
        assertThatThrownBy(() -> model.embedChunks(List.of("text"))).isInstanceOf(RateLimitedException.class);
        assertThat(server.requests).as("it gives up in the end").hasSize(4 + 6);

        assertThatThrownBy(() -> model.embedQuery("hotel")).isInstanceOf(RateLimitedException.class);
        assertThat(server.requests).as("someone is waiting").hasSize(4 + 6 + 1);
    }

    @ParameterizedTest
    @CsvSource({
        "401, rejected the API key",
        "403, rejected the API key",
        "404, doesn't have the model some-model",
        "500, answered with an error (HTTP 500)",
    })
    void errorsAreExplainedWithoutTheKey(int status, String explanation) {
        server.errorStatus = status;

        for (AiProvider provider : List.of(AiProvider.OLLAMA, AiProvider.OPENAI)) {
            assertThatThrownBy(() -> model(provider, "").embedQuery("hotel"))
                    .isInstanceOf(SystemIssueException.class)
                    .hasMessageContaining(explanation)
                    .hasMessageContaining(provider.getDisplayName() + " at localhost")
                    .hasMessageNotContaining(KEY);
        }
        assertThat(model(AiProvider.OPENAI, "").settings().toString()).doesNotContain(KEY);
    }

    @ParameterizedTest
    @EnumSource(names = {"OLLAMA", "OPENAI"})
    void aStoppedServerIsNotAnswering(AiProvider provider) {
        ProviderTextEmbeddingModel model = model(provider, "");
        server.close();

        assertThatThrownBy(() -> model.embedQuery("hotel"))
                .isInstanceOf(SystemIssueException.class).hasMessageContaining("isn't answering");
    }

    @Test
    void withoutAnAddressItSaysSo() {
        ProviderTextEmbeddingModel model = new ProviderTextEmbeddingModel(
                new ProviderEmbeddingSettings(AiProvider.OLLAMA, null, null, "bge-m3", ""));

        assertThat(model.identity()).contains("bge-m3");
        assertThatThrownBy(() -> model.embedQuery("hotel")).hasMessageContaining("address is missing");
    }

    // ==================== Identity and prefixes ====================

    @Test
    void onlyProviderAndModelNameMakeTheIdentity() {
        String identity = identity(AiProvider.OLLAMA, "http://a", "bge-m3", "");

        assertThat(identity(AiProvider.OLLAMA, "http://b", "bge-m3", "query: ")).isEqualTo(identity);
        assertThat(identity(AiProvider.OLLAMA, "http://a", "bge-m3:latest", "")).isEqualTo(identity);
        assertThat(identity(AiProvider.OLLAMA, "http://a", "bge-m3:567m", "")).isNotEqualTo(identity);
        assertThat(identity(AiProvider.OPENAI, "http://a", "bge-m3:latest", "")).isNotEqualTo(identity);
        assertThat(identity).endsWith("/chunker-" + TextChunker.VERSION);
    }

    @Test
    void aVeryLongNameStillFitsTheColumn() {
        String name = "x".repeat(200);
        assertThat(identity(AiProvider.OPENAI, null, name, "")).hasSizeLessThanOrEqualTo(128)
                .isNotEqualTo(identity(AiProvider.OPENAI, null, name + "y", ""));
    }

    private static String identity(AiProvider provider, String url, String name, String prefix) {
        return new ProviderTextEmbeddingModel(new ProviderEmbeddingSettings(provider, url, null, name, prefix))
                .identity();
    }

    @Test
    void knownModelsGetTheirPrefixWhateverTheTag() {
        assertThat(ProviderTextEmbeddingModel.knownQueryPrefix("qwen3-embedding:0.6b"))
                .startsWith("Instruct:").endsWith("\nQuery:");
        assertThat(ProviderTextEmbeddingModel.knownQueryPrefix("snowflake-arctic-embed2")).isEqualTo("query: ");
        assertThat(ProviderTextEmbeddingModel.knownQueryPrefix("someone/Snowflake-Arctic-Embed2:latest"))
                .isEqualTo("query: ");
        assertThat(ProviderTextEmbeddingModel.knownQueryPrefix("bge-m3")).isEmpty();
        assertThat(ProviderTextEmbeddingModel.knownQueryPrefix("text-embedding-3-small")).isEmpty();
    }

    // ==================== The token estimate ====================

    /** Real counts are the highest that Ollama reported for the three suggested models on 2026-12-23. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "156 | 5 | 本季度的维护报告涵盖三号工厂的水泵、阀门和压力测试。所有设备运行正常，但建议在下个月更换两个阀门。",
        "156 | 5 | 東京のホテルに二泊しました。朝食付きのシングルルームで、料金は税込みで二万円でした。",
        "156 | 5 | 함부르크의 호텔에서 이틀 밤을 묵었습니다. 아침 식사가 포함된 싱글룸이었습니다.",
        "167 | 5 | أقمنا ليلتين في فندق في هامبورغ، وكانت الغرفة المفردة تشمل وجبة الإفطار.",
        "148 | 5 | Мы провели две ночи в гостинице в Гамбурге, завтрак был включён в стоимость номера.",
        "138 | 4 | Sehr geehrte Damen und Herren, anbei erhalten Sie die Rechnung für zwei Übernachtungen einschließlich Frühstück und Kurtaxe.",
        "194 | 4 | Nejzajímavější příspěvky čtvrtletní zprávy popisují údržbu čerpadel, ventilů a tlakové zkoušky.",
        "302 | 5 | हम हैम्बर्ग के एक होटल में दो रात रुके, कमरे में नाश्ता शामिल था।",
        "511 | 6 | 4711 178,00 184.50 2026-12-23 17:48:33 0049 40 123456789 IBAN DE89 3704 0044 0532 0130 00",
    })
    void aFullChunkByTheEstimateStaysWithin512RealTokens(int real, int repeats, String text) {
        int estimate = ProviderTextEmbeddingModel.estimateTokens((text + " ").repeat(repeats));

        assertThat(estimate * 512.0 / TextChunker.TARGET_TOKENS).isGreaterThanOrEqualTo(real);
        assertThat(estimate).as("nor far too small chunks").isLessThan(real * 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\n\u00a0"})
    void spaceCostsNothing(String text) {
        assertThat(ProviderTextEmbeddingModel.estimateTokens(text)).isZero();
    }
}
