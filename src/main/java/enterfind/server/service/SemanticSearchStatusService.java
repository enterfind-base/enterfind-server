package enterfind.server.service;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import enterfind.server.dao.ChunkEmbeddingDao;
import enterfind.server.dao.Schema;
import enterfind.server.dao.SystemSettingsDao;
import enterfind.server.dao.TreatmentDao;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.ProviderEmbeddingSettings;
import enterfind.server.scan.treatment.BuiltInModelDownload;
import enterfind.server.scan.treatment.ProviderTextEmbeddingModel;
import enterfind.server.scan.treatment.TextEmbeddingModel;
import jakarta.annotation.PostConstruct;

/**
 * Works out whether semantic search can run and, if not, what the operator
 * should do next. Checked at startup, on demand ("Check again"), and when a vector query fails, so
 * installing pgvector needs no restart and losing it is noticed.
 *
 * <p>The extension is a dependency of semantic search only. Enterfind must boot and run everything else
 * without it, so nothing in {@code Schema.initializeSchema()} may fail when it is missing: create the
 * vector table only once the extension works.
 *
 * <h2>Two separate facts</h2>
 *
 * <ul>
 *   <li><b>Choice:</b> an administrator clicked Enable. Stored in SYSTEM_SETTINGS.</li>
 *   <li><b>Capability:</b> pgvector works in this database. Always detected, never stored: the
 *       database can be restored, moved or upgraded while Enterfind is stopped.</li>
 * </ul>
 *
 * <p>Neither implies the other. The installer switches the extension on for everyone, so treating
 * "extension present" as the choice would start a 430 MB model download nobody asked for. Without the
 * choice the status is {@link Status#NOT_ENABLED} even when pgvector works, and nothing is downloaded.
 *
 * <h2>Detecting pgvector</h2>
 *
 * <p>In this order, stopping at the first that applies:
 *
 * <ol>
 *   <li><b>Switched on?</b> A {@code vector} row in {@code pg_extension}. If so, run a real query, such
 *       as {@code SELECT '[1,0]'::halfvec <=> '[0,1]'::halfvec}. The row alone proves nothing: it lives in
 *       the database, while the library lives on the server, and a changed image or a PostgreSQL update
 *       can leave the library out. Row present but query failing is
 *       {@link Status#EXTENSION_NOT_INSTALLED}, with a detail message saying that pgvector was in use
 *       here and its files are now missing, and that stored vectors have not been deleted. Never react
 *       by dropping the extension or the table: {@code DROP EXTENSION ... CASCADE} deletes the
 *       vectors. An "undefined type" error means something else, and the detail message says which:
 *       pgvector is older than 0.7, which has no {@code halfvec}, or it is in a schema outside
 *       Enterfind's search path.</li>
 *   <li><b>Available?</b> A {@code vector} row in {@code pg_available_extensions}. Absent is
 *       {@link Status#EXTENSION_NOT_INSTALLED}; present is {@link Status#NOT_ENABLED},
 *       or {@link Status#ADMINISTRATOR_NEEDED} when the choice has been made, so that a restart while
 *       waiting for the database administrator doesn't look like nobody clicked Enable.</li>
 *   <li><b>Allowed to switch it on?</b> There is no reliable lookup (managed providers grant this in
 *       their own ways), so Enable tries {@code CREATE EXTENSION} and a permission error becomes
 *       {@link Status#ADMINISTRATOR_NEEDED}. Only Enable tries it, never startup. pgvector is not a
 *       trusted extension (still so in 1.0.0), so owning the database is not enough.</li>
 * </ol>
 *
 * <p>Enable stores the choice only when pgvector works or the user wasn't allowed to switch it on. If
 * pgvector isn't there at all, nothing is stored, so installing it later never starts the download.
 *
 * <p><b>A check that can't be completed changes nothing.</b> When the database itself isn't answering,
 * that says nothing about pgvector, so the last known status stands. Nothing re-checks by itself, so
 * storing a failure here would leave semantic search off after a short database outage.
 *
 * <h2>The model</h2>
 *
 * <p>Looked at only once the database is ready and the choice is made, so nothing is downloaded for
 * anyone who didn't click Enable. Startup, "Check again" and Enable each start the download if the model
 * isn't here, which makes Enable the Retry button too, and fetches the model again when a replaced
 * container lost it. {@link #currentStatus()} asks {@link BuiltInModelDownload} every time, because a
 * download finishes on its own.
 *
 * <p>Every check also looks for documents whose vectors come from another model
 * ({@link TreatmentDao#runAgainForOtherModels}), which is how a new built-in model takes over.
 *
 * <h2>The AI provider's model</h2>
 *
 * <p>When the settings name one, the built-in model plays no part: it isn't downloaded, and whether this
 * computer could run it doesn't matter. Settings without an address or API key are
 * {@link Status#PROVIDER_UNAVAILABLE}, never a switch to the built-in model.
 *
 * <p>A check asks the provider for one small vector. If that fails, semantic search pauses, and the
 * provider is asked again on its own: after {@link #FIRST_RETRY}, then less and less often, up to
 * {@link #LAST_RETRY}. There is no timer. The question "is it ready?" triggers the next try when one is
 * due, and the treatment processor asks it constantly. While the provider is thought to work, only a
 * failure leads to a check, so an outage is noticed by the first document or search that meets it.
 *
 * <p>A rate limit pauses without a check ({@link #checkAfter}): the small question would often succeed,
 * and the document would be blamed.
 *
 * <h2>At startup</h2>
 *
 * <ul>
 *   <li>Run after the ordinary schema work, and catch and log every failure of the check itself: it must
 *       never stop Enterfind from starting.</li>
 *   <li>Log one line with the pgvector version and the resulting status; WARN when semantic search was
 *       enabled and can no longer run.</li>
 *   <li>If pgvector works, create the vector table when it is missing, whatever the choice. Extension
 *       without table is normal after the installer or an administrator switched it on, and possible
 *       after a partial restore. "Check again" and Enable do the same. A table without its vector
 *       column counts as missing: {@code DROP EXTENSION ... CASCADE} removes only the column.</li>
 *   <li>If the table had to be created while EMBEDDINGS item treatments are DONE, their vectors are
 *       gone: mark those rows UPDATED, or the documents would look ready and never be found.</li>
 * </ul>
 *
 * <h2>While running</h2>
 *
 * <p>pgvector can break after startup. A vector query or save that fails triggers a re-check; for indexing,
 * {@link enterfind.server.scan.treatment.EmbeddingsTreatmentHandler#isOutage} does it. If
 * capability is gone, EMBEDDINGS rows stop being claimable and the row in hand goes back to pending
 * without raising its failure count, as in an AI provider outage
 * ({@link enterfind.server.scan.treatment.ProviderTextEmbeddingModel}): the fault is not the
 * document's. Searches do the same re-check ({@link SemanticSearchService}) and return a
 * {@link SystemIssueException} with the reason. If the re-check passes, it was an ordinary failure and is
 * counted as one. The claim query reads the last known status rather than probing on every claim.
 *
 * <h2>Getting pgvector, by install type</h2>
 *
 * <ul>
 *   <li><b>Compose:</b> new installs use {@code pgvector/pgvector:pg18}. Existing ones on
 *       {@code postgres:16-alpine} dump and restore into a new volume, which also avoids the index
 *       corruption of moving a volume between Alpine (musl) and Debian (glibc) collations.</li>
 *   <li><b>Installer</b> (separate repository): downloads published pgvector builds pinned by checksum,
 *       and switches the extension on as its own admin role, because Enterfind's role there is not
 *       allowed to. It never makes the Enable choice. The pgvector version differs by platform (0.8.6
 *       on Linux and macOS, 1.0.0 on Windows), so use only features found in both. No build exists for
 *       PostgreSQL 19 on Linux and macOS; those installs report
 *       {@link Status#EXTENSION_NOT_INSTALLED}.</li>
 *   <li><b>External or managed PostgreSQL:</b> the operator or provider installs it.</li>
 * </ul>
 *
 * <p>The official postgres image makes {@code POSTGRES_USER} a superuser, so Compose installs can
 * usually run {@code CREATE EXTENSION} themselves; managed databases may not, hence
 * {@link Status#ADMINISTRATOR_NEEDED}.
 *
 * <h2>Tests this needs</h2>
 *
 * <p>Startup with pgvector unavailable; available but not switched on; switched on without the table;
 * switched on with the library missing; working but not chosen (no download); the check itself throwing;
 * and loss while a document is being embedded (row pending, failure count unchanged).
 */
