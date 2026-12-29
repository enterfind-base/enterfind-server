package enterfind.server.scan.treatment;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.util.DigestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;

import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;

import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.AiProvider;
import enterfind.server.model.ProviderEmbeddingSettings;

/**
 * Embeddings through the AI provider the AI Helper already uses. One instance stands for one set of
 * settings; {@link SelectedTextEmbeddingModel} makes a new one when they change.
 *
 * <p><b>One provider screen, not two.</b> A separate embeddings provider would duplicate the address
 * and key the operator already entered, so Settings → AI keeps a single provider pick with two model
 * fields: Chat model (AI Helper) and Embedding model (semantic search). They are different things at the
 * same provider, and either may be set without the other. There is no separate on/off switch: an empty
 * Embedding model means the built-in model. The AI Helper is a minor feature, so it accepts following
 * whatever provider was chosen for search.
 *
 * <p>Which uses the settings allow is {@link enterfind.server.model.AiCapabilityStatus}, asked once per
 * {@link enterfind.server.model.AiCapability}.
 *
 * <p><b>Settings</b>: an embedding model name and a query prefix each for Ollama and OpenAI, per provider
 * like the chat model names. Unlike those, they can't be written through the generic
 * {@code setAiSetting}, which saves any value as it stands; see
 * {@link enterfind.server.service.EmbeddingModelService}.
 *
 * <ul>
 *   <li><b>Ollama</b> and <b>OpenAI or compatible</b> (the existing base-URL setting covers LM Studio,
 *       vLLM and similar) are supported through Spring AI. Its auto-configuration is excluded in
 *       {@code EnterfindServerApplication}, so the clients are built here, as {@code AiProviderFactory}
 *       does for chat. For Ollama it is the lower-level {@code OllamaApi}, because the embedding model
 *       class hides the HTTP status.</li>
 *   <li><b>Anthropic</b> has no embeddings API: no Embedding model field is shown for it, and the
 *       built-in model is used.</li>
 *   <li>Ollama is also the GPU story. It already handles device detection, drivers and larger models,
 *       which removes most of the reason to build GPU support into Enterfind itself.</li>
 * </ul>
 *
 * <p><b>Tested before saved</b>, as {@code FaceModelProbe} does for face models: the provider must
 * answer, report a consistent dimension, and give a sensible similarity on a fixed pair of related and
 * unrelated texts. A configuration that fails is never stored. Test Connection reports chat and
 * embeddings separately, each with its reason.
 *
 * <p><b>Outages pause, they don't fail.</b> While the provider is down or rate-limiting, EMBEDDINGS
 * items stay pending, rather than burning {@code TreatmentMaxFailureCount} and ending FAILED for a
 * problem that is not the document's. Semantic searches return a typed error meanwhile; they never fall
 * back to keyword search silently. {@link enterfind.server.service.SemanticSearchStatusService} decides
 * when it is an outage, and tries the provider again by itself. A rate limit is first waited out here,
 * because a document that is given back starts again from its first chunk.
 *
 * <p><b>Query prefix: a known-models table plus an operator field.</b> Several good provider models
 * expect a fixed prefix on queries, and leaving it out raises no error: in the prototype, Qwen3-Embedding
 * 0.6B fell from .83 to .65 top-10 precision without its instruction (below the built-in Granite 107M at
 * .72), and Snowflake Arctic L v2 from .81 to .75. The save-time test cannot catch this, because the
 * vectors look normal either way. So {@link #KNOWN_QUERY_PREFIXES} pre-fills a Query prefix setting
 * when the model name matches (tag ignored), and the operator can set it for any other model. The field
 * is shown only when an embedding model is entered. The prefix
 * touches queries only, so it is not part of {@link #identity()} and changing it re-embeds nothing.
 *
 * <p><b>No native tokenizer, for any provider on any platform.</b> Text is sent as text and the
 * provider tokenizes it. Chunks still have to be sized here, and Granite's tokenizer would be the wrong
 * one for these models anyway, so {@link #countTokens} estimates in plain Java:
 *
 * <ul>
 *   <li>Count by script: about one token per Chinese, Japanese or Korean character, several characters
 *       per token for alphabetic text. Err high, and calibrate against the suggested models.</li>
 *   <li>An estimate is enough because the suggested models accept thousands of tokens and chunks aim
 *       for {@link TextChunker#TARGET_TOKENS}. Some other models stop at 512 or fewer.</li>
 *   <li><b>Never let the provider cut text silently.</b> Ollama does by default, so send
 *       {@code truncate: false}. When a chunk is rejected as too long, split it in two and retry. Each
 *       half is a chunk with its own offsets, so {@link EmbeddingsTreatmentHandler} does the splitting,
 *       not this class. It is not an outage and must not pause the queue.</li>
 *   <li>Changing the estimate moves chunk boundaries: bump {@link TextChunker#VERSION}.</li>
 * </ul>
 *
 * <p><b>Batch the requests.</b> {@link #embedChunks} sends chunks in batches, not one per request: on
 * Ollama with a mid-range GPU, 32 per request was about 2 to 3.5 times faster (Granite 278M 21 → 75
 * chunks/s, the 0.6B models 20-26 → 39-51).
 *
 * <p><b>Ollama gives the same vectors as ONNX.</b> Ollama's F16 Granite 278M and bge-m3 matched the
 * ONNX runs (per-chunk cosine at least 0.998) with identical scores, so prototype results carry over.
 * A different quantization (such as Q8_0 instead of F16) can change vectors; it shows in the model
 * tag, so it is part of the identity.
 *
 * <p><b>Coupling cost.</b> Any change of {@link #identity()} re-embeds everything, so it goes through
 * {@link enterfind.server.service.EmbeddingModelService}, which tests the model, returns the affected
 * document count and applies the change only when confirmed. The confirmation also says where document
 * text will be sent. Two traps on the settings page:
 *
 * <ul>
 *   <li><b>The provider dropdown.</b> Switching provider can change the embedding model as well, so it
 *       needs the same confirmation, and cancelling restores the old selection. No confirmation when
 *       the identity stays the same (both sides use the built-in model).</li>
 *   <li><b>Clearing the URL or API key</b> must not fall back to the built-in model; see
 *       {@code MISSING_CONNECTION} in {@link enterfind.server.model.AiCapabilityStatus}.</li>
 * </ul>
 */
