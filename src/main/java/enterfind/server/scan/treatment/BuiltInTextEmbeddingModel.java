package enterfind.server.scan.treatment;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Fallback;
import org.springframework.stereotype.Component;

import com.google.common.base.Throwables;

import ai.djl.Device;
import ai.djl.engine.EngineException;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.djl.huggingface.tokenizers.jni.LibUtils;
import ai.djl.inference.Predictor;
import ai.djl.ndarray.NDArray;
import ai.djl.ndarray.NDList;
import ai.djl.ndarray.types.Shape;
import ai.djl.repository.zoo.Criteria;
import ai.djl.repository.zoo.ModelZoo;
import ai.djl.repository.zoo.ZooModel;
import ai.djl.translate.Batchifier;
import ai.djl.translate.Translator;
import ai.djl.translate.TranslatorContext;
import enterfind.server.scan.treatment.BuiltInModelDownload.PinnedFile;
import jakarta.annotation.PreDestroy;

/**
 * The built-in embedding model: IBM's
 * <b>granite-embedding-107m-multilingual</b>, run with ONNX Runtime on the CPU.
 *
 * <h2>Why this model</h2>
 *
 * <p>Requirements, in order: a licence safe for commercial use, the big European languages as well as
 * English, and fast enough on a CPU-only NAS. A smaller model that leans towards English was explicitly
 * acceptable for this first release; users who need more use their AI provider.
 *
 * <p><b>Licence.</b> Apache 2.0, and IBM's model card says the training data excludes MS MARCO
 * "due to its non-commercial license, while other open-source models train on this dataset". The same
 * rule as the face models applies: a permissive licence on weights is a claim to check, because the
 * training data can restrict them. MIT-licensed alternatives (multilingual-e5, bge-m3) are believed to
 * train on MS MARCO, which leaves their commercial status arguable. Ruled out: embeddinggemma (Gemma
 * terms, gated download) and jina-embeddings-v3 (CC BY-NC).
 *
 * <p><b>Measurements</b> (December 2026 prototype, scripts not kept). 737 multilingual receipts from the
 * demo server, 77 queries in 9 languages, scored by whether the top 10 came from the receipt category
 * the query described. Throughput on a 10-core aarch64 devcontainer:
 *
 * <pre>
 *                                 top-10 precision   chunks/s   download
 * granite-embedding-107m (this)        0.72            15.5      428 MB
 * multilingual-e5-small                0.61            17        470 MB
 * snowflake-arctic-embed-m-v2 int8     0.78             4.6      311 MB
 * granite-embedding-278m               0.75             2.5      1.1 GB
 * bge-m3                               0.77             1.1      2.3 GB
 * </pre>
 *
 * <p>Granite 107M's lead over E5-small held across resampling of queries (about +0.05 to +0.18). Its
 * weak spot is languages outside its 12 supported ones: Polish scored 0.47. Snowflake is the obvious
 * candidate if a stronger built-in model is wanted later; its training data has not been checked.
 * Only bge-m3 made a similarity cutoff workable; see {@link enterfind.server.dao.ChunkEmbeddingDao}.
 *
 * <h2>How it is fed</h2>
 *
 * <ul>
 *   <li>No prefixes on chunks or queries. CLS pooling (the first token's output), then L2
 *       normalisation. 384 dimensions, 512-token input limit.</li>
 *   <li>The tokenizer is the model's own (XLM-RoBERTa SentencePiece), via DJL's HuggingFace tokenizers
 *       binding, 0.36.0 like the rest of DJL. That is a native library, tested on a Cortex-A53
 *       (ARMv8.0), the oldest ARM target in {@code docs/arm-hardware.md}. Only this class may load it,
 *       and only when the built-in model is really used: never at startup or for a status check.</li>
 *   <li><b>Strip text before tokenizing.</b> The model's {@code tokenizer.json} turns trailing whitespace
 *       into an extra token that the original SentencePiece model and current {@code transformers} don't
 *       produce, which shifts the vector (cosine 0.997 at worst in the test texts).</li>
 *   <li><b>One tokenizer instance, without truncation.</b> Each instance takes about 400 MB. Counting
 *       needs the full length, so cut to 512 here: the first 511 ids, then {@code </s>} (id 2).</li>
 *   <li><b>Load the model before the tokenizer.</b> Loading the model needs about 300 MB more than it
 *       keeps. Tokenizer first peaked at 1,028 MB and was killed under a 1,000 MB limit; model first
 *       peaked at 951 MB and ran. The memory arena and optimisation-level options didn't help.</li>
 *   <li>The inputs are {@code input_ids} and {@code attention_mask}, both int64; the first output is
 *       (batch, tokens, 384).</li>
 *   <li><b>Not on Intel Macs or Windows on ARM.</b> The tokenizers library has no build for either (for
 *       Intel Macs, 0.28.0 was the last one checked that did; 0.30.0 to 0.41.0 don't), and ONNX Runtime
 *       has dropped Intel Macs too by 1.32.0. They are AI provider only.
 *       {@link BuiltInModelDownload#isSupportedPlatform} decides by operating system and architecture, not
 *       by trying to load.</li>
 *   <li><b>Not on Linux with glibc older than 2.34</b> (Ubuntu 20.04, Debian 11, RHEL 8) or without glibc
 *       (Alpine): the tokenizers library needs it since 0.34.0. 0.33.0 was the last that made do with 2.25;
 *       up to 0.42.0 none has since.</li>
 *   <li><b>Where it can't run,</b> the status is
 *       {@link enterfind.server.service.SemanticSearchStatusService.Status#BUILT_IN_MODEL_UNSUPPORTED},
 *       and the model is not downloaded. If a library fails to load for a reason nobody foresaw,
 *       {@link BuiltInModelDownload#reportUnusable} leads to the same status, so that indexing waits
 *       instead of failing every document.</li>
 *   <li>Pooling and normalisation over {@code toFloatArray()}, never NDArray ops, for the libtorch
 *       reason given in CLAUDE.md and {@code pom.xml}.</li>
 *   <li>Downloaded by {@link BuiltInModelDownload} into {@code ~/.enterfind/models/<sha256>/}, only
 *       after an administrator clicked Enable and only when no provider embedding model is set. Loading
 *       uses the local copy and never downloads.</li>
 *   <li><b>One text at a time,</b> each at its own length. A batch would have to pad every text to the
 *       longest.</li>
 *   <li>Unloaded when idle like the vision models ({@link ModelMemoryManager}), so the first search
 *       after a quiet period pays the load time.</li>
 *   <li><b>No limit on parallel calls here,</b> so a search query runs beside a document being indexed.
 *       {@code ConcurrentEmbeddingHandlers} belongs in {@link EmbeddingsTreatmentHandler}, where only
 *       indexing passes through it.</li>
 * </ul>
 *
 * <h2>Verified (step 0, 2026-12-22)</h2>
 *
 * <p>DJL 0.36.0 and ONNX Runtime 1.21.1 on Java 25, against vectors from the original PyTorch weights for
 * 18 texts in 11 languages, edge cases included. Reference and generator:
 * {@code src/test/resources/embedding-reference}.
 *
 * <pre>
 *                            tokens     largest difference   400-token chunk   peak memory
 * x64                        18 of 18   3.0e-7               not measured      1.3 GB (tokenizer first)
 * Cortex-A53, 3 cores, 2 GB  18 of 18   3.9e-7               1.06 s            951 MB (model first)
 * </pre>
 *
 * <p>The Cortex-A53 run was a separate process beside an idle Enterfind, and pushed about 450 MB of the
 * board's memory to swap. It has not been tried inside a busy Enterfind.
 */
