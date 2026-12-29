package enterfind.server.scan.treatment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import enterfind.server.scan.treatment.TextChunker.Chunk;
import enterfind.server.scan.treatment.TextChunker.Result;

/**
 * How text is split. A token here is a word, or a single Chinese character, which keeps sizes easy to
 * read. {@link BuiltInTextEmbeddingModelTest} covers the real tokenizer.
 */
class TextChunkerTest {

    @Test
    void splittingKeepsAllTextAndTheOffsets() {
        String text = "one two three four";
        List<TextChunker.Chunk> halves = TextChunker.split(new TextChunker.Chunk(100, 100 + text.length(), text));

        assertThat(halves).containsExactly(new TextChunker.Chunk(100, 107, "one two"),
                new TextChunker.Chunk(107, 118, " three four"));
        assertThat(TextChunker.split(new TextChunker.Chunk(5, 6, "x"))).hasSize(1);
        assertThat(TextChunker.split(new TextChunker.Chunk(5, 9, "字字字字"))).extracting(TextChunker.Chunk::end)
                .containsExactly(7, 9);
        assertThat(TextChunker.split(new TextChunker.Chunk(0, 6, "a😀b😀")))
                .as("never inside a surrogate pair").allSatisfy(half ->
                        assertThat(Character.isLowSurrogate(half.text().charAt(0))).isFalse());
    }

    private static final int NO_LIMIT = 10_000;

    private final List<Integer> countedLengths = new ArrayList<>();

    @Test
    void aShortTextIsOneChunkWithoutTheSpaceAroundIt() {
        String text = "\n\n  A hotel invoice.\nTwo nights. \u00a0\n";

        assertThat(chunk(text)).containsExactly(new Chunk(4, 32, "A hotel invoice.\nTwo nights."));
    }

    @Test
    void textWithoutContentHasNoChunks() {
        assertThat(chunk("")).isEmpty();
        assertThat(chunk(" \n\n \u00a0 \r\n\t")).isEmpty();
    }

    @Test
    void offsetsPointAtTheChunkInTheText() {
        String text = paragraphs(40, 90) + "\r\n \r\n" + sentences("w", 60, 25) + "\n\n" + chinese(80);

        List<Chunk> chunks = chunk(text);

        assertThat(chunks).hasSizeGreaterThan(10).allSatisfy(chunk -> {
            assertThat(text.substring(chunk.start(), chunk.end())).isEqualTo(chunk.text());
            assertThat(chunk.text()).isEqualTo(chunk.text().strip());
            assertThat(tokens(chunk.text())).isBetween(1, TextChunker.TARGET_TOKENS);
        });
        assertNothingIsLost(text, chunks);
    }

    @Test
    void paragraphsAreMergedAndNeverCutWhileTheyFit() {
        // 150 words each: two fit in 400, three don't, and 150 is too much to repeat.
        String text = paragraphs(5, 150);
        String[] paragraphs = text.split("\n\n");

        assertThat(chunk(text)).extracting(Chunk::text).containsExactly(
                paragraphs[0] + "\n\n" + paragraphs[1],
                paragraphs[2] + "\n\n" + paragraphs[3],
                paragraphs[4]);
    }

    @Test
    void aSingleLineBreakIsNotAParagraph() {
        String text = "words ".repeat(150) + "\n" + "words ".repeat(150) + "\n" + "words ".repeat(150) + "end.";

        assertThat(chunk(text).getFirst().text()).as("cut by length, not at the line break")
                .contains("\n").hasSizeGreaterThan(1_801);
    }

    @Test
    void aLongParagraphIsSplitBetweenSentencesWithOverlap() {
        String text = sentences("w", 50, 20);

        List<Chunk> chunks = chunk(text);

        assertThat(chunks).allSatisfy(chunk -> {
            assertThat(chunk.text()).startsWith("Sentence").endsWith(".");
        });
        for (int i = 1; i < chunks.size(); i++) {
            String repeated = text.substring(chunks.get(i).start(), chunks.get(i - 1).end());
            assertThat(tokens(repeated)).as("two whole sentences of 20, three would be over 50").isEqualTo(40);
        }
    }

    @Test
    void overlapGivesWayToAUnitThatNeedsTheRoom() {
        String text = "Short one here.\n\n" + words("a", 390) + "\n\n" + words("b", 30) + "\n\n" + words("c", 380);

        // "b" can't be repeated in front of "c": 30 + 380 is over 400.
        assertThat(chunk(text)).extracting(chunk -> tokens(chunk.text())).containsExactly(393, 30, 380);
    }

    @Test
    void chineseIsCountedInTokensAndSplitAtItsOwnPunctuation() {
        String text = chinese(60);

        List<Chunk> chunks = chunk(text);

        assertThat(chunks).hasSizeGreaterThan(1).allSatisfy(chunk -> {
            assertThat(chunk.text()).startsWith("第").endsWith("。");
            assertThat(tokens(chunk.text())).isLessThanOrEqualTo(TextChunker.TARGET_TOKENS);
        });
        assertNothingIsLost(text, chunks);
    }