public class ProviderTextEmbeddingModel implements TextEmbeddingModel {

    private static final Logger logger = LoggerFactory.getLogger(ProviderTextEmbeddingModel.class);

    /**
     * Query prefixes the model cards ask for, keyed by model name without its tag. Models listed with an
     * empty prefix are known to need none. These are the models {@code docs/semantic-search.md} suggests.
     */
    static final Map<String, String> KNOWN_QUERY_PREFIXES = Map.of(
            "qwen3-embedding",
            "Instruct: Given a web search query, retrieve relevant passages that answer the query\nQuery:",
            "snowflake-arctic-embed2", "query: ",
            "bge-m3", "");

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Long enough for a server to load the model first, and for a batch on a CPU. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(2);

    /** Waits after a rate limit double from the first: 2, 4, 8, 16 and 32 s, about a minute in all. */
    private static final Duration FIRST_WAIT = Duration.ofSeconds(2);
    private static final int MAX_WAITS = 5;

    /** The length of CHUNK_EMBEDDINGS.model_identity. */
    private static final int MAX_IDENTITY_LENGTH = 128;

    private static final int MAX_MESSAGE_LENGTH = 300;

    /**
     * How servers say that a text is longer than the model takes. There is no common error code. Ollama:
     * "the input length exceeds the context length"; OpenAI and vLLM: "maximum context length is 8192
     * tokens"; llama.cpp: "input is too large to process"; Hugging Face TEI: "must have less than 512 tokens".
     */
    private static final Pattern TOO_LONG = Pattern.compile(
            "context length|context size|input length|too large to process|too long|too many tokens|"
            + "must have less than \\d+ tokens", Pattern.CASE_INSENSITIVE);

    /** The provider asked us to slow down. Never the document's fault. */
    public static class RateLimitedException extends SystemIssueException {
        RateLimitedException(String message) {
            super(message);
        }
    }

    /** An error answer from Ollama, before it is put into words. */
    private static class ErrorAnswer extends RuntimeException {
        private final int status;