@Component
@Fallback // whoever asks for a TextEmbeddingModel gets SelectedTextEmbeddingModel
public class BuiltInTextEmbeddingModel implements TextEmbeddingModel {

    private static final Logger logger = LoggerFactory.getLogger(BuiltInTextEmbeddingModel.class);

    /** A fixed revision, so the files can't change under the checksums. */
    private static final String REPOSITORY = "https://huggingface.co/ibm-granite/"
            + "granite-embedding-107m-multilingual/resolve/d6cffd338414d6a1c1f5decfad5fec62eebc90d5/";
    static final PinnedFile MODEL_FILE = new PinnedFile(REPOSITORY + "model.onnx",
            "387e6f91dce3c651cb3dc06661d74fb1d3947f20ed9c3ecf49d2b3b77086b954",
            TreatmentUtils.HASH_CACHED_MODEL_NAME + ".onnx");
    static final PinnedFile TOKENIZER_FILE = new PinnedFile(REPOSITORY + "tokenizer.json",
            "7fc9e475f2ac473f070052d92b0c46ec2b91d9cd672935feb6fd837a65d33f78",
            "tokenizer.json");

    static final int DIMENSIONS = 384;
    static final int MAX_INPUT_TOKENS = 512;
    private static final long END_OF_TEXT = 2;

