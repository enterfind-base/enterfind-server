package enterfind.server.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;

import enterfind.server.dao.ChunkEmbeddingDao;
import enterfind.server.dao.SearchDAO;
import enterfind.server.dao.SearchMode;
import enterfind.server.dao.SearchSortField;
import enterfind.server.dao.SortDirection;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.exception.InvalidArgumentException;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.FacetValue;
import enterfind.server.model.ItemTreatment;
import enterfind.server.model.SearchCondition;
import enterfind.server.model.SemanticMatch;
import enterfind.server.model.input.SearchConditionInput;
import enterfind.server.scan.Item;
import enterfind.server.scan.treatment.TextEmbeddingModel;

/**
 * Searches by meaning: the query becomes a vector, and the {@link ChunkEmbeddingDao#TOP_N} closest
 * documents among those the filters admit are the result. Everything here (results, paging, facets,
 * attribute keys) describes that same ranked list.
 *
 * <p><b>The ranked list is kept for a minute.</b> A search page asks for results, facets and keys in
 * separate requests, usually at the same moment, and paging asks again. Without this, each of them would
 * embed the query and compare it with every chunk. Requests that arrive while the list is being made wait
 * for it. The price is that a document finished a moment ago can be missing for up to a minute; deleted
 * ones are left out at once, because items are read afresh.
 *
 * <p><b>It never falls back to keyword search.</b> When semantic search can't run, the caller gets a
 * {@link SystemIssueException} saying why.
 */
@Service
public class SemanticSearchService {

    private static final Logger logger = LoggerFactory.getLogger(SemanticSearchService.class);

    static final Duration KEEP = Duration.ofMinutes(1);
    /** Reached only by many different searches within a minute; then some go early. */
    static final int MAX_KEPT = 200;
    /** One pair of double quotes, straight or typographic, around the whole string. */
    private static final Pattern QUOTED = Pattern.compile("[\"\u201C\u201D\u201E]([^\"\u201C\u201D\u201E]*)[\"\u201C\u201D]",
            Pattern.DOTALL);

    /**
     * All that decides a ranking. The model is in it, so changing it takes effect at once. So does changing
     * only its query prefix, which gives another model object with the same identity.
     */
    private record Search(String query, List<SearchCondition> conditions, String name, String folder,
            TextEmbeddingModel model, String modelIdentity) {}

    /**
     * Asynchronous because the ordinary kind ranks while holding a lock that unrelated searches may need.
     * It drops failed rankings by itself.
     */
    private final AsyncCache<Search, List<SemanticMatch>> kept;

    private final SearchDAO searchDAO;
    private final TreatmentDao treatmentDao;
    private final TextEmbeddingModel selectedModel;
    private final SemanticSearchStatusService statusService;

    @Autowired
    public SemanticSearchService(SearchDAO searchDAO, TreatmentDao treatmentDao, TextEmbeddingModel model,
            SemanticSearchStatusService statusService) {
        this(searchDAO, treatmentDao, model, statusService, System::nanoTime);
    }

    SemanticSearchService(SearchDAO searchDAO, TreatmentDao treatmentDao, TextEmbeddingModel model,
            SemanticSearchStatusService statusService, LongSupplier clock) {
        this.searchDAO = searchDAO;
        this.treatmentDao = treatmentDao;
        this.selectedModel = model;
        this.statusService = statusService;
        this.kept = Caffeine.newBuilder()
                .expireAfterWrite(KEEP)
                .maximumSize(MAX_KEPT)
                .ticker(clock::getAsLong)
                .buildAsync();
    }

