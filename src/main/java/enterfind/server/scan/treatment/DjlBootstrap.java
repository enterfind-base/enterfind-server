package enterfind.server.scan.treatment;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Serializes the one-time initialization of DJL's model-zoo classes, turns off the network requests
 * DJL makes on its own ({@link #keepDjlOffTheNetwork}), and makes ONNX Runtime its only engine in use
 * ({@link #useOnlyOnnxRuntime}).
 *
 * <p>{@code DefaultModelZoo} extends {@code ModelZoo}, and {@code ModelZoo.<clinit>} constructs a
 * {@code DefaultModelZoo} while registering the default zoo provider. When two threads touch DJL
 * for the first time concurrently, each can end up owning one of the two class-initialization
 * monitors and waiting for the other:
 *
 * <pre>
 *   Thread A: ModelZoo.&lt;clinit&gt; -&gt; new DefaultModelZoo() -&gt; waits for DefaultModelZoo init
 *   Thread B: DefaultModelZoo init -&gt; needs superclass ModelZoo -&gt; waits for ModelZoo init
 * </pre>
 *
 * <p>The result is a permanent deadlock. It is not reported by the JVM's deadlock detector (that
 * only finds monitor cycles, not class-init cycles), and threads waiting on a class-init monitor
 * are not interruptible, so no watchdog can recover them. The process must be restarted.
 *
 * <p>Per-handler locks cannot prevent this: the model instances are per-handler, but DJL's zoo
 * bootstrap is global. This class provides the one global gate. Initializing {@code ModelZoo} from
 * a single thread is safe because the recursive superclass initialization that follows happens on
 * that same thread, which the JVM permits (JLS 12.4.2).
 */
@Component
public class DjlBootstrap {

    private static final Logger logger = LoggerFactory.getLogger(DjlBootstrap.class);

    private static final Object INIT_LOCK = new Object();
    private static volatile boolean initialized = false;

    /**
     * Warm DJL at startup, on the single-threaded Spring initialization path, so the first
     * concurrent treatment threads always find the classes already initialized.
     */
    @PostConstruct
    public void warmUp() {
        ensureInitialized();
    }

    /**
     * Force DJL's model-zoo classes to initialize, at most once per JVM. Callers must invoke this
     * before any {@code ModelZoo} access, and must not hold a handler's model lock while doing so.
     * Cheap after the first call: a volatile read.
     */
    public static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (INIT_LOCK) {
            if (initialized) {
                return;
            }
            keepDjlOffTheNetwork();
            useOnlyOnnxRuntime();
            try {
                ClassLoader loader = DjlBootstrap.class.getClassLoader();
                logger.info("Initializing DJL model zoo classes (one-time, single-threaded)...");
                Class.forName("ai.djl.repository.zoo.ModelZoo", true, loader);
                Class.forName("ai.djl.repository.zoo.DefaultModelZoo", true, loader);
                logger.info("DJL model zoo classes initialized");
            } catch (ClassNotFoundException | LinkageError e) {
                // Leave initialized=false so a later call can retry. Handlers will surface the
                // real failure when they attempt to load a model.
                logger.error("Failed to initialize DJL model zoo classes", e);
                return;
            }
            initialized = true;
        }
    }

    /**
     * Enterfind promises that the only thing its built-in models fetch is the model. On its own, DJL
     * 0.36.0 also sends the instance ID to its makers when running on AWS EC2, and on Linux with an
     * NVIDIA GPU it downloads a CUDA build of the tokenizer library instead of using the CPU one in the
     * jar. Environment variables of the same names still take precedence.
     */
    private static void keepDjlOffTheNetwork() {
        setIfAbsent("OPT_OUT_TRACKING", "true");
        setIfAbsent("RUST_FLAVOR", "cpu");
    }

    /**
     * The tokenizers jar also brings an engine, "Rust", which DJL prefers to ONNX Runtime as its default.
     * ONNX Runtime starts the default engine as a fallback when it loads any model, and that loads the
     * tokenizer library. So object and face detection broke wherever that library doesn't run: Intel Macs,
     * and Linux with glibc older than 2.34. No translator here needs a fallback.
     */
    private static void useOnlyOnnxRuntime() {
        setIfAbsent("ai.djl.default_engine", "OnnxRuntime");
    }

    private static void setIfAbsent(String property, String value) {
        if (System.getProperty(property) == null) {
            System.setProperty(property, value);
        }
    }
}