        ErrorAnswer(int status, String body) {
            super(body);
            this.status = status;
        }
    }

    private interface Client {
        List<float[]> embed(List<String> texts);
    }

    private final ProviderEmbeddingSettings settings;
    private final Duration firstWait;
    /** Created on first use, so that asking for the identity of incomplete settings works. */
    private volatile Client client;

    public ProviderTextEmbeddingModel(ProviderEmbeddingSettings settings) {
        this(settings, FIRST_WAIT);
    }

    ProviderTextEmbeddingModel(ProviderEmbeddingSettings settings, Duration firstWait) {
        this.settings = settings;
        this.firstWait = firstWait;
    }

    public ProviderEmbeddingSettings settings() {
        return settings;
    }

    /** The query prefix a model needs, as far as we know; empty for a model we don't know. */
    public static String knownQueryPrefix(String modelName) {
        String name = modelName.strip().toLowerCase(Locale.ROOT);
        name = name.substring(name.lastIndexOf('/') + 1);
        int tag = name.indexOf(':');
        return KNOWN_QUERY_PREFIXES.getOrDefault(tag < 0 ? name : name.substring(0, tag), "");
    }

    @Override
    public String identity() {
        String name = settings.modelName();
        if (settings.provider() == AiProvider.OLLAMA && !name.contains(":")) {
            name += ":latest"; // what Ollama takes it for
        }
        String prefix = settings.provider().name().toLowerCase(Locale.ROOT) + "/";
        String suffix = "/chunker-" + TextChunker.VERSION;
        if (prefix.length() + name.length() + suffix.length() > MAX_IDENTITY_LENGTH) {
            name = DigestUtils.md5DigestAsHex(name.getBytes(StandardCharsets.UTF_8));
        }
        return prefix + name + suffix;
    }

    /** Asks the provider, because only it knows. */
    @Override
    public int dimensions() {
        return embedQuery("test").length;
    }

    @Override
    public int countTokens(String text) {
        return estimateTokens(text);
    }