    @Test
    void textWithoutSentencesOrSpacesIsCutByLength() {
        String text = "😀" + "漢".repeat(1_500) + "𠮷".repeat(1_500);

        List<Chunk> chunks = chunk(text);

        assertThat(chunks.getFirst().start()).isZero();
        assertThat(chunks.getLast().end()).isEqualTo(text.length());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk chunk = chunks.get(i);
            assertThat(tokens(chunk.text())).isLessThanOrEqualTo(TextChunker.TARGET_TOKENS);
            assertThat(Character.isLowSurrogate(chunk.text().charAt(0))).as("half a character").isFalse();
            if (i > 0) {
                assertThat(chunk.start()).isEqualTo(chunks.get(i - 1).end());
            }
        }
    }

    @Test
    void aLongSentenceIsCutBetweenWords() {
        String text = words("word", 2_000);

        List<Chunk> chunks = chunk(text);

        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.text()).matches("(?s)word\\d+( word\\d+)*"));
        assertThat(chunks.size()).as("pieces are well filled").isLessThanOrEqualTo(7);
        assertNothingIsLost(text, chunks);
    }

    /** Extracted text is stored in pieces, and joined before it is chunked. */
    @Test
    void aStoredPieceBoundaryLeavesNoTrace() {
        String text = sentences("w", 8_000, 20);
        List<String> pieces = TreatmentUtils.chunkText(text, TreatmentUtils.FTS_CHUNK_SIZE);
        assertThat(pieces).hasSizeGreaterThan(1);
        int boundary = pieces.getFirst().length();

        List<Chunk> chunks = chunk(String.join("", pieces));

        assertThat(chunks).isEqualTo(chunk(text));
        assertThat(chunks).anyMatch(chunk -> chunk.start() < boundary && boundary < chunk.end());
        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.text()).startsWith("Sentence").endsWith("."));
    }

    @Test
    void theLimitTruncatesAndSaysSo() {
        String text = paragraphs(5, 300);
        List<Chunk> all = chunk(text);
        assertThat(all).hasSize(5);

        Result exact = TextChunker.chunk(text, 5, this::tokens);
        assertThat(exact.truncated()).as("exactly at the limit nothing is left over").isFalse();
        assertThat(exact.chunks()).isEqualTo(all);

        Result cut = TextChunker.chunk(text, 3, this::tokens);
        assertThat(cut.truncated()).isTrue();
        assertThat(cut.chunks()).isEqualTo(all.subList(0, 3));
    }

    @Test
    void aHugeTextIsNotTokenizedBeyondTheLimit() {
        String onePara = "lorem ipsum ".repeat(1_000_000);

        Result result = TextChunker.chunk(onePara, 10, this::tokens);

        assertThat(result.truncated()).isTrue();
        assertThat(result.chunks()).hasSize(10);
        assertThat(countedLengths).allMatch(length -> length <= 8_000);
        assertThat(countedLengths.stream().mapToInt(Integer::intValue).sum()).isLessThan(200_000);
    }

    // ==================== Helpers ====================

    private List<Chunk> chunk(String text) {
        Result result = TextChunker.chunk(text, NO_LIMIT, this::tokens);
        assertThat(result.truncated()).isFalse();
        return result.chunks();
    }

    private int tokens(String text) {
        countedLengths.add(text.length());
        int tokens = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            int c = text.codePointAt(i);
            if (Character.isIdeographic(c)) {
                tokens++;
                inWord = false;
            } else if (Character.isWhitespace(c)) {
                inWord = false;
            } else if (!inWord) {
                tokens++;
                inWord = true;
            }
        }
        return tokens;
    }

    /** Everything between two chunks, before the first and after the last is white space. */
    private static void assertNothingIsLost(String text, List<Chunk> chunks) {
        int covered = 0;
        for (Chunk chunk : chunks) {
            if (chunk.start() > covered) {
                assertThat(text.substring(covered, chunk.start())).isBlank();
            }
            assertThat(chunk.end()).as("chunks move forward").isGreaterThan(covered);
            covered = chunk.end();
        }
        assertThat(text.substring(covered)).isBlank();
    }

    private static String words(String word, int count) {
        return IntStream.range(0, count).mapToObj(i -> word + i).collect(Collectors.joining(" "));
    }

    private static String paragraphs(int count, int words) {
        return IntStream.range(0, count).mapToObj(i -> words("p" + i + "w", words)).collect(Collectors.joining("\n\n"));
    }

    private static String sentences(String word, int count, int words) {
        return IntStream.range(0, count).mapToObj(i -> "Sentence " + words(word, words - 1) + ".")
                .collect(Collectors.joining(" "));
    }

    private static String chinese(int sentences) {
        return IntStream.range(0, sentences).mapToObj(i -> "第一家北京酒店住宿两晚的电子发票共计人民币八百元整。")
                .collect(Collectors.joining());
    }
}
