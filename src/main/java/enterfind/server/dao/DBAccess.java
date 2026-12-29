package enterfind.server.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.postgresql.PGStatement;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowMapper;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import enterfind.server.exception.SystemIssueException;


/**
 * Wrapper bean for JdbcTemplate that provides database access throughout the application.
 * This centralizes database access and allows for easier testing and monitoring.
 * Includes automatic query performance evaluation that logs warnings for inefficient queries.
 * All queries have a configured timeout and will cleanly disconnect and throw an exception when exceeded.
 */
@Component
public class DBAccess {

    /**
     * Default query timeout in seconds. Queries exceeding this time will be cancelled
     * and throw a QueryTimeoutException with clean connection cleanup.
     */
    private static final int DEFAULT_QUERY_TIMEOUT_SECONDS = 30;

    /**
     * No timeout value for administrative operations like schema migrations and maintenance.
     * Setting to 0 means no timeout (unlimited).
     */
    private static final int NO_TIMEOUT = 0;

    /**
     * Rows changed per statement when there may be many. One statement for all of them can exceed the query
     * timeout: a single item can cascade to a few hundred rows (item_treatments, results, previews, vectors).
     */
    static final int BATCH_SIZE = 500;

    private final JdbcTemplate jdbcTemplate;
    private final QueryPerformanceEvaluator performanceEvaluator;