    /**
     * Calibrated on 2026-12-23 against what Ollama counted for the three suggested models: 28 texts in 16
     * languages, plus Markdown, Java and columns of numbers. At worst (Czech with Qwen3) the real count
     * was about a fifth higher, so a chunk of {@link TextChunker#TARGET_TOKENS} still fits in 512.
     */
    static int estimateTokens(String text) {
        double tokens = 0;
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c < 128 && Character.isLetter(c)) {
                tokens += 0.35;
            } else if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)) {
                tokens += switch (Character.UnicodeScript.of(c)) {
                    case CYRILLIC, GREEK, ARABIC, HEBREW -> 0.55;
                    // Chinese, Japanese, Korean, Thai, Indic; also digits, punctuation and accented letters.
                    default -> 1;
                };
            }
        }
        return (int) Math.ceil(tokens);
    }

    /** One request for all of them. Waits and tries again when the provider reports a rate limit. */
    @Override
    public List<float[]> embedChunks(List<String> chunks) {
        Duration wait = firstWait;
        for (int waits = 0;; waits++) {
            try {
                return embed(chunks);
            } catch (RateLimitedException e) {
                if (waits == MAX_WAITS) {
                    throw e;
                }
                logger.info("{} Trying again in {} s.", e.getMessage(), wait.toSeconds());
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                wait = wait.multipliedBy(2);
            }
        }
    }

    /** Someone is waiting for this one, so a rate limit is reported at once. */
    @Override
    public float[] embedQuery(String query) {
        return embed(List.of(settings.queryPrefix() + query)).getFirst();
    }

    private List<float[]> embed(List<String> texts) {
        if (texts.isEmpty()) {
            return List.of();
        }
        if (!settings.isComplete()) {
            throw new SystemIssueException(settings.missingDetail());
        }
        List<float[]> vectors;
        try {
            vectors = client().embed(texts);
        } catch (RuntimeException e) {
            throw describe(e);
        }
        if (vectors.size() != texts.size()) {
            throw new SystemIssueException("%s returned %d vectors for %d texts."
                    .formatted(where(), vectors.size(), texts.size()));
        }
        return vectors.stream().map(this::normalised).toList();
    }

    private float[] normalised(float[] vector) {
        double sum = 0;
        for (float value : vector) {
            sum += (double) value * value;
        }
        if (sum == 0 || !Double.isFinite(sum)) {
            throw new SystemIssueException(where() + " returned a vector without a direction.");
        }
        float length = (float) Math.sqrt(sum);
        float[] result = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            result[i] = vector[i] / length;
        }
        return result;
    }

    // ==================== The two kinds of server ====================

    private Client client() {
        Client known = client;
        if (known == null) {
            known = settings.provider() == AiProvider.OLLAMA ? ollama() : openAi();
            client = known;
        }
        return known;
    }

    private Client ollama() {
        // HTTP/1.1, because the JDK client's offer to upgrade confuses some proxies.
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build());
        requests.setReadTimeout(ANSWER_TIMEOUT);
        OllamaApi api = OllamaApi.builder()
                .baseUrl(settings.baseUrl().strip())
                .restClientBuilder(RestClient.builder().requestFactory(requests))
                .responseErrorHandler(new OllamaErrors())
                .build();
        // truncate: false, or Ollama would cut long texts without telling anyone.
        return texts -> api.embed(new OllamaApi.EmbeddingsRequest(
                settings.modelName(), texts, null, null, false, null)).embeddings();
    }

    private static class OllamaErrors implements ResponseErrorHandler {
        @Override
        public boolean hasError(ClientHttpResponse response) throws IOException {
            return response.getStatusCode().isError();
        }

        @Override
        public void handleError(java.net.URI url, org.springframework.http.HttpMethod method,
                ClientHttpResponse response) throws IOException {
            throw new ErrorAnswer(response.getStatusCode().value(),
                    new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private Client openAi() {
        OpenAiEmbeddingOptions.Builder options = OpenAiEmbeddingOptions.builder();
        options.model(settings.modelName());
        options.apiKey(settings.apiKey());
        options.maxRetries(0);
        options.timeout(ANSWER_TIMEOUT);
        // Not every compatible server knows base64, which is the library's own choice.
        options.encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT);
        if (settings.baseUrl() != null) {
            options.baseUrl(settings.baseUrl().strip());
        }
        OpenAiEmbeddingOptions built = options.build();
        OpenAiEmbeddingModel model = OpenAiEmbeddingModel.builder().options(built).build();
        return texts -> model.call(new EmbeddingRequest(texts, built)).getResults().stream()
                .sorted(Comparator.comparing(Embedding::getIndex))
                .map(Embedding::getOutput)
                .toList();
    }

    // ==================== What went wrong, in words for the operator ====================

    private String where() {
        return settings.provider().getDisplayName() + " at " + settings.host();
    }

    private RuntimeException describe(RuntimeException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            switch (cause) {
                case ErrorAnswer answer -> {
                    return describe(answer.status, answer.getMessage(), e);
                }
                case OpenAIServiceException answer -> {
                    return describe(answer.statusCode(), String.valueOf(answer.getMessage()), e);
                }
                case ResourceAccessException _, OpenAIIoException _, IOException _ -> {
                    return new SystemIssueException(where() + " isn't answering.", e);
                }
                default -> { }
            }
        }
        return new SystemIssueException(where() + " gave an answer that Enterfind doesn't understand.", e);
    }

    private RuntimeException describe(int status, String message, RuntimeException e) {
        String shortened = message.length() > MAX_MESSAGE_LENGTH
                ? message.substring(0, MAX_MESSAGE_LENGTH) + "…" : message;
        if (status == 429) {
            return new RateLimitedException(where() + " reports a rate limit: " + shortened);
        }
        if (status != 401 && status != 403 && status != 404 && TOO_LONG.matcher(message).find()) {
            return new TextTooLongException(where() + " says a text is too long: " + shortened, e);
        }
        return new SystemIssueException(switch (status) {
            case 401, 403 -> where() + " rejected the API key or doesn't allow this model.";
            case 404 -> where() + " doesn't have the model " + settings.modelName() + ", or the address is wrong.";
            default -> where() + " answered with an error (HTTP " + status + "): " + shortened;
        }, e);
    }
}
