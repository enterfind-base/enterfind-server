package enterfind.server.scan.treatment;

import java.util.List;

/**
 * DESIGN STUB, not wired in. Splits a document's extracted text into the chunks that
 * {@link TextEmbeddingModel} turns into vectors.
 *
 * <h2>Algorithm</h2>
 *
 * <ol>
 *   <li>Split into paragraphs at blank lines. A single line break is not a boundary: PDF extraction
 *       breaks lines mid-sentence.</li>
 *   <li>Merge consecutive paragraphs while the chunk stays within {@link #TARGET_TOKENS}.</li>
 *   <li>A paragraph over the target is split at sentence ends ({@code java.text.BreakIterator}, which
 *       handles CJK punctuation); a sentence over the target is cut at the token limit.</li>
 *   <li>Each new chunk repeats up to {@link #OVERLAP_TOKENS} of whole units from the end of the
 *       previous one, so a point spanning a boundary is still found.</li>
 *   <li>Record each chunk's start and end offset in the text, for showing the best-matching chunk.</li>
 *   <li>Stop after {@code EmbeddingMaxChunksPerDocument} chunks (default 200, about 100 pages of
 *       English) and report truncation, which the handler writes as {@code embeddings_truncated}.</li>
 * </ol>
 *
 * <p><b>Count the model's tokens, not characters.</b> The same number of characters is far more tokens
 * in Chinese than in English, and input past the model's limit is silently dropped, which would leave
 * holes in search with no error.
 *
 * <p><b>Text arrives in pieces.</b> Content and OCR store long text under {@code content-0},
 * {@code content-1}, … cut every {@code TreatmentUtils.FTS_CHUNK_SIZE} characters wherever that falls.
 * Chunk the concatenation, never each piece, or every piece boundary becomes a broken chunk.
 *
 * <h2>Measurements</h2>
 *
 * <p>Granite 107M, 70 long Library of Congress PDFs from the demo server, 28 plain-language questions
 * each about a section at least a quarter of the way into its document:
 *
 * <pre>
 *                     right doc first   right doc top 3   best chunk holds the section   chunks
 * 200 tokens, natural      93%               96%                    25%                3,757
 * 400 tokens, natural      89%               96%                    39%                1,862
 * 400 tokens, fixed        86%               96%                    29%                1,710
 * </pre>
 *
 * <p>Document ranking barely depends on the setting (the gaps are one or two questions), so 400 wins on
 * half the storage and search cost. The low last-but-one column is why the UI says "best-matching
 * chunk", never "answer". The corpus was easy (unrelated subjects), so re-test on similar documents
 * before tuning further. Changing these constants changes vectors: bump {@link #VERSION}.
 */
public final class TextChunker {

    /** Part of {@link TextEmbeddingModel#identity()}. Bump on any change to how text is split. */
    public static final int VERSION = 1;

    /** Leaves room under the built-in model's 512-token limit for special tokens. */
    static final int TARGET_TOKENS = 400;
    static final int OVERLAP_TOKENS = 50;

    /** A chunk of a document's text, as offsets into it. */
    public record Chunk(int start, int end, String text) {}

    private TextChunker() {}

    public static List<Chunk> chunk(String text, int maxChunks) {
        throw new UnsupportedOperationException("Design stub");
    }
}
