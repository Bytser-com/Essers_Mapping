package be.pxl.services.runtime.poller;

import java.util.List;
import java.util.regex.Pattern;

import be.pxl.services.runtime.exception.InterfaceConversionException;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.InvalidInterfaceInputException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.UnsupportedInterfaceFormatException;
import be.pxl.services.runtime.exception.XmlConversionException;

/**
 * Classifies processing failures and builds the reason written next to a failed interface in
 * {@code error/} (story IT2627T06-154) as well as structured log fields: a stable error code,
 * a readable sentence for the analyst, and whether the failure is an expected data/business
 * rejection (logged concisely without a stack trace) or an unexpected runtime error.
 *
 * <p>Only messages of the Runtime's own exceptions are copied as detail. Those are
 * built by our code and describe the interface or the mapping package. For any other
 * exception only the type is kept, so internal details (paths, hosts, library
 * messages) never end up in the customer's {@code error/} folder.
 */
final class FailureReasons {

    static final String UNEXPECTED_ERROR = "Onverwachte fout bij het verwerken";
    static final String CODE_INVALID_XML = "INVALID_XML";
    static final String CODE_INVALID_INPUT = "INVALID_INPUT";
    static final String CODE_UNSUPPORTED_INPUT_FORMAT = "UNSUPPORTED_INPUT_FORMAT";
    static final String CODE_MAPPING_PACKAGE_NOT_FOUND = "MAPPING_PACKAGE_NOT_FOUND";
    static final String CODE_INVALID_MAPPING_PACKAGE = "INVALID_MAPPING_PACKAGE";
    static final String CODE_XML_CONVERSION_ERROR = "XML_CONVERSION_ERROR";
    static final String CODE_CONVERSION_ERROR = "CONVERSION_ERROR";
    static final String CODE_PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
    static final String CODE_UNEXPECTED_ERROR = "UNEXPECTED_ERROR";
    static final int MAX_DETAIL_LENGTH = 300;
    private static final String CONVERSION_ERROR_SENTENCE = "Fout tijdens de conversie";

    // Checked in this order (most specific subclass first); subclasses inherit the matching code and sentence
    private static final List<KnownFailure> KNOWN_FAILURES = List.of(
            new KnownFailure(InvalidXmlException.class, CODE_INVALID_XML, "Interface is geen geldige XML"),
            new KnownFailure(UnsupportedInterfaceFormatException.class, CODE_UNSUPPORTED_INPUT_FORMAT,
                    "Bestandsformaat van de interface wordt niet ondersteund"),
            new KnownFailure(InvalidInterfaceInputException.class, CODE_INVALID_INPUT,
                    "Interface kan niet ingelezen worden"),
            new KnownFailure(MappingPackageNotFoundException.class, CODE_MAPPING_PACKAGE_NOT_FOUND,
                    "Geen actief mapping package voor deze klant en dit type"),
            new KnownFailure(InvalidMappingPackageException.class, CODE_INVALID_MAPPING_PACKAGE,
                    "Mapping package kan niet ingelezen worden"),
            new KnownFailure(XmlConversionException.class, CODE_XML_CONVERSION_ERROR, CONVERSION_ERROR_SENTENCE),
            new KnownFailure(InterfaceConversionException.class, CODE_CONVERSION_ERROR, CONVERSION_ERROR_SENTENCE),
            new KnownFailure(InterfacePayloadTooLargeException.class, CODE_PAYLOAD_TOO_LARGE,
                    "Interface is te groot om te verwerken")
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

    record FailureClassification(String code, String reason, boolean expectedBusinessFailure) {
    }

    private record KnownFailure(Class<? extends Exception> type, String code, String sentence) {
    }

    /**
     * Classify a processing failure into a stable code, analyst-readable reason, and
     * whether it represents an expected data/business rejection rather than an unexpected bug.
     */
    static FailureClassification classify(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            KnownFailure known = findKnownFailure(current);
            if (known != null) {
                return new FailureClassification(
                        known.code(),
                        withDetail(known.sentence(), current.getMessage()),
                        true);
            }
            current = current.getCause();
        }
        if (failure == null) {
            return new FailureClassification(CODE_UNEXPECTED_ERROR, UNEXPECTED_ERROR, false);
        }
        // Unknown failure: only the type, never its message
        String reason = UNEXPECTED_ERROR + " (" + failure.getClass().getSimpleName() + ")";
        return new FailureClassification(CODE_UNEXPECTED_ERROR, reason, false);
    }

    /**
     * Sanitize a value for quoted key=value structured log fields (single line, no control chars or double quotes).
     */
    static String sanitizeLogValue(String value) {
        return cleanDetail(value).replace('"', '\'');
    }

    private static KnownFailure findKnownFailure(Throwable failure) {
        for (KnownFailure entry : KNOWN_FAILURES) {
            if (entry.type().isInstance(failure)) {
                return entry;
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
