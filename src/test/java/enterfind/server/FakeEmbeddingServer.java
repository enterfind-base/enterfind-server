package enterfind.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * An AI provider with embedding models, speaking both Ollama's protocol and OpenAI's. Texts that share
 * words get similar vectors. Chat requests are answered with "OK".
 */
public class FakeEmbeddingServer implements AutoCloseable {

    private static final JsonMapper JSON = new JsonMapper();

    public record Request(String path, String model, List<String> texts, JsonNode body, String authorization) {}

    private final HttpServer server;
    private final int port;

    public final List<Request> requests = new CopyOnWriteArrayList<>();
    /** Answer embedding requests with this HTTP status and body instead of vectors; 0 for normal. */
    public volatile int errorStatus;
    public volatile String errorBody = "{\"error\":\"trouble\"}";
    /** How many of the next embedding requests get the error; the ones after are answered normally. */
    public volatile int errorsLeft = Integer.MAX_VALUE;
    /** Texts longer than this are rejected the way Ollama does it. */
    public volatile int maxCharacters = Integer.MAX_VALUE;
    /** The length of the vectors. */
    public volatile int dimensions = 256;
    /** A model that puts every text in the same place. */
    public volatile boolean useless;
    /** Runs before an embedding request is answered. */
    public volatile Runnable during = () -> { };

    public FakeEmbeddingServer() throws IOException {
        this(0);
    }

    public FakeEmbeddingServer(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", port), 0);
        this.port = server.getAddress().getPort();
        server.createContext("/api/embed", this::embed);
        server.createContext("/v1/embeddings", this::embed);
        server.createContext("/api/chat", exchange -> answer(exchange, 200,
                "{\"model\":\"m\",\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"done\":true}"));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public int port() {
        return port;
    }

    public String url() {
        return "http://localhost:" + port;
    }

    /** All texts embedded so far, in order. */
    public List<String> texts() {
        return requests.stream().flatMap(request -> request.texts().stream()).toList();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void embed(HttpExchange exchange) throws IOException {
        JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
        JsonNode input = body.get("input");
        List<String> texts = input.isArray()
                ? IntStream.range(0, input.size()).mapToObj(i -> input.get(i).asString()).toList()
                : List.of(input.asString());
        String path = exchange.getRequestURI().getPath();
        requests.add(new Request(path, body.get("model").asString(), texts, body,
                exchange.getRequestHeaders().getFirst("Authorization")));
        during.run();
        if (errorStatus != 0 && errorsLeft > 0) {
            errorsLeft--;
            answer(exchange, errorStatus, errorBody);
        } else if (texts.stream().anyMatch(text -> text.length() > maxCharacters)) {
            answer(exchange, 400, "{\"error\":\"the input length exceeds the context length\"}");
        } else {
            answer(exchange, 200, path.startsWith("/v1") ? openAiAnswer(texts) : ollamaAnswer(texts));
        }
    }

    private String ollamaAnswer(List<String> texts) {
        ObjectNode answer = JSON.createObjectNode().put("model", "m");
        ArrayNode vectors = answer.putArray("embeddings");
        texts.forEach(text -> write(vectors.addArray(), text));
        return answer.toString();
    }

    /** In reverse order, because only the index says which is which. */
    private String openAiAnswer(List<String> texts) {
        ObjectNode answer = JSON.createObjectNode().put("object", "list").put("model", "m");
        answer.putObject("usage").put("prompt_tokens", 1).put("total_tokens", 1);
        ArrayNode data = answer.putArray("data");
        for (int i = texts.size() - 1; i >= 0; i--) {
            ObjectNode one = data.addObject().put("object", "embedding").put("index", i);
            write(one.putArray("embedding"), texts.get(i));
        }
        return answer.toString();
    }

    private void write(ArrayNode vector, String text) {
        float[] counts = new float[dimensions];
        counts[0] = 0.1f; // never all zeros
        if (!useless) {
            for (String word : text.toLowerCase(Locale.ROOT).split("\\W+")) {
                counts[1 + Math.floorMod(word.hashCode(), counts.length - 1)] += 1;
            }
        }
        for (float count : counts) {
            vector.add(count);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
