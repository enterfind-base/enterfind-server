package enterfind.server.scan.treatment;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import enterfind.server.model.DataSourceStatus;
import enterfind.server.model.FieldNameConstants;
import enterfind.server.model.LocalFileSystemDataSource;
import enterfind.server.scan.Item;
import enterfind.server.scan.LocalFilesDataProvider;
import enterfind.server.scan.TreatmentOutput;

/**
 * Object and face detection must work where the tokenizer library of semantic search doesn't: on Intel Macs
 * and on Linux with an old glibc. Version 1.0.18 broke that; see {@link DjlBootstrap}.
 *
 * <p>In a Java process of its own, because a library is loaded once per process and another test may have
 * done it. The tokenizers jar stays on the classpath, but is sent to an empty folder for its library.
 * {@link enterfind.server.ProviderWithoutTokenizerTest} covers a missing jar, which hides this bug.
 */
class VisionWithoutTokenizerLibraryTest {

    private static final String LIBRARY_IS_MISSING = "the tokenizer library doesn't load";

    @TempDir
    private Path folder;

    @Test
    void objectsAndFacesAreFound() throws Exception {
        Path log = folder.resolve("output.log");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx1g",
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Detection.class.getName())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("RUST_LIBRARY_PATH", folder.toString());
        Process process = builder.start();
        try {
            assertThat(process.waitFor(2, TimeUnit.MINUTES)).as("finished in time").isTrue();
        } finally {
            process.destroyForcibly();
        }

        assertThat(log).content()
                .contains("objects: true", "faces: true")
                .contains(LIBRARY_IS_MISSING);
        assertThat(process.exitValue()).isZero();
    }

    /** What runs in the other process. */
    static class Detection {

        public static void main(String[] args) {
            Path resources = Path.of("src/test/resources").toAbsolutePath();
            TreatmentOutput objects = detect(new ObjectDetectionTreatmentHandler(null), resources.resolve("testshare"),
                    "98594ed9-8559-4607-a0c0-b4ce7df43a26-2020-10-06T15_00_00.000Z_4.jpeg");
            System.out.println("objects: " + objects.results().stream()
                    .anyMatch(it -> it.getKey().equals(FieldNameConstants.FIELD_OBJECT_DETECTED)));
            TreatmentOutput faces = detect(new FaceDetectionTreatmentHandler(null),
                    resources.resolve("face-test-images"), "IMG_20251019_185903.jpg");
            System.out.println("faces: " + !faces.faceDetections().isEmpty());

            try {
                ai.djl.huggingface.tokenizers.jni.LibUtils.checkStatus();
            } catch (RuntimeException e) {
                System.out.println(LIBRARY_IS_MISSING);
            }
            System.exit(0);
        }

        private static TreatmentOutput detect(TreatmentHandler handler, Path folder, String name) {
            LocalFileSystemDataSource source = new LocalFileSystemDataSource(null, "images", "0 0 * * *", null, null,
                    DataSourceStatus.IDLE, folder.toString(), null);
            Item item = new Item();
            item.setName(name);
            return handler.apply(item, new LocalFilesDataProvider(source), source, "test");
        }
    }
}
