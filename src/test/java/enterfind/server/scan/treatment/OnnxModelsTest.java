package enterfind.server.scan.treatment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OnnxModelsTest {

    @Test
    void threadsAreLimitedOnlyWhereSomeCpusCannotBeUsed(@TempDir Path cpus) throws IOException {
        for (String name : List.of("cpu0", "cpu1", "cpu2", "cpu3", "cpufreq", "cpuidle", "online")) {
            Files.createDirectory(cpus.resolve(name));
        }

        assertThat(OnnxModels.threadLimit(2, cpus)).hasValue(2);
        assertThat(OnnxModels.threadLimit(4, cpus)).isEmpty();
        assertThat(OnnxModels.threadLimit(2, cpus.resolve("missing"))).isEmpty();
    }
}
