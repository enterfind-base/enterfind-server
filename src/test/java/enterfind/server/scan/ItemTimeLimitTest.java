package enterfind.server.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ItemTimeLimitTest {

    private long now;
    private final ItemTimeLimit limit = new ItemTimeLimit(() -> now);

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    /** The limit used to be on the thread, which cut off whichever healthy item it had reached. */
    @Test
    void manyItemsOnOneThreadDoNotAddUp() {
        for (int i = 0; i < 100; i++) {
            limit.start("item " + i);
            pass(ItemTimeLimit.LIMIT.minusSeconds(1));
            assertThat(limit.interruptOverdue()).isEmpty();
            limit.finish();
        }

        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void anOverdueItemIsInterruptedAndTheNextOneIsNot() {
        limit.start("slow");
        pass(ItemTimeLimit.LIMIT.plusSeconds(1));
        assertThat(limit.interruptOverdue()).isEmpty();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        limit.finish();

        limit.start("next");
        assertThat(limit.interruptOverdue()).isEmpty();
        assertThat(Thread.currentThread().isInterrupted())
                .as("left over, it would fail the next item at once")
                .isFalse();
    }

    @Test
    void aThreadThatIgnoresTheInterruptIsReportedOnce() {
        limit.start("stuck");
        pass(ItemTimeLimit.LIMIT.plusSeconds(1));
        limit.interruptOverdue();

        assertThat(limit.interruptOverdue()).containsExactly(Thread.currentThread());
        assertThat(limit.interruptOverdue()).isEmpty();
    }

    @Test
    void anInterruptFromElsewhereIsKept() {
        limit.start("item");
        Thread.currentThread().interrupt();
        limit.finish();

        assertThat(Thread.currentThread().isInterrupted()).as("it was meant for the thread").isTrue();
    }

    private void pass(Duration time) {
        now += time.toNanos();
    }
}