@Service
public class SemanticSearchStatusService {

    private static final Logger logger = LoggerFactory.getLogger(SemanticSearchStatusService.class);

    /** SYSTEM_SETTINGS key of the Enable choice. Absent means nobody clicked Enable. */
    static final String KEY_ENABLED = "SemanticSearchEnabled";

    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    private static final String UNDEFINED_OBJECT = "42704";

    private static final String NOT_INSTALLED_DETAIL =
            "The pgvector extension isn't installed on the PostgreSQL server.";
    private static final String BROKEN_DETAIL =
            "pgvector was switched on in this database, but the PostgreSQL server can no longer load it. Its "
            + "files are probably missing after an update or a changed image. Stored vectors have not been "
            + "deleted.";
    private static final String NOT_ON_SEARCH_PATH_DETAIL =
            "pgvector is switched on in this database, but in a schema that isn't on the search path of "
            + "Enterfind's database user.";
    private static final String TOO_OLD_DETAIL =
            "Semantic search needs pgvector 0.7 or newer, and this database uses %s. Update pgvector on the "
            + "PostgreSQL server, then have a database administrator run ALTER EXTENSION vector UPDATE; while "
            + "connected to Enterfind's database.";
    private static final String INCOMPLETE_DETAIL =
            "PostgreSQL lists pgvector but couldn't switch it on, so its installation is probably incomplete. "
            + "The server log has the error.";
    private static final String ADMINISTRATOR_DETAIL =
            "Enterfind's database user isn't allowed to switch pgvector on. A database administrator has to run "
            + "CREATE EXTENSION IF NOT EXISTS vector; while connected to Enterfind's database.";
    private static final String MODEL_MISSING_DETAIL =
            "The model's files were removed after they had been downloaded.";
    private static final String CHECK_FAILED_DETAIL =
            "Enterfind couldn't check the database for pgvector. The server log has the error.";

