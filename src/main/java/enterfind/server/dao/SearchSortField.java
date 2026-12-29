package enterfind.server.dao;

/** What search results are sorted by. Which are allowed depends on the {@link SearchMode}. */
public enum SearchSortField {
    /** Closest in meaning first. */
    RELEVANCE,
    /** By modified date. */
    MODIFIED
}
