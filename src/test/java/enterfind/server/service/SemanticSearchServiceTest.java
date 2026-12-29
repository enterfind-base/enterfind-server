package enterfind.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import enterfind.server.dao.SearchDAO;
import enterfind.server.dao.SearchOperation;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.SemanticMatch;
import enterfind.server.model.input.SearchConditionInput;
import enterfind.server.scan.treatment.TextEmbeddingModel;

/** How long a ranked list is kept, and what makes a new one. Everything else is in SemanticSearchIntegrationTest. */
class SemanticSearchServiceTest {

    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 5); // nanoTime may overflow
    private final AtomicInteger rankings = new AtomicInteger();
    private volatile CountDownLatch gate = new CountDownLatch(0);
    private volatile String identity = "one";
    private volatile boolean failing;

    private final TextEmbeddingModel model = new TextEmbeddingModel() {
        @Override
        public String identity() {
            return identity;
        }

        @Override
        public int dimensions() {
            return 1;
        }

        @Override
        public int countTokens(String text) {
            return 1;
        }

        @Override
        public List<float[]> embedChunks(List<String> chunks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public float[] embedQuery(String query) {
            return new float[] {1};
        }
    };

    private final SearchDAO searchDAO = new SearchDAO(null, null) {
        @Override
        public List<SemanticMatch> findNearestItems(List<SearchConditionInput> conditions, String name, String folder,
                float[] queryVector, String modelIdentity) {
            rankings.incrementAndGet();
            try {
                gate.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            if (failing) {
                throw new IllegalStateException("trouble");
            }
            return List.of();
        }

        @Override
        public List<String> getItemAttributeKeysOfItems(List<String> itemIds) {
            return List.of();
        }
    };

    private final SemanticSearchStatusService ready = new SemanticSearchStatusService(null, null, null, null, null, null,
            null, null) {
        @Override
        public Optional<String> whyUnavailable() {
            return Optional.empty();
        }

        @Override
        public synchronized SemanticSearchStatus check() {
            return currentStatus();
        }

        @Override
        public SemanticSearchStatus currentStatus() {
            return new SemanticSearchStatus(Status.READY, null);
        }
    };

    private final SemanticSearchService service =
            new SemanticSearchService(searchDAO, null, model, ready, now::get);

    @Test
    void aRankingIsKeptForAMinute() {
        rank("hotel", null);
        now.addAndGet(SemanticSearchService.KEEP.toNanos() - 1);
        rank(" hotel ", null);
        assertThat(rankings).hasValue(1);

        now.incrementAndGet();
        rank("hotel", null);
        assertThat(rankings).hasValue(2);
    }

    @Test
    void quotesAroundTheWholeQueryMakeNoDifference() {
        for (String same : List.of("a duel at dawn", "\"a duel at dawn\"", " \" a duel at dawn \" ",
                "\u201Ca duel at dawn\u201D", "\u201Ea duel at dawn\u201C")) {
            assertThat(SemanticSearchService.withoutSurroundingQuotes(same)).isEqualTo("a duel at dawn");
            rank(same, null);
        }
        assertThat(rankings).as("so they share a ranking").hasValue(1);

        for (String kept : List.of("a \"duel\" at dawn", "\"a duel\" or \"a fight\"", "a 5\" pipe", "\"", "'a duel'")) {
            assertThat(SemanticSearchService.withoutSurroundingQuotes(kept)).isEqualTo(kept);
        }
    }

    @Test
    void anotherQueryFilterOrModelIsAnotherRanking() {
        rank("hotel", null);
        rank("hostel", null);
        rank("hotel", "2019");
        rank("hotel", null, condition("Hamburg"));
        rank("hotel", null, condition("Bremen"));
        identity = "two";
        rank("hotel", null);
        assertThat(rankings).hasValue(6);

        rank("hotel", null, condition("Bremen"));
        rank("hotel", null, condition("Bremen"));
        assertThat(rankings).as("an equal condition is the same condition").hasValue(7);
    }

    @Test
    void requestsAtTheSameTimeShareOneRanking() throws Exception {
        gate = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            List<CompletableFuture<Void>> requests = new ArrayList<>();
            CountDownLatch started = new CountDownLatch(8);
            for (int i = 0; i < 8; i++) {
                requests.add(CompletableFuture.runAsync(() -> {
                    started.countDown();
                    rank("hotel", null);
                }, threads));
            }
            started.await();
            gate.countDown();
            requests.forEach(CompletableFuture::join);
        }
        assertThat(rankings).hasValue(1);
    }

    @Test
    void theNumberKeptIsLimited() {
        for (int i = 0; i < SemanticSearchService.MAX_KEPT * 3; i++) {
            rank("query " + i, null);
        }

        assertThat(service.keptCount()).isPositive().isLessThanOrEqualTo(SemanticSearchService.MAX_KEPT);
    }

    /** Every request waiting for it gets the error, and the next one tries again. */
    @Test
    void aFailureReachesEveryoneWaitingAndIsNotKept() throws Exception {
        gate = new CountDownLatch(1);
        failing = true;
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            List<CompletableFuture<Void>> requests = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                requests.add(CompletableFuture.runAsync(() -> rank("hotel", null), threads));
            }
            gate.countDown();
            for (CompletableFuture<Void> request : requests) {
                assertThatThrownBy(request::join).hasCauseInstanceOf(SystemIssueException.class);
            }
        }
        assertThat(service.keptCount()).isZero();

        failing = false;
        int before = rankings.get();
        rank("hotel", null);
        rank("hotel", null);
        assertThat(rankings).hasValue(before + 1);
    }

    private void rank(String query, String folder, SearchConditionInput... conditions) {
        service.attributeKeys(query, List.of(conditions), null, folder);
    }

    private static SearchConditionInput condition(String value) {
        SearchConditionInput condition = new SearchConditionInput();
        condition.setName("content");
        condition.setOperation(SearchOperation.LIKE);
        condition.setValue(value);
        return condition;
    }
}
