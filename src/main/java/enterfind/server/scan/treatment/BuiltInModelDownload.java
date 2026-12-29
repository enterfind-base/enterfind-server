package enterfind.server.scan.treatment;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.google.common.base.Throwables;

/**
 * The files of {@link BuiltInTextEmbeddingModel}: whether this computer can use them, whether they are
 * here, and fetching them in the background.
 *
 * <p>Nothing is fetched until {@link #start()} is called, which only
 * {@link enterfind.server.service.SemanticSearchStatusService} does, once an administrator has clicked
 * Enable. Loading the model never downloads: a search must not turn into a 430 MB transfer.
 *
 * <p>Files are pinned by SHA-256 and cached by it, so once they are here the host is never contacted
 * again. A failed download is not retried by itself; Enable, "Check again" and a restart retry it.
 */
@Component
public class BuiltInModelDownload {

    private static final Logger logger = LoggerFactory.getLogger(BuiltInModelDownload.class);

    /** A file at a fixed revision. */
    record PinnedFile(String url, String sha256, String fileName) {}

    public enum State {
        /** The model's native libraries don't work on this computer, so it is never downloaded. */
        UNSUPPORTED,
        /** Not here, and nobody has asked for it since Enterfind started. */
        MISSING,
        DOWNLOADING,
        FAILED,
        DOWNLOADED
    }

    /** @param error why it failed or isn't supported, for an administrator; null in the other states */
    public record DownloadStatus(State state, String error) {
        private static DownloadStatus of(State state) {
            return new DownloadStatus(state, null);
        }
    }

    /** What the tokenizer library of DJL 0.36.0 was built against. ONNX Runtime 1.21.1 needs only 2.27. */
    private static final int GLIBC_MAJOR = 2;
    private static final int GLIBC_MINOR = 34;

    private final PinnedFile model;
    private final PinnedFile tokenizer;
    /** Asked on first use, so that nothing native runs for those who don't use the built-in model. */
    private final Supplier<Optional<String>> platformCheck;

    /** Why the model can't run here; empty if nothing speaks against it, null before the first check. */
    private volatile Optional<String> unsupported;

    /** DOWNLOADING, FAILED or MISSING. Whether the files are here is always read from disk. */
    private volatile DownloadStatus lastAttempt = DownloadStatus.of(State.MISSING);

    @Autowired
    public BuiltInModelDownload() {
        this(BuiltInTextEmbeddingModel.MODEL_FILE, BuiltInTextEmbeddingModel.TOKENIZER_FILE,
                () -> whyUnsupported(System.getProperty("os.name"), System.getProperty("os.arch"), Glibc::version));
    }

    /** For tests: other files, or another kind of computer. */
    BuiltInModelDownload(PinnedFile model, PinnedFile tokenizer, Supplier<Optional<String>> platformCheck) {
        this.model = model;
        this.tokenizer = tokenizer;
        this.platformCheck = platformCheck;
    }

    /**
     * Why the native libraries can't run on this computer; empty if they can, as far as can be told.
     *
     * @param glibcVersion see {@link Glibc#version}; asked only on Linux
     */
    static Optional<String> whyUnsupported(String osName, String osArch, Supplier<Optional<String>> glibcVersion) {
        if (!isSupportedPlatform(osName, osArch)) {
            return Optional.of("The built-in embedding model isn't available for " + osName + " on " + osArch + ".");
        }
        if (!osName.toLowerCase(Locale.ROOT).startsWith("linux")) {
            return Optional.empty();
        }
        try {
            Optional<String> version = glibcVersion.get();
            if (version.isPresent() && Glibc.isAtLeast(version.get(), GLIBC_MAJOR, GLIBC_MINOR)) {
                return Optional.empty();
            }
            return Optional.of("The built-in embedding model needs glibc " + GLIBC_MAJOR + "." + GLIBC_MINOR
                    + " or newer (Ubuntu 22.04, Debian 12), and this computer has "
                    + version.map(it -> "glibc " + it).orElse("a different C library") + ".");
        } catch (RuntimeException e) {
            // Then loading the model finds out: see reportUnusable.
            logger.warn("Could not check whether this computer can run the built-in embedding model", e);
            return Optional.empty();
        }
    }