    /** Shown in Settings with the next step for each. A semantic search in any state but READY is a typed error, never a silent keyword search. */
    public enum Status {
        /** pgvector isn't on the server, or its files have gone since it was switched on. */
        EXTENSION_NOT_INSTALLED,
        /** pgvector is available, but no administrator has clicked Enable. It may already be switched on in the database. */
        NOT_ENABLED,
        /** Enable was tried and the database user isn't allowed to run CREATE EXTENSION. */
        ADMINISTRATOR_NEEDED,
        /** No provider embedding model is set, and this computer can't run the built-in one (Intel Macs, Windows on ARM, Linux with an old glibc). The detail says why. Enable never downloads it there. */
        BUILT_IN_MODEL_UNSUPPORTED,
        DOWNLOADING_MODEL,
        MODEL_DOWNLOAD_FAILED,
        /** The chosen provider isn't answering, or an embedding model is set but its connection isn't: {@link enterfind.server.model.AiCapabilityStatus#MISSING_CONNECTION}. */
        PROVIDER_UNAVAILABLE,
        READY
    }

    /** The status, and for the states that need explaining, a sentence saying why; null otherwise. */
    public record SemanticSearchStatus(Status status, String detail) {}

    static final Duration FIRST_RETRY = Duration.ofSeconds(10);
    static final Duration LAST_RETRY = Duration.ofSeconds(60);

    /**
     * The AI provider's embedding model, if the settings name one.
     *
     * @param problem why it can't be used right now; null while it is thought to work
     * @param retryAt when to ask it again after a problem, by {@link System#nanoTime}
     * @param retryAfter the wait that led to {@code retryAt}
     */
    private record Provider(ProviderEmbeddingSettings settings, String problem, long retryAt, Duration retryAfter) {

        static Provider working(ProviderEmbeddingSettings settings) {
            return new Provider(settings, null, 0, Duration.ZERO);
        }

        Provider failed(String problem, Duration firstRetry) {
            Duration wait = this.problem == null ? firstRetry : retryAfter.multipliedBy(2);
            wait = wait.compareTo(LAST_RETRY) > 0 ? LAST_RETRY : wait;
            return new Provider(settings, problem, System.nanoTime() + wait.toNanos(), wait);
        }

        boolean isRetryDue() {
            return problem != null && System.nanoTime() - retryAt >= 0;
        }
    }

    /** What the database says about pgvector, before the Enable choice is considered. */
    private enum Extension { WORKING, NOT_SWITCHED_ON, UNUSABLE }

    private record Detection(Extension extension, String version, String detail) {}

