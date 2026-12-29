package enterfind.server.scan.treatment;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/**
 * The version of glibc, the C library of most Linux systems. A native library built against a newer one
 * than the computer has can't be loaded.
 *
 * <p>Asked through Java's own foreign function API. JNA, which Tesseract brings along, would first have to
 * unpack and load a native library of its own, and that can fail too, for example when the temporary
 * folder doesn't allow running programs.
 */
final class Glibc {

    /** Enough for any version; the string is much shorter and ends with a zero byte. */
    private static final int MAX_LENGTH = 64;

    private Glibc() {}

    /**
     * The version of the running system, such as "2.39". Only for Linux.
     *
     * @return empty if the C library is another one, such as musl on Alpine
     * @throws IllegalStateException if it couldn't be found out
     */
    static Optional<String> version() {
        try {
            Linker linker = Linker.nativeLinker();
            Optional<MemorySegment> function = linker.defaultLookup().find("gnu_get_libc_version");
            if (function.isEmpty()) {
                return Optional.empty();
            }
            MemorySegment version = (MemorySegment) linker
                    .downcallHandle(function.get(), FunctionDescriptor.of(ValueLayout.ADDRESS))
                    .invokeExact();
            return Optional.of(version.reinterpret(MAX_LENGTH).getString(0));
        } catch (Throwable e) { // what invokeExact declares; also a Java that forbids native access
            throw new IllegalStateException("Could not find out the version of glibc", e);
        }
    }

    /** Whether a version is at least {@code major.minor}. Compares numbers: 2.4 is older than 2.34. */
    static boolean isAtLeast(String version, int major, int minor) {
        String[] parts = version.split("[^0-9]+");
        int actualMajor = Integer.parseInt(parts[0]);
        int actualMinor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return actualMajor > major || actualMajor == major && actualMinor >= minor;
    }
}
