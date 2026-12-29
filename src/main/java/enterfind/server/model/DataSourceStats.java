package enterfind.server.model;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Statistics for a data source including total item count and treatment status counts.
 *
 * @param dataSourceId not part of the API; fields that are counted only on request need it
 */
public record DataSourceStats(
    String dataSourceId,
    int totalItems,
    List<TreatmentStatusCount> treatmentStatusCounts,
    DataSourceStatus dataSourceStatus,
    LocalDateTime dateLastScanned,
    int previewsToDo,
    int foldersWithProblems
) {}