    /**
     * Whether both native libraries (the tokenizer's and ONNX Runtime's) have a build for this
     * computer. Decided by name, not by trying: a missing library throws, but an unsupported CPU
     * instruction kills the whole JVM. In DJL 0.36.0 that leaves out Intel Macs and Windows on ARM. A build
     * can still need a newer Linux than this one: {@link #whyUnsupported} checks that too.
     */
    static boolean isSupportedPlatform(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        boolean x64 = osArch.equals("amd64") || osArch.equals("x86_64");
        boolean arm64 = osArch.equals("aarch64") || osArch.equals("arm64");
        if (os.startsWith("mac")) {
            return arm64;
        }
        if (os.startsWith("windows")) {
            return x64;
        }
        return os.startsWith("linux") && (x64 || arm64);
    }

    public DownloadStatus status() {
        Optional<String> reason = whyUnsupported();
        if (reason.isPresent()) {
            return new DownloadStatus(State.UNSUPPORTED, reason.get());
        }
        // Before the disk: with one file cached and the other on its way, both answers must agree.
        DownloadStatus attempt = lastAttempt;
        if (attempt.state() == State.DOWNLOADING) {
            return attempt;
        }
        return isHere(model) && isHere(tokenizer) ? DownloadStatus.of(State.DOWNLOADED) : attempt;
    }

    private Optional<String> whyUnsupported() {
        Optional<String> known = unsupported;
        if (known == null) {
            synchronized (this) {
                if (unsupported == null) {
                    unsupported = platformCheck.get();
                }
                known = unsupported;
            }
        }
        return known;
    }

    /**
     * The native libraries are here but don't load. That lasts until a restart, because Java doesn't try
     * again, so until then this computer counts as unsupported. Otherwise every document would fail for it.
     */
    synchronized void reportUnusable(Throwable failure) {
        if (whyUnsupported().isEmpty()) {
            Throwable root = Throwables.getRootCause(failure);
            unsupported = Optional.of("A library of the built-in embedding model couldn't be loaded. If you fix "
                    + "the cause, restart Enterfind. The error was: "
                    + (root.getMessage() == null ? root : root.getMessage()));
        }
    }

    /** Fetch in the background whatever isn't here yet. Does nothing when there is nothing to do. */
    public synchronized void start() {
        State state = status().state();
        if (state == State.UNSUPPORTED || state == State.DOWNLOADING || state == State.DOWNLOADED) {
            return;
        }
        lastAttempt = DownloadStatus.of(State.DOWNLOADING);
        Thread.ofPlatform().daemon().name("embedding-model-download").start(this::download);
    }

    private void download() {
        logger.info("Downloading the built-in embedding model...");
        for (PinnedFile file : List.of(tokenizer, model)) {
            try {
                TreatmentUtils.ensureFileCachedByHash(file.url(), file.sha256(), file.fileName());
            } catch (Exception | Error e) {
                // Errors too: anything uncaught would leave the status at "downloading" for good.
                logger.error("Could not download the built-in embedding model from {}", file.url(), e);
                lastAttempt = new DownloadStatus(State.FAILED, describe(e, file));
                return;
            }
        }
        lastAttempt = DownloadStatus.of(State.MISSING);
        logger.info("Built-in embedding model downloaded");
    }

    private static String describe(Throwable e, PinnedFile file) {
        String host = URI.create(file.url()).getHost();
        return switch (e) {
            case UnknownHostException _ -> "The address " + host + " couldn't be found.";
            case SocketTimeoutException _ -> host + " didn't answer in time.";
            case AccessDeniedException denied -> "Enterfind isn't allowed to write to " + denied.getFile() + ".";
            case IOException io when io.getMessage() != null -> io.getMessage();
            default -> e.toString();
        };
    }

    private static boolean isHere(PinnedFile file) {
        return TreatmentUtils.isFileCachedByHash(file.sha256(), file.fileName());
    }

    /** @throws IllegalStateException if the files aren't here */
    Path modelDirectory() {
        requireHere();
        return TreatmentUtils.MODEL_CACHE_DIR.resolve(model.sha256());
    }

    /** @throws IllegalStateException if the files aren't here */
    Path tokenizerFile() {
        requireHere();
        return TreatmentUtils.MODEL_CACHE_DIR.resolve(tokenizer.sha256()).resolve(tokenizer.fileName());
    }

    private void requireHere() {
        State state = status().state();
        if (state != State.DOWNLOADED) {
            throw new IllegalStateException("The built-in embedding model can't be used: " + state);
        }
    }
}