    private static final long IDLE_TIMEOUT_MS = 30 * 60 * 1000;
    /** How long an unload waits for calls in progress before giving up until next time. */
    private static final long UNLOAD_WAIT_MS = 5_000;

    /** The model and its tokenizer, always loaded and unloaded together. */
    private record Loaded(ZooModel<long[], float[]> model, HuggingFaceTokenizer tokenizer) {
        void close() {
            tokenizer.close();
            model.close();
        }
    }

    @FunctionalInterface
    private interface Use<T> {
        T apply(Loaded loaded) throws Exception;
    }

    private final BuiltInModelDownload download;
    private final Runnable tokenizerLibrary;

    private final Object loadLock = new Object();
    /** Read lock while the native code runs, write lock to unload it, as in the vision handlers. */
    private final ReentrantReadWriteLock usageLock = new ReentrantReadWriteLock();
    private volatile Loaded loaded;
    private volatile long lastUsed;
    private volatile long idleTimeoutMs = IDLE_TIMEOUT_MS;

    @Autowired
    public BuiltInTextEmbeddingModel(BuiltInModelDownload download) {
        // Not a method reference: that would look for the class now, and this must be created without it too.
        this(download, () -> LibUtils.checkStatus());
    }

    /** For tests: a tokenizer library that doesn't load. */
    BuiltInTextEmbeddingModel(BuiltInModelDownload download, Runnable tokenizerLibrary) {
        this.download = download;
        this.tokenizerLibrary = tokenizerLibrary;
    }

    @Override
    public String identity() {
        return MODEL_FILE.sha256() + "/chunker-" + TextChunker.VERSION;
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }

    @Override
    public int countTokens(String text) {
        return use(it -> it.tokenizer().encode(strip(text), false, false).getIds().length);
    }

    @Override
    public List<float[]> embedChunks(List<String> chunks) {
        List<float[]> vectors = new ArrayList<>(chunks.size());
        for (String chunk : chunks) {
            vectors.add(embed(chunk));
        }
        return vectors;
    }

    @Override
    public float[] embedQuery(String query) {
        return embed(query);
    }

    private float[] embed(String text) {
        return use(it -> {
            long[] ids = truncate(it.tokenizer().encode(strip(text), true, false).getIds());
            try (Predictor<long[], float[]> predictor = it.model().newPredictor()) {
                return predictor.predict(ids);
            }
        });
    }

    /** The ids the model is given for a text. */
    long[] inputIds(String text) {
        return use(it -> truncate(it.tokenizer().encode(strip(text), true, false).getIds()));
    }

    private static long[] truncate(long[] ids) {
        if (ids.length <= MAX_INPUT_TOKENS) {
            return ids;
        }
        long[] cut = Arrays.copyOf(ids, MAX_INPUT_TOKENS);
        cut[MAX_INPUT_TOKENS - 1] = END_OF_TEXT;
        return cut;
    }

    private static String strip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && TextChunker.isSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && TextChunker.isSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    // ==================== Loading and unloading ====================

    /** Runs with the model loaded, and keeps it from being unloaded meanwhile. */
    private <T> T use(Use<T> action) {
        while (true) {
            ensureLoaded();
            usageLock.readLock().lock();
            try {
                Loaded current = loaded;
                if (current == null) {
                    continue; // unloaded between the two lines above
                }
                lastUsed = System.currentTimeMillis();
                return action.apply(current);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("The built-in embedding model failed", e);
            } finally {
                usageLock.readLock().unlock();
            }
        }
    }