    private record Checked(String pgvectorVersion, boolean enabled) {}

    private final ChunkEmbeddingDao chunkEmbeddingDao;
    private final SystemSettingsDao systemSettingsDao;
    private final Schema schema;
    private final BuiltInModelDownload modelDownload;
    private final AiProviderFactory aiProviderFactory;
    private final TextEmbeddingModel model;
    private final TreatmentDao treatmentDao;

    /**
     * Checks run outside the caller's transaction. After a failed vector query that transaction is
     * already aborted, and every further statement in it would fail.
     */
    private final TransactionTemplate outsideTransaction;
    private final TransactionTemplate inTransaction;

    /** Without the model: READY here means that the database is ready and the choice is made. */
    private volatile SemanticSearchStatus database =
            new SemanticSearchStatus(Status.EXTENSION_NOT_INSTALLED, CHECK_FAILED_DETAIL);

    /** Null while the built-in model is used. */
    private volatile Provider provider;

    /** Shorter in tests. */
    Duration firstRetry = FIRST_RETRY;

    /** Set while the provider is being asked again in the background. */
    private final AtomicBoolean retrying = new AtomicBoolean();

    /** Takes {@link Schema} so that the ordinary schema work is done before {@link #checkAtStartup()}. */
    public SemanticSearchStatusService(ChunkEmbeddingDao chunkEmbeddingDao, SystemSettingsDao systemSettingsDao,
            Schema schema, BuiltInModelDownload modelDownload, PlatformTransactionManager transactionManager,
            AiProviderFactory aiProviderFactory, TextEmbeddingModel model, TreatmentDao treatmentDao) {
        this.chunkEmbeddingDao = chunkEmbeddingDao;
        this.systemSettingsDao = systemSettingsDao;
        this.schema = schema;
        this.modelDownload = modelDownload;
        this.aiProviderFactory = aiProviderFactory;
        this.model = model;
        this.treatmentDao = treatmentDao;
        this.outsideTransaction = new TransactionTemplate(transactionManager);
        this.outsideTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        this.inTransaction = new TransactionTemplate(transactionManager);
    }

    @PostConstruct
    void checkAtStartup() {
        try {
            // Without asking the provider, which could take a while. If it is down, the first document or
            // search finds out.
            check(false);
        } catch (RuntimeException e) {
            logger.warn("Could not check whether semantic search can run; everything else is unaffected", e);
        }
    }

    /**
     * The last known status. Never waits for the database or the network, so it is safe to ask on every
     * request.
     */
    public SemanticSearchStatus currentStatus() {
        SemanticSearchStatus known = database;
        if (known.status() != Status.READY) {
            return known;
        }
        Provider chosen = provider;
        if (chosen != null) {
            if (!chosen.settings().isComplete()) {
                return new SemanticSearchStatus(Status.PROVIDER_UNAVAILABLE, chosen.settings().missingDetail());
            }
            if (chosen.isRetryDue() && retrying.compareAndSet(false, true)) {
                Thread.ofVirtual().name("embedding-provider-retry").start(this::retryProvider);
            }
            return chosen.problem() == null ? known
                    : new SemanticSearchStatus(Status.PROVIDER_UNAVAILABLE, chosen.problem());
        }
        BuiltInModelDownload.DownloadStatus download = modelDownload.status();
        return switch (download.state()) {
            case UNSUPPORTED -> new SemanticSearchStatus(Status.BUILT_IN_MODEL_UNSUPPORTED, download.error());
            case DOWNLOADING -> new SemanticSearchStatus(Status.DOWNLOADING_MODEL, null);
            case FAILED -> new SemanticSearchStatus(Status.MODEL_DOWNLOAD_FAILED, download.error());
            case MISSING -> new SemanticSearchStatus(Status.MODEL_DOWNLOAD_FAILED, MODEL_MISSING_DETAIL);
            case DOWNLOADED -> known;
        };
    }

    /** Why semantic search can't be used, in words for the user; empty when it is ready. */
    public Optional<String> whyUnavailable() {
        SemanticSearchStatus current = currentStatus();
        String reason = switch (current.status()) {
            case READY -> null;
            case NOT_ENABLED -> "An administrator hasn't enabled it.";
            case DOWNLOADING_MODEL -> "The embedding model is still being downloaded.";
            case MODEL_DOWNLOAD_FAILED -> "The embedding model couldn't be downloaded. " + current.detail();
            case EXTENSION_NOT_INSTALLED, ADMINISTRATOR_NEEDED, BUILT_IN_MODEL_UNSUPPORTED, PROVIDER_UNAVAILABLE ->
                    current.detail();
        };
        return Optional.ofNullable(reason)
                .map(it -> "Semantic search isn't ready. " + it + " See Settings → Semantic search.");
    }