    /** All results, at most {@link ChunkEmbeddingDao#TOP_N}, sorted. Paging is up to the caller. */
    public List<Item> search(String query, List<SearchConditionInput> conditions, String name, String folder,
            SearchSortField sortBy, SortDirection direction) {
        List<SemanticMatch> ranking = rank(query, conditions, name, folder);
        Map<String, Item> found = new HashMap<>();
        for (Item item : searchDAO.findItems(ids(ranking))) {
            found.put(item.getId(), item);
        }
        List<Item> items = new ArrayList<>(found.size());
        for (SemanticMatch match : ranking) {
            Item item = found.get(match.itemId());
            if (item != null) {
                item.setSemanticMatch(match);
                items.add(item);
            }
        }
        if (sortBy == SearchSortField.MODIFIED) {
            // As in keyword search, where PostgreSQL counts a missing date as the latest.
            Comparator<Item> byDate = Comparator
                    .comparing(Item::getTimeModified, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(Item::getId);
            items.sort(direction == SortDirection.ASC ? byDate : Collections.reverseOrder(byDate));
        }
        return items;
    }

    public List<FacetValue> facetValues(String key, String query, List<SearchConditionInput> conditions,
            String name, String folder) {
        return searchDAO.getFacetValuesOfItems(key, ids(rank(query, conditions, name, folder)));
    }

    public List<String> attributeKeys(String query, List<SearchConditionInput> conditions, String name,
            String folder) {
        return searchDAO.getItemAttributeKeysOfItems(ids(rank(query, conditions, name, folder)));
    }

    /** The text of an item's best chunk, or null if the document's text has changed since it was ranked. */
    public String matchedChunk(SemanticMatch match) {
        String text = treatmentDao.getExtractedText(match.itemId(), match.chunkEnd());
        // In this order: a version that is still the same now was the same while the text was read.
        boolean unchanged = treatmentDao.getItemTreatmentById(match.itemTreatmentId())
                .map(ItemTreatment::getVersion).filter(version -> version == match.version()).isPresent();
        return unchanged && match.chunkEnd() <= text.length()
                ? text.substring(match.chunkStart(), match.chunkEnd())
                : null;
    }

    private static List<String> ids(List<SemanticMatch> ranking) {
        return ranking.stream().map(SemanticMatch::itemId).toList();
    }

    /**
     * The search string without quotes around all of it. They mean an exact phrase in a keyword search and
     * nothing here, but the model would read them as part of the text and give quite different results.
     * Quotes inside the string stay.
     */
    static String withoutSurroundingQuotes(String searchString) {
        if (searchString == null) {
            return null;
        }
        Matcher quoted = QUOTED.matcher(searchString.strip());
        return quoted.matches() ? quoted.group(1).strip() : searchString.strip();
    }

    private List<SemanticMatch> rank(String searchString, List<SearchConditionInput> conditions, String name,
            String folder) {
        String query = withoutSurroundingQuotes(searchString);
        SearchMode.SEMANTIC.requireSearchString(query);
        if (query.length() > SearchDAO.MAX_STRING_LENGTH) {
            throw new InvalidArgumentException(
                    "SearchString parameter exceeds maximum length of " + SearchDAO.MAX_STRING_LENGTH + " characters");
        }
        requireReady();

        List<SearchConditionInput> conds = conditions == null ? List.of() : conditions;
        TextEmbeddingModel model = selectedModel.snapshot();
        Search search = new Search(query, conds.stream()
                .map(c -> new SearchCondition(c.getName(), c.getOperation(), c.getValue())).toList(),
                name, folder, model, model.identity());
        CompletableFuture<List<SemanticMatch>> mine = new CompletableFuture<>();
        CompletableFuture<List<SemanticMatch>> current = kept.get(search, (key, executor) -> mine);
        if (current == mine) {
            // Ranked on this request's own thread. Whatever happens, the others waiting must be told.
            try {
                mine.complete(rankNow(search, conds));
            } catch (Throwable e) {
                mine.completeExceptionally(e);
            }
        }
        try {
            return current.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SystemIssueException("The search was interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new SystemIssueException("The semantic search failed", e.getCause());
        }
    }

    /** How many rankings are held, after any clean-up that is due. */
    long keptCount() {
        kept.synchronous().cleanUp();
        return kept.synchronous().estimatedSize();
    }

    private List<SemanticMatch> rankNow(Search search, List<SearchConditionInput> conditions) {
        try {
            return searchDAO.findNearestItems(conditions, search.name(), search.folder(),
                    search.model().embedQuery(search.query()), search.modelIdentity());
        } catch (InvalidArgumentException e) {
            throw e;
        } catch (TextEmbeddingModel.TextTooLongException e) {
            throw new InvalidArgumentException("SearchString is too long for the embedding model");
        } catch (RuntimeException e) {
            logger.warn("A semantic search failed", e);
            // pgvector or the model may have gone; if so, say that rather than what broke.
            statusService.checkAfter(e);
            requireReady();
            throw new SystemIssueException("The semantic search failed. The server log has the error.", e);
        }
    }

    private void requireReady() {
        statusService.whyUnavailable().ifPresent(reason -> {
            throw new SystemIssueException(reason);
        });
    }
}
