package enterfind.server.model;

/**
 * Status of a data source
 */
public enum DataSourceStatus {
    /**
     * Neither scanned nor processed. Items can be waiting for something that is missing, such as a model.
     */
    IDLE,

    /**
     * Data source is currently being scanned, whether or not items are processed meanwhile
     */
    SCANNING,

    /**
     * Not being scanned, but items are being processed, or are waiting and can be. Can be up to 10 seconds behind.
     */
    PROCESSING
}
