package enterfind.server.scan.treatment;

import java.util.List;

/**
 * DESIGN STUB, not wired in. The built-in embedding model: IBM's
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
 *       binding. That is a native library: confirm it loads on every ARM target in
 *       {@code docs/arm-hardware.md} before relying on it.</li>
 *   <li>Pooling and normalisation over {@code toFloatArray()}, never NDArray ops, for the libtorch
 *       reason given in CLAUDE.md and {@code pom.xml}.</li>
 *   <li>Downloaded once into {@code ~/.enterfind/models/<sha256>/} via
 *       {@code TreatmentUtils.fetchModelByContentHash}, and unloaded when idle like the vision models,
 *       so the first search after a quiet period pays the load time.</li>
 * </ul>
 */
public class BuiltInTextEmbeddingModel implements TextEmbeddingModel {

    static final String MODEL_URL =
            "https://huggingface.co/ibm-granite/granite-embedding-107m-multilingual/resolve/main/model.onnx";
    static final int DIMENSIONS = 384;
    static final int MAX_INPUT_TOKENS = 512;

    @Override
    public String identity() {
        throw new UnsupportedOperationException("Design stub");
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }

    @Override
    public List<float[]> embedChunks(List<String> chunks) {
        throw new UnsupportedOperationException("Design stub");
    }

    @Override
    public float[] embedQuery(String query) {
        throw new UnsupportedOperationException("Design stub");
    }
}