    private void ensureLoaded() {
        if (loaded != null) {
            return;
        }
        DjlBootstrap.ensureInitialized();
        synchronized (loadLock) {
            if (loaded == null) {
                try {
                    loaded = load();
                } catch (Exception | LinkageError e) {
                    if (Throwables.getCausalChain(e).stream().anyMatch(LinkageError.class::isInstance)) {
                        download.reportUnusable(e);
                    }
                    throw new IllegalStateException("Could not load the built-in embedding model", e);
                }
                lastUsed = System.currentTimeMillis();
            }
        }
    }

    /** The model before the tokenizer: loading it briefly needs far more memory than it keeps. */
    private Loaded load() throws Exception {
        logger.info("Loading the built-in embedding model...");
        Path modelDirectory = download.modelDirectory();
        loadTokenizerLibrary();
        Criteria<long[], float[]> criteria = OnnxModels
                .criteria(long[].class, float[].class, modelDirectory)
                .optDevice(Device.cpu())
                .optTranslator(new FirstTokenTranslator())
                .build();
        ZooModel<long[], float[]> model = ModelZoo.loadModel(criteria);
        try {
            HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.newInstance(download.tokenizerFile(),
                    Map.of("truncation", "false", "padding", "false"));
            logger.info("Built-in embedding model loaded");
            return new Loaded(model, tokenizer);
        } catch (Exception | LinkageError e) {
            model.close();
            throw e;
        }
    }

    /** Only the library, which is small. Before the model, so that a failure costs neither time nor memory. */
    private void loadTokenizerLibrary() {
        try {
            tokenizerLibrary.run();
        } catch (EngineException e) {
            // DJL's word for some of the ways this can fail, such as a cache folder it can't write to.
            throw new LinkageError(e.getMessage(), e);
        }
    }

    /** Called periodically by {@link ModelMemoryManager}. */
    public void closeIfIdle() {
        if (loaded != null && System.currentTimeMillis() - lastUsed > idleTimeoutMs) {
            close();
        }
    }

    /** Unload to free memory; the next use loads it again. Gives up if a call doesn't finish in time. */
    @PreDestroy
    public void close() {
        try {
            if (!usageLock.writeLock().tryLock(UNLOAD_WAIT_MS, TimeUnit.MILLISECONDS)) {
                logger.warn("The built-in embedding model is still in use; not unloading it now");
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            Loaded current = loaded;
            if (current != null) {
                loaded = null;
                current.close();
                logger.info("Built-in embedding model unloaded");
            }
        } finally {
            usageLock.writeLock().unlock();
        }
    }

    boolean isLoaded() {
        return loaded != null;
    }

    void setIdleTimeoutMsForTest(long idleTimeoutMs) {
        this.idleTimeoutMs = idleTimeoutMs;
    }

    /** Token ids in, the first token's output (CLS pooling) out, L2-normalised. */
    private static final class FirstTokenTranslator implements Translator<long[], float[]> {

        @Override
        public Batchifier getBatchifier() {
            return null;
        }

        @Override
        public NDList processInput(TranslatorContext ctx, long[] ids) {
            Shape shape = new Shape(1, ids.length);
            long[] attention = new long[ids.length];
            Arrays.fill(attention, 1);
            NDArray inputIds = ctx.getNDManager().create(ids, shape);
            inputIds.setName("input_ids");
            NDArray attentionMask = ctx.getNDManager().create(attention, shape);
            attentionMask.setName("attention_mask");
            return new NDList(inputIds, attentionMask);
        }

        @Override
        public float[] processOutput(TranslatorContext ctx, NDList list) {
            float[] vector = Arrays.copyOf(list.get(0).toFloatArray(), DIMENSIONS);
            double sumOfSquares = 0;
            for (float value : vector) {
                sumOfSquares += (double) value * value;
            }
            double length = Math.sqrt(sumOfSquares);
            for (int i = 0; i < vector.length; i++) {
                vector[i] = (float) (vector[i] / length);
            }
            return vector;
        }
    }
}
