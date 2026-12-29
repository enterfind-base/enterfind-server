package enterfind.server.scan;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Interrupts a treatment that has been working on one item for too long.
 *
 * <p>The limit is per item. A thread goes on for as long as there are items, so timing the thread would
 * cut off whichever healthy document it had reached.
 *
 * <p><b>An interrupt never reaches the next item.</b> A thread stays marked as interrupted, and an item
 * that finds it so fails at once. So interrupting and finishing exclude each other, and finishing clears
 * the mark, but only when it was set here: any other interrupt is meant for the thread.
 */
@Component
public class ItemTimeLimit {

    private static final Logger logger = LoggerFactory.getLogger(ItemTimeLimit.class);

    static final Duration LIMIT = Duration.ofMinutes(10);

    private static final class Run {
        private final String description;
        private final long startedNanos;
        private boolean interrupted;
        private boolean givenUp;

        private Run(String description, long startedNanos) {
            this.description = description;
            this.startedNanos = startedNanos;
        }
    }

    private final LongSupplier nanoTime;
    private final Map<Thread, Run> runs = new HashMap<>();

    @Autowired
    public ItemTimeLimit() {
        this(System::nanoTime);
    }

    ItemTimeLimit(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** The current thread starts on an item. Call {@link #finish()} in a {@code finally}. */
    synchronized void start(String description) {
        runs.put(Thread.currentThread(), new Run(description, nanoTime.getAsLong()));
    }

    synchronized void finish() {
        Run run = runs.remove(Thread.currentThread());
        if (run != null && run.interrupted) {
            Thread.interrupted();
        }
    }

    /**
     * Interrupt every thread that is over the limit. Called periodically.
     *
     * @return threads that were interrupted by an earlier call and are still on the same item. Each is
     *         returned once: the caller should stop counting on it and start another
     */
    synchronized List<Thread> interruptOverdue() {
        List<Thread> stuck = new ArrayList<>();
        runs.forEach((thread, run) -> {
            long nanos = nanoTime.getAsLong() - run.startedNanos;
            if (nanos <= LIMIT.toNanos()) {
                return;
            }
            if (!run.interrupted) {
                logger.error("{} has taken {} seconds (limit: {}). Interrupting {}",
                        run.description, Duration.ofNanos(nanos).toSeconds(), LIMIT.toSeconds(), thread.getName());
                run.interrupted = true;
                thread.interrupt();
            } else if (!run.givenUp) {
                logger.error("{} did not respond to the interrupt on {}. No longer counting on this thread",
                        thread.getName(), run.description);
                run.givenUp = true;
                stuck.add(thread);
            }
        });
        return stuck;
    }
}