    public DBAccess(JdbcTemplate jdbcTemplate, QueryPerformanceEvaluator performanceEvaluator) {
        this.jdbcTemplate = jdbcTemplate;
        this.performanceEvaluator = performanceEvaluator;

        // Configure query timeout for all queries
        // Spring JDBC automatically handles connection cleanup when timeout occurs
        this.jdbcTemplate.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SECONDS);
    }

    /**
     * Executes an admin SQL statement on a dedicated connection with no query timeout.
     * Bypasses the shared JdbcTemplate entirely to avoid mutating its global timeout state.
     * Uses a direct DataSource connection so VACUUM and DDL can run outside any transaction.
     * @return the number of rows affected (0 for DDL/maintenance statements)
     */
    private int executeWithoutTimeout(String sql, Object... args) {
        DataSource dataSource = Objects.requireNonNull(jdbcTemplate.getDataSource());
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setQueryTimeout(NO_TIMEOUT);
            for (int i = 0; i < args.length; i++) {
                stmt.setObject(i + 1, args[i]);
            }
            return stmt.execute() ? 0 : stmt.getUpdateCount();
        } catch (SQLException e) {
            throw new SystemIssueException("Admin SQL execution failed", e);
        }
    }

    /**
     * Wraps a database operation with timeout exception handling.
     * Converts Spring's QueryTimeoutException to SystemIssueException.
     */
    private <T> T executeWithTimeout(java.util.function.Supplier<T> operation) {
        try {
            return operation.get();
        } catch (QueryTimeoutException e) {
            throw new SystemIssueException(
                "Query exceeded timeout of " + DEFAULT_QUERY_TIMEOUT_SECONDS + " seconds", e);
        }
    }

    /**
     * Wraps a void database operation with timeout exception handling.
     * Converts Spring's QueryTimeoutException to SystemIssueException.
     */
    private void executeWithTimeout(Runnable operation) {
        try {
            operation.run();
        } catch (QueryTimeoutException e) {
            throw new SystemIssueException(
                "Query exceeded timeout of " + DEFAULT_QUERY_TIMEOUT_SECONDS + " seconds", e);
        }
    }

    /**
     * Execute a SQL statement (DDL or non-query statement).
     * @throws SystemIssueException if execution exceeds timeout
     */
    public void execute(@NonNull String sql) {
        executeWithTimeout(() -> jdbcTemplate.execute(sql));
    }

    /**
     * Execute a SQL statement without any timeout for administrative operations.
     * Use this for schema migrations, VACUUM, ANALYZE, index creation, etc.
     * that are expected to take longer than the default 30-second timeout.
     * For parameterized DML (INSERT, UPDATE, DELETE), pass args to get the row count back.
     *
     * WARNING: Only use this for administrative operations that genuinely need
     * unlimited time. Normal application queries should use execute() / update() with timeout.
     * @return the number of rows affected (0 for DDL/maintenance statements)
     */
    public int executeAdmin(@NonNull String sql, Object... args) {
        return executeWithoutTimeout(sql, args);
    }

    /**
     * Execute an update statement (INSERT, UPDATE, DELETE).
     * @return the number of rows affected
     * @throws SystemIssueException if update exceeds timeout
     */
    public int update(@NonNull String sql, Object... args) {
        return executeWithTimeout(() -> jdbcTemplate.update(sql, args));
    }

    /**
     * Execute a batch update statement.
     * @return an array of the number of rows affected by each statement
     * @throws SystemIssueException if batch update exceeds timeout
     */
    public int[] batchUpdate(@NonNull String sql, @NonNull List<Object[]> batchArgs) {
        return executeWithTimeout(() -> jdbcTemplate.batchUpdate(sql, batchArgs));
    }

    /**
     * Query for a list of objects using a RowMapper.
     * Automatically evaluates query performance on first execution.
     * @throws SystemIssueException if query exceeds timeout
     */
    @NonNull
    public <T> List<T> query(@NonNull String sql, @NonNull RowMapper<T> rowMapper, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return Objects.requireNonNull(executeWithTimeout(() -> jdbcTemplate.query(sql, rowMapper, args)));
    }

    /**
     * Like {@link #query}, but PostgreSQL plans the query for these arguments every time. Otherwise, once a
     * connection has run it about ten times, PostgreSQL may settle on one plan for all arguments. For a query
     * whose best plan depends on them, that can be the difference between one second and a timeout.
     * @throws SystemIssueException if query exceeds timeout
     */
    @NonNull
    public <T> List<T> queryWithFreshPlan(@NonNull String sql, @NonNull RowMapper<T> rowMapper, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return queryWithPreparedStatement(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            // 0 means: never keep it as a prepared statement on the server.
            statement.unwrap(PGStatement.class).setPrepareThreshold(0);
            new ArgumentPreparedStatementSetter(args).setValues(statement);
            return statement;
        }, rowMapper);
    }

    /**
     * Query for a single object using a RowMapper.
     * Automatically evaluates query performance on first execution.
     * @throws SystemIssueException if query exceeds timeout
     */
    @Nullable
    public <T> T queryForObject(@NonNull String sql, @NonNull RowMapper<T> rowMapper, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return executeWithTimeout(() -> jdbcTemplate.queryForObject(sql, rowMapper, args));
    }

    /**
     * Query for a single object of a specific type.
     * Automatically evaluates query performance on first execution.
     * @throws SystemIssueException if query exceeds timeout
     */
    @Nullable
    public <T> T queryForObject(@NonNull String sql, @NonNull Class<T> requiredType, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return executeWithTimeout(() -> jdbcTemplate.queryForObject(sql, requiredType, args));
    }

    /**
     * Query for a list of objects of a specific type.
     * Automatically evaluates query performance on first execution.
     * @throws SystemIssueException if query exceeds timeout
     */
    @NonNull
    public <T> List<T> queryForList(@NonNull String sql, @NonNull Class<T> elementType, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return Objects.requireNonNull(executeWithTimeout(() -> jdbcTemplate.queryForList(sql, elementType, args)));
    }

    /**
     * Query for a list of maps (for dynamic column access).
     * Automatically evaluates query performance on first execution.
     * @throws SystemIssueException if query exceeds timeout
     */
    @NonNull
    public List<Map<String, Object>> queryForList(@NonNull String sql, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return Objects.requireNonNull(executeWithTimeout(() -> jdbcTemplate.queryForList(sql, args)));
    }

    /**
     * Query for a single row as a Map.
     * Automatically evaluates query performance on first execution.
     * @throws SystemIssueException if query exceeds timeout
     */
    @NonNull
    public Map<String, Object> queryForMap(@NonNull String sql, Object... args) {
        performanceEvaluator.evaluateIfNeeded(sql, args);
        return Objects.requireNonNull(executeWithTimeout(() -> jdbcTemplate.queryForMap(sql, args)));
    }


    /**
     * Query for a list of objects using a custom PreparedStatementCreator (e.g., for array parameters).
     * Use this for advanced cases like PostgreSQL array queries.
     * Suppresses null type safety warnings for advanced usage.
     * @throws SystemIssueException if query exceeds timeout
     */
    @NonNull
    public <T> List<T> queryWithPreparedStatement(
            PreparedStatementCreator psc,
            RowMapper<T> rowMapper) {
        // No performance evaluation here; caller should ensure this is needed
        return executeWithTimeout(() -> jdbcTemplate.query(psc, rowMapper));
    }

    /**
     * Execute an update using a custom PreparedStatementCreator (e.g., for array parameters).
     * Use this for advanced cases like PostgreSQL array parameters in DELETE/UPDATE statements.
     * @return the number of rows affected
     * @throws SystemIssueException if update exceeds timeout
     */
    public int updateWithPreparedStatement(PreparedStatementCreator psc) {
        // No performance evaluation here; caller should ensure this is needed
        return executeWithTimeout(() -> jdbcTemplate.update(psc));
    }

    /**
     * Update or delete the rows with these ids, {@link #BATCH_SIZE} at a time, so that each statement stays
     * inside the query timeout.
     *
     * <p>Called in a transaction, all batches belong to it. Otherwise <b>each batch is committed on its own</b>,
     * and one that fails leaves the earlier ones done: then running the operation again must finish the job.
     *
     * @param sql ends its parameters with the ids, as in {@code id = ANY(?)}
     * @param argsBeforeIds its other parameters
     * @return the number of rows affected by all batches
     * @throws SystemIssueException if a batch exceeds the timeout, or the thread is interrupted
     */
    public int updateInBatches(@NonNull List<String> ids, @NonNull String sql, Object... argsBeforeIds) {
        int[] affected = {0};
        forEachBatch(ids, batch -> affected[0] += updateWithPreparedStatement(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            for (int i = 0; i < argsBeforeIds.length; i++) {
                statement.setObject(i + 1, argsBeforeIds[i]);
            }
            statement.setArray(argsBeforeIds.length + 1, connection.createArrayOf("varchar", batch.toArray()));
            return statement;
        }));
        return affected[0];
    }

    /**
     * For a batch that takes more than one statement. Either gets through all ids or throws: a caller must
     * never go on to its next step with some of the rows still there.
     */
    static void forEachBatch(List<String> ids, Consumer<List<String>> action) {
        for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
            if (Thread.currentThread().isInterrupted()) {
                throw new SystemIssueException("Interrupted after " + from + " of " + ids.size() + " rows");
            }
            action.accept(ids.subList(from, Math.min(from + BATCH_SIZE, ids.size())));
        }
    }

    /**
     * Get the performance evaluator for testing or manual evaluation.
     */

    public QueryPerformanceEvaluator getPerformanceEvaluator() {
        return performanceEvaluator;
    }
}
