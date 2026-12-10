package be.pxl.services.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds files whose name contains the Belgian time they were handled at, in tests where that time
 * depends on when the test ran: processed files {@code <name>_<yyyy-MM-dd_HH-mm-ss>[_<n>].xml} and
 * error folders {@code <name>_<yyyy-MM-dd_HH-mm-ss>[_<n>]/}.
 */
public final class TimestampedFiles {

    private static final String ERROR_NOTE_SUFFIX = ".error.txt";

    private TimestampedFiles() {
    }

    private static final String TIME = "_\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2}(_\\d+)?";
    // Converted deliveries also carry a short content hash: name_TIME_3f9a2c.xml
    private static final String HASH = "(_[0-9a-f]{6})?";

    /**
     * Path of the processed version of {@code filename} in {@code processedDir}
     * (e.g. {@code order_1.xml} -> {@code order_1_2026-12-10_15-51-03.xml}); a path that does not exist
     * when there is no such file (yet).
     */
    public static Path processedFile(Path processedDir, String filename) {
        int dot = filename.lastIndexOf('.');
        String name = dot > 0 ? filename.substring(0, dot) : filename;
        String extension = dot > 0 ? filename.substring(dot) : "";
        Pattern file = Pattern.compile(Pattern.quote(name) + TIME + HASH + Pattern.quote(extension));
        return findFirst(processedDir, file, Files::isRegularFile, filename)
                .orElse(processedDir.resolve("missing").resolve(filename));
    }

    /**
     * Path of {@code filename} inside its failure folder under {@code errorTypeDir}
     * (e.g. {@code error/nouryon/inbound}); a path that does not exist when there is no such folder (yet).
     */
    public static Path failedFile(Path errorTypeDir, String filename) {
        // The folder is named after the XML, also when looking for its <file>.error.txt
        String xmlName = filename.endsWith(ERROR_NOTE_SUFFIX)
                ? filename.substring(0, filename.length() - ERROR_NOTE_SUFFIX.length())
                : filename;
        int dot = xmlName.lastIndexOf('.');
        String name = dot > 0 ? xmlName.substring(0, dot) : xmlName;
        Pattern folder = Pattern.compile(Pattern.quote(name) + TIME);
        return findFirst(errorTypeDir, folder, Files::isDirectory, filename)
                .map(dir -> dir.resolve(filename))
                .orElse(errorTypeDir.resolve("missing").resolve(filename));
    }

    private static Optional<Path> findFirst(Path dir, Pattern pattern, Predicate<Path> kind, String filename) {
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(kind)
                    .filter(entry -> pattern.matcher(entry.getFileName().toString()).matches())
                    .sorted()
                    .findFirst();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not look for " + filename + " in " + dir, ex);
        }
    }
}
