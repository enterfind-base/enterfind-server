package enterfind.server.scan.treatment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalInt;
import java.util.stream.Stream;

import ai.djl.repository.zoo.Criteria;

/** What loading any of the ONNX models has in common. */
final class OnnxModels {

    private OnnxModels() {}

    /** For a model in the cache of {@link TreatmentUtils}; the caller adds the translator. */
    static <I, O> Criteria.Builder<I, O> criteria(Class<I> input, Class<O> output, Path modelDirectory) {
        Criteria.Builder<I, O> criteria = Criteria.builder()
                .setTypes(input, output)
                .optModelPath(modelDirectory)
                .optModelName(TreatmentUtils.HASH_CACHED_MODEL_NAME)
                .optEngine("OnnxRuntime");
        threadLimit(Runtime.getRuntime().availableProcessors(), Path.of("/sys/devices/system/cpu"))
                .ifPresent(threads -> criteria.optOption("intraOpNumThreads", String.valueOf(threads)));
        return criteria;
    }

    /**
     * How many threads to allow, if ONNX Runtime can't be left to decide. In a container that may use only
     * some of the computer's CPUs, it still starts threads for all of them, and they hold each other up:
     * with 8 of 16 CPUs (LXC), the built-in embedding model did 4 chunks/s, and 13 with a thread per usable CPU.
     */
    static OptionalInt threadLimit(int usableCpus, Path cpuDirectory) {
        try (Stream<Path> entries = Files.list(cpuDirectory)) {
            long cpus = entries.filter(it -> it.getFileName().toString().matches("cpu\\d+")).count();
            return usableCpus < cpus ? OptionalInt.of(usableCpus) : OptionalInt.empty();
        } catch (IOException e) {
            return OptionalInt.empty(); // not Linux
        }
    }
}
