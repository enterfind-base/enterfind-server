package enterfind.server.scan.treatment;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a document's extracted text into the chunks that {@link TextEmbeddingModel} turns into vectors.
 *
 * <h2>Algorithm</h2>
 *
 * <ol>
 *   <li>Split into paragraphs at blank lines. A single line break is not a boundary: PDF extraction
 *       breaks lines mid-sentence.</li>
 *   <li>Merge consecutive paragraphs while the chunk stays within {@link #TARGET_TOKENS}.</li>
 *   <li>A paragraph over the target is split at sentence ends ({@code java.text.BreakIterator}, which
 *       handles CJK punctuation); a sentence over the target is cut near the token limit, at whitespace
 *       where there is any.</li>
 *   <li>Each new chunk repeats up to {@link #OVERLAP_TOKENS} of whole units from the end of the
 *       previous one, so a point spanning a boundary is still found.</li>
 *   <li>Record each chunk's start and end offset in the text, for showing the best-matching chunk.</li>
 *   <li>Stop after {@code EmbeddingMaxChunksPerDocument} chunks (default 200, about 100 pages of
 *       English) and report truncation, which the EMBEDDINGS handler writes as
 *       {@code embeddings_truncated}.</li>
 * </ol>
 *
 * <p><b>Count the model's tokens, not characters.</b> The same number of characters is far more tokens
 * in Chinese than in English, and input past the model's limit is silently dropped, which would leave
 * holes in search with no error.
 *
 * <p><b>The chunker never loads a tokenizer itself.</b> It is plain Java and asks the current model,
 * through {@link TextEmbeddingModel#countTokens}: the built-in model counts exactly with its native
 * tokenizer, and every AI provider model estimates in plain Java. That is what lets a provider work on
 * platforms without the native library, such as Intel Macs and Windows on ARM.
 *
 * <p><b>Text arrives in pieces.</b> Content and OCR store long text under {@code content-0},
 * {@code content-1}, … cut every {@code TreatmentUtils.FTS_CHUNK_SIZE} characters wherever that falls.
 * Chunk the concatenation, never each piece, or every piece boundary becomes a broken chunk. The
 * pieces lose nothing, so joining them in number order (10 after 9, not after 1) gives back the text.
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

    /** Text longer than this is over the target without counting, so one huge paragraph is never tokenized whole. */
    private static final int MAX_UNIT_CHARS = 8_000;
    private static final int MAX_CUT_CHARS = 4_000;

    private static final Pattern BLANK_LINE = Pattern.compile("\\n[\\s\\u00a0]*\\n");

    /** A chunk of a document's text, as offsets into it. */
    public record Chunk(int start, int end, String text) {}

    /** @param truncated whether text was left over once the chunk limit was reached */
    public record Result(List<Chunk> chunks, boolean truncated) {}

    /** The smallest piece the chunker moves around: a paragraph, a sentence, or part of a very long one. */
    private record Unit(int start, int end, int tokens) {}

    private final String text;
    private final int maxChunks;
    private final ToIntFunction<String> countTokens;
    private final List<Chunk> chunks = new ArrayList<>();
    private List<Unit> current = new ArrayList<>();
    private int currentTokens;

    private TextChunker(String text, int maxChunks, ToIntFunction<String> countTokens) {
        this.text = text;
        this.maxChunks = maxChunks;
        this.countTokens = countTokens;
    }

    /** @param countTokens {@link TextEmbeddingModel#countTokens} of the current model */
    public static Result chunk(String text, int maxChunks, ToIntFunction<String> countTokens) {
        if (maxChunks < 1) {
            throw new IllegalArgumentException("maxChunks must be at least 1, not " + maxChunks);
        }
        return new TextChunker(text, maxChunks, countTokens).run();
    }

    /**
     * Halve a chunk that the model rejected as too long, at a space near the middle if there is one. Each
     * half has its own offsets.
     *
     * @return the chunk alone if it can't be split any further
     */
    static List<Chunk> split(Chunk chunk) {
        String text = chunk.text();
        int middle = text.length() / 2;
        int cut = middle;
        for (int distance = 0; distance <= middle / 2; distance++) {
            if (isSpace(text.charAt(middle - distance))) {
                cut = middle - distance;
                break;
            }
        }
        if (cut > 0 && Character.isLowSurrogate(text.charAt(cut))) {
            cut--;
        }
        if (cut == 0) {
            return List.of(chunk);
        }
        return List.of(new Chunk(chunk.start(), chunk.start() + cut, text.substring(0, cut)),
                new Chunk(chunk.start() + cut, chunk.end(), text.substring(cut)));
    }

    /** What counts as space at the edges of a chunk. Includes the no-break spaces, which the tokenizer reads as spaces. */
    static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    // The add methods return false once the chunk limit is reached, so the rest is never even tokenized.

    private Result run() {
        Matcher blankLines = BLANK_LINE.matcher(text);
        int start = 0;
        boolean complete = true;
        while (complete && start < text.length()) {
            boolean found = blankLines.find();
            complete = addParagraph(start, found ? blankLines.start() : text.length());
            start = found ? blankLines.end() : text.length();
        }
        if (complete && !current.isEmpty()) {
            emit();
        }
        return new Result(chunks, !complete);
    }

    private boolean addParagraph(int start, int end) {
        Unit paragraph = unit(start, end);
        if (paragraph.tokens() <= TARGET_TOKENS) {
            return add(paragraph);
        }
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text.substring(start, end));
        int from = sentences.first();
        for (int to = sentences.next(); to != BreakIterator.DONE; to = sentences.next()) {
            if (!addSentence(start + from, start + to)) {
                return false;
            }
            from = to;
        }
        return true;
    }

    private boolean addSentence(int start, int end) {
        Unit sentence = unit(start, end);
        if (sentence.tokens() <= TARGET_TOKENS) {
            return add(sentence);
        }
        int from = sentence.start();
        while (from < sentence.end()) {
            Unit piece = cut(from, sentence.end());
            if (!add(piece)) {
                return false;
            }
            from = Math.max(piece.end(), from + 1);
        }
        return true;
    }

    /** The longest piece from {@code start} that fits, give or take the search for whitespace. */
    private Unit cut(int start, int end) {
        int length = Math.min(end - start, MAX_CUT_CHARS);
        while (true) {
            int cutEnd = start + length == end ? end : boundaryBefore(start, start + length);
            Unit piece = unit(start, cutEnd);
            if (piece.tokens() <= TARGET_TOKENS || cutEnd - start <= 2) {
                return piece;
            }
            length = Math.max(1, (int) ((long) (cutEnd - start) * TARGET_TOKENS / piece.tokens()));
        }
    }

    private int boundaryBefore(int start, int end) {
        for (int i = end; i > end - (end - start) / 5; i--) {
            if (isSpace(text.charAt(i))) {
                return i;
            }
        }
        // Never between the two halves of an emoji or a rare Chinese character.
        return Character.isLowSurrogate(text.charAt(end)) ? end + 1 : end;
    }

    /** The range without the space around it. Counts as over the target when too long to be worth counting. */
    private Unit unit(int start, int end) {
        while (start < end && isSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(text.charAt(end - 1))) {
            end--;
        }
        int tokens = 0;
        if (end - start > MAX_UNIT_CHARS) {
            tokens = Integer.MAX_VALUE;
        } else if (end > start) {
            tokens = countTokens.applyAsInt(text.substring(start, end));
        }
        return new Unit(start, end, tokens);
    }

    private boolean add(Unit unit) {
        if (unit.start() == unit.end()) {
            return true;
        }
        if (!current.isEmpty() && currentTokens + unit.tokens() > TARGET_TOKENS) {
            emit();
            if (chunks.size() == maxChunks) {
                return false;
            }
            keepOverlap(TARGET_TOKENS - unit.tokens());
        }
        current.add(unit);
        currentTokens += unit.tokens();
        return true;
    }

    private void emit() {
        int start = current.getFirst().start();
        int end = current.getLast().end();
        chunks.add(new Chunk(start, end, text.substring(start, end)));
    }

    /** Start the next chunk with the last units of this one, leaving room for the unit that didn't fit. */
    private void keepOverlap(int room) {
        int limit = Math.min(OVERLAP_TOKENS, room);
        int from = current.size();
        int tokens = 0;
        while (from > 0 && tokens + current.get(from - 1).tokens() <= limit) {
            from--;
            tokens += current.get(from).tokens();
        }
        current = new ArrayList<>(current.subList(from, current.size()));
        currentTokens = tokens;
    }
}