    /**
     * Look at the database and the AI provider again: for "Check again", and after a failure.
     *
     * @throws SystemIssueException if the check couldn't be completed; the last known status then stands
     */
    public SemanticSearchStatus check() {
        return check(true);
    }

    private synchronized SemanticSearchStatus check(boolean askProvider) {
        Checked checked = outsideTransaction.execute(tx -> {
            try {
                return publish(detect(), isEnabled());
            } catch (RuntimeException e) {
                throw new SystemIssueException("Could not check the database for pgvector", e);
            }
        });
        // Not in there, because that would hold a database connection while waiting for the provider.
        return prepareModel(checked, askProvider);
    }

    /**
     * Something failed that needed pgvector or the model. Find out whether either has gone; afterwards
     * {@link #whyUnavailable()} knows. Never throws.
     */
    public void checkAfter(Throwable failure) {
        Provider chosen = provider;
        if (chosen != null && failure instanceof ProviderTextEmbeddingModel.RateLimitedException) {
            if (provider == chosen) {
                provider = chosen.failed(failure.getMessage(), firstRetry);
            }
            logger.warn("Semantic search pauses: {}", failure.getMessage());
            return;
        }
        try {
            check();
        } catch (RuntimeException e) {
            // The database isn't answering, so the last known status stands.
            logger.warn("Could not check semantic search after a failure", e);
        }
    }

    /** To be called when an AI setting has changed. Checks only if it matters for embeddings. */
    public void settingsChanged() {
        Provider before = provider;
        if (!aiProviderFactory.embeddingSettings().equals(Optional.ofNullable(before).map(Provider::settings))) {
            try {
                check();
            } catch (RuntimeException e) {
                logger.warn("Could not check semantic search after a change of the AI settings", e);
            }
        }
    }

    private void retryProvider() {
        try {
            check();
        } catch (RuntimeException e) {
            logger.warn("Could not check semantic search", e);
        } finally {
            retrying.set(false);
        }
    }

    /**
     * An administrator's Enable click: switch pgvector on if it isn't yet, store the choice, and start
     * downloading the model. Also the way to retry a failed download.
     *
     * @throws SystemIssueException if the database isn't answering
     */
    public synchronized SemanticSearchStatus enable() {
        Checked checked = outsideTransaction.execute(tx -> {
            try {
                Detection detection = detect();
                if (detection.extension() == Extension.NOT_SWITCHED_ON) {
                    detection = switchOn(detection);
                }
                if (detection.extension() != Extension.UNUSABLE) {
                    systemSettingsDao.setSetting(KEY_ENABLED, "true");
                }
                return publish(detection, isEnabled());
            } catch (RuntimeException e) {
                throw new SystemIssueException("Could not enable semantic search", e);
            }
        });
        return prepareModel(checked, true);
    }

    private boolean isEnabled() {
        return systemSettingsDao.getSetting(KEY_ENABLED).map(Boolean::parseBoolean).orElse(false);
    }

    private Detection detect() {
        Optional<String> version = chunkEmbeddingDao.findExtensionVersion();
        if (version.isEmpty()) {
            return chunkEmbeddingDao.isExtensionAvailable()
                    ? new Detection(Extension.NOT_SWITCHED_ON, null, null)
                    : new Detection(Extension.UNUSABLE, null, NOT_INSTALLED_DETAIL);
        }
        try {
            chunkEmbeddingDao.runTestQuery();
        } catch (RuntimeException e) {
            if (isDatabaseFault(e)) {
                throw e;
            }
            logger.warn("pgvector {} is switched on but its test query failed: {}", version.get(), rootMessage(e));
            String detail = BROKEN_DETAIL;
            if (UNDEFINED_OBJECT.equals(sqlState(e))) {
                detail = hasNoHalfPrecision(version.get()) ? TOO_OLD_DETAIL.formatted(version.get())
                        : NOT_ON_SEARCH_PATH_DETAIL;
            }
            return new Detection(Extension.UNUSABLE, version.get(), detail);
        }
        inTransaction.executeWithoutResult(tx -> schema.createChunkEmbeddingsTable());
        return new Detection(Extension.WORKING, version.get(), null);
    }

