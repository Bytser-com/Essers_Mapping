package be.pxl.services.runtime.poller;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.XmlConversionException;

/**
 * Builds the reason that is written next to a failed interface in {@code error/}
 * (story IT2627T06-154): a fixed sentence the analyst can read, followed by the
 * technical detail for the system administrator.
 *
 * <p>Only messages of the Runtime's own exceptions are copied as detail. Those are
 * built by our code and describe the interface or the mapping package. For any other
 * exception only the type is kept, so internal details (paths, hosts, library
 * messages) never end up in the customer's {@code error/} folder.
 */
final class FailureReasons {

    static final String UNEXPECTED_ERROR = "Onverwachte fout bij het verwerken";
    static final int MAX_DETAIL_LENGTH = 300;

    // Checked in this order; subclasses of these exceptions get the same sentence
    private static final List<Map.Entry<Class<? extends Exception>, String>> READABLE = List.of(
            Map.entry(InvalidXmlException.class, "Interface is geen geldige XML"),
            Map.entry(MappingPackageNotFoundException.class, "Geen actief mapping package voor deze klant en dit type"),
            Map.entry(InvalidMappingPackageException.class, "Mapping package kan niet ingelezen worden"),
            Map.entry(XmlConversionException.class, "Fout tijdens de conversie"),
            Map.entry(InterfacePayloadTooLargeException.class, "Interface is te groot om te verwerken")
    );

    // Limits the walk through wrapped causes (and protects against cause cycles)
    private static final int MAX_CAUSE_DEPTH = 5;
    // Only this much of a message is read; enough for MAX_DETAIL_LENGTH after cleaning
    private static final int MAX_INPUT_LENGTH = MAX_DETAIL_LENGTH * 4;
    // Control characters (also C1 like U+0085), format characters such as bidi overrides
    // (U+202E) and the Unicode line/paragraph separators (U+2028, U+2029): some readers
    // treat these as a new line or reorder the text, so they could fake a line in the note.
    private static final Pattern UNSAFE_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private FailureReasons() {
    }

    /**
     * Readable reason for a processing failure, e.g.
     * {@code "Interface is geen geldige XML (Interface XML contains no root element)"}.
     */
    static String describe(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            String sentence = readableSentence(current);
            if (sentence != null) {
                return withDetail(sentence, current.getMessage());
            }
            current = current.getCause();
        }
        if (failure == null) {
            return UNEXPECTED_ERROR;
        }
        // Unknown failure: only the type, never its message
        return UNEXPECTED_ERROR + " (" + failure.getClass().getSimpleName() + ")";
    }

    private static String readableSentence(Throwable failure) {
        for (Map.Entry<Class<? extends Exception>, String> entry : READABLE) {
            if (entry.getKey().isInstance(failure)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String withDetail(String sentence, String message) {
        String detail = cleanDetail(message);
        if (detail.isEmpty()) {
            return sentence;
        }
        // Some messages already start with the same sentence; do not repeat it
        if (detail.regionMatches(true, 0, sentence, 0, sentence.length())) {
            return detail;
        }
        return sentence + " (" + detail + ")";
    }

    /** One line, without control characters, at most {@link #MAX_DETAIL_LENGTH} characters. */
    static String cleanDetail(String message) {
        if (message == null) {
            return "";
        }
        // A very long message is cut first, so cleaning never works on the whole text
        boolean cutEarly = message.length() > MAX_INPUT_LENGTH;
        String input = cutEarly ? message.substring(0, MAX_INPUT_LENGTH) : message;
        String singleLine = UNSAFE_CHARACTERS.matcher(input).replaceAll(" ");
        String collapsed = WHITESPACE.matcher(singleLine).replaceAll(" ").trim();
        if (!cutEarly && collapsed.length() <= MAX_DETAIL_LENGTH) {
            return collapsed;
        }
        int end = Math.min(collapsed.length(), MAX_DETAIL_LENGTH - 3);
        // Do not cut an emoji or other two-char symbol in half
        if (end > 0 && Character.isHighSurrogate(collapsed.charAt(end - 1))) {
            end--;
        }
        return collapsed.substring(0, end) + "...";
    }
}
