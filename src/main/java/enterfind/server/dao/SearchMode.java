package enterfind.server.dao;

import java.util.List;

import enterfind.server.exception.InvalidArgumentException;
import enterfind.server.scan.Treatments;

/** What a search string means. The two modes are never mixed, and neither falls back to the other. */
public enum SearchMode {
    /** The words are looked for in attributes and document text. */
    KEYWORD(SearchSortField.MODIFIED, Treatments.CONTENT, Treatments.OCR),
    /** The whole string is a description, and the documents closest to it in meaning are returned. */
    SEMANTIC(SearchSortField.RELEVANCE, Treatments.EMBEDDINGS);

    private final SearchSortField defaultSort;
    private final List<Treatments> textTreatments;

    SearchMode(SearchSortField defaultSort, Treatments... textTreatments) {
        this.defaultSort = defaultSort;
        this.textTreatments = List.of(textTreatments);
    }

    /** What has to run before this kind of search finds a document by its text. */
    public List<Treatments> textTreatments() {
        return textTreatments;
    }

    /** What to sort by, given what the caller asked for, which may be nothing. */
    public SearchSortField sortBy(SearchSortField requested) {
        if (requested == null) {
            return defaultSort;
        }
        if (this == KEYWORD && requested == SearchSortField.RELEVANCE) {
            throw new InvalidArgumentException("Sorting by RELEVANCE needs searchMode SEMANTIC");
        }
        return requested;
    }

    /** A semantic search has nothing to rank by without a search string. */
    public void requireSearchString(String searchString) {
        if (this == SEMANTIC && (searchString == null || searchString.isBlank())) {
            throw new InvalidArgumentException("A semantic search needs a search string");
        }
    }
}