    /** pgvector has the {@code halfvec} type since 0.7.0. */
    private static boolean hasNoHalfPrecision(String pgvectorVersion) {
        return pgvectorVersion.matches("0\\.[0-6](\\..*)?");
    }

    /** @return the new state; unchanged if the database user isn't allowed to switch pgvector on */
    private Detection switchOn(Detection before) {
        try {
            chunkEmbeddingDao.createExtension();
        } catch (RuntimeException e) {
            if (isDatabaseFault(e)) {
                throw e;
            }
            logger.warn("Could not switch pgvector on: {}", rootMessage(e));
            return INSUFFICIENT_PRIVILEGE.equals(sqlState(e))
                    ? before
                    : new Detection(Extension.UNUSABLE, null, INCOMPLETE_DETAIL);
        }
        return detect();
    }

    /** What the database says, and which model the settings choose. */
    private Checked publish(Detection detection, boolean enabled) {
        ProviderEmbeddingSettings chosen = aiProviderFactory.embeddingSettings().orElse(null);
        Provider known = provider;
        if (chosen == null) {
            provider = null;
        } else if (known == null || !known.settings().equals(chosen)) {
            provider = Provider.working(chosen);
        }
        database = switch (detection.extension()) {
            case UNUSABLE -> new SemanticSearchStatus(Status.EXTENSION_NOT_INSTALLED, detection.detail());
            case NOT_SWITCHED_ON -> enabled
                    ? new SemanticSearchStatus(Status.ADMINISTRATOR_NEEDED, ADMINISTRATOR_DETAIL)
                    : new SemanticSearchStatus(Status.NOT_ENABLED, null);
            case WORKING -> new SemanticSearchStatus(enabled ? Status.READY : Status.NOT_ENABLED, null);
        };
        return new Checked(detection.version() == null ? "not switched on" : detection.version(), enabled);
    }

    /** With the database ready, see to the model: fetch the built-in one, or ask the provider. */
    private SemanticSearchStatus prepareModel(Checked checked, boolean askProvider) {
        boolean ready = database.status() == Status.READY;
        Provider chosen = provider;
        if (ready && chosen == null) {
            modelDownload.start();
        } else if (ready && askProvider && chosen.settings().isComplete()) {
            provider = ask(chosen);
        }
        SemanticSearchStatus current = currentStatus();
        String modelName = chosen == null ? "built-in model" : chosen.settings().toString();
        if (checked.enabled() && current.status() != Status.READY && current.status() != Status.DOWNLOADING_MODEL) {
            logger.warn("Semantic search is enabled but can't run: {} (pgvector {}, {})", current.status(),
                    checked.pgvectorVersion(), modelName);
        } else {
            logger.info("Semantic search: {} (pgvector {}, {})", current.status(), checked.pgvectorVersion(),
                    modelName);
        }
        if (current.status() == Status.READY) {
            requeueOtherModels();
        }
        return current;
    }

    private void requeueOtherModels() {
        try {
            int others = treatmentDao.runAgainForOtherModels(model.identity());
            if (others > 0) {
                logger.info("{} document(s) have vectors of another model and are processed again", others);
            }
        } catch (RuntimeException e) {
            logger.warn("Could not look for vectors of another model; the next check tries again", e);
        }
    }

    private Provider ask(Provider chosen) {
        try {
            new ProviderTextEmbeddingModel(chosen.settings()).embedQuery("test");
            return Provider.working(chosen.settings());
        } catch (RuntimeException e) {
            // It is asked again every minute, so only the first failure in a row gets a stack trace.
            if (chosen.problem() == null) {
                logger.warn("The AI provider can't be used for embeddings", e);
            }
            return chosen.failed(e.getMessage(), firstRetry);
        }
    }

    /**
     * Whether a failure is the database's rather than pgvector's: no SQL error at all (a timeout, no free
     * connection), or a connection (08), resources (53) or shutdown and cancellation (57) error.
     */
    private static boolean isDatabaseFault(RuntimeException e) {
        String state = sqlState(e);
        return state == null || state.startsWith("08") || state.startsWith("53") || state.startsWith("57");
    }

    private static String sqlState(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root.getMessage();
    }
}
