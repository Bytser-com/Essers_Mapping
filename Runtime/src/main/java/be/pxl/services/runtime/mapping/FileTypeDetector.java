package be.pxl.services.runtime.mapping;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Identifies file types by inspecting leading magic bytes and file headers rather than
 * trusting filename extensions.
 */
public final class FileTypeDetector {

    public static final String TYPE_XML = "xml";
    public static final String TYPE_UNKNOWN = "unknown";

    private static final int HEADER_READ_BYTES = 1024;

    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private static final List<MagicSignature> BINARY_SIGNATURES = List.of(
            new MagicSignature("zip", new byte[] {0x50, 0x4B, 0x03, 0x04}),
            new MagicSignature("zip", new byte[] {0x50, 0x4B, 0x05, 0x06}),
            new MagicSignature("zip", new byte[] {0x50, 0x4B, 0x07, 0x08}),
            new MagicSignature("xls", new byte[] {
                    (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                    (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
            }),
            new MagicSignature("pdf", new byte[] {'%', 'P', 'D', 'F', '-'}),
            new MagicSignature("png", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}),
            new MagicSignature("jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}),
            new MagicSignature("gif", new byte[] {'G', 'I', 'F', '8', '7', 'a'}),
            new MagicSignature("gif", new byte[] {'G', 'I', 'F', '8', '9', 'a'}),
            new MagicSignature("gzip", new byte[] {0x1F, (byte) 0x8B}),
            new MagicSignature("elf", new byte[] {0x7F, 'E', 'L', 'F'})
    );

    // Checked longest-first: UTF-32LE (FF FE 00 00) starts with the same 2 bytes as UTF-16LE (FF FE).
    private static final List<UnicodeBom> UNICODE_BOMS = List.of(
            new UnicodeBom(new byte[] {0x00, 0x00, (byte) 0xFE, (byte) 0xFF}, 4, UTF_32BE),
            new UnicodeBom(new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00, 0x00}, 4, UTF_32LE),
            new UnicodeBom(new byte[] {(byte) 0xFE, (byte) 0xFF}, 2, StandardCharsets.UTF_16BE),
            new UnicodeBom(new byte[] {(byte) 0xFF, (byte) 0xFE}, 2, StandardCharsets.UTF_16LE)
    );

    private FileTypeDetector() {
    }

    /** Returns true when the leading bytes / header identify the payload as XML. */
    public static boolean isXml(byte[] bytes) {
        return TYPE_XML.equals(detectType(bytes));
    }

    /** Identifies the file type from magic bytes / header. */
    public static String detectType(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return TYPE_UNKNOWN;
        }
        String binaryType = detectBinaryType(bytes);
        if (binaryType != null) {
            return binaryType;
        }
        String text = decodeHeaderText(bytes);
        if (text == null) {
            return TYPE_UNKNOWN;
        }
        return detectTextType(stripLeadingWhitespace(text));
    }

    private static String detectBinaryType(byte[] bytes) {
        for (MagicSignature signature : BINARY_SIGNATURES) {
            if (startsWith(bytes, signature.prefix())) {
                return signature.type();
            }
        }
        return null;
    }

    private static String detectTextType(String stripped) {
        if (stripped.isEmpty()) {
            return TYPE_UNKNOWN;
        }
        // Check HTML before XML because <html> otherwise matches a generic XML start tag.
        if (isHtmlStart(stripped)) {
            return "html";
        }
        if (isXmlDeclaration(stripped)) {
            return TYPE_XML;
        }
        if (stripped.startsWith("<!--")) {
            return detectAfterXmlComments(stripped);
        }
        if (isXmlTagStart(stripped)) {
            return TYPE_XML;
        }
        char first = stripped.charAt(0);
        return (first == '{' || first == '[') ? "json" : TYPE_UNKNOWN;
    }

    private static String detectAfterXmlComments(String stripped) {
        String rest = stripped;
        while (rest.startsWith("<!--")) {
            int end = rest.indexOf("-->");
            if (end < 0) {
                // Leading comment extends past the 1024-byte header slice; let the XML parser validate the full payload.
                return TYPE_XML;
            }
            rest = stripLeadingWhitespace(rest.substring(end + 3));
        }
        if (rest.isEmpty() || isXmlDeclaration(rest) || (isXmlTagStart(rest) && !isHtmlStart(rest))) {
            return TYPE_XML;
        }
        return TYPE_UNKNOWN;
    }

    private static String decodeHeaderText(byte[] bytes) {
        int len = Math.min(bytes.length, HEADER_READ_BYTES);
        UnicodeBom matchedBom = matchUnicodeBom(bytes, len);
        if (matchedBom != null) {
            int offset = matchedBom.prefix().length;
            // Truncate to a whole code-unit boundary so the 1024-byte slice never ends mid-character.
            int aligned = ((len - offset) / matchedBom.unitBytes()) * matchedBom.unitBytes();
            return decodeStrict(bytes, offset, aligned, matchedBom.charset());
        }
        // Skip an optional UTF-8 BOM (EF BB BF) before checking BOM-less UTF-16 XML or UTF-8 text.
        int offset = (len >= UTF8_BOM.length && startsWith(bytes, UTF8_BOM)) ? UTF8_BOM.length : 0;
        int rem = len - offset;
        Charset bomlessUtf16 = detectBomlessUtf16Xml(bytes, offset, rem);
        if (bomlessUtf16 != null) {
            int aligned = (rem / 2) * 2;
            return decodeStrict(bytes, offset, aligned, bomlessUtf16);
        }
        if (containsNullByte(bytes, offset, len)) {
            return null;
        }
        return decodeUtf8Header(bytes, offset, rem);
    }

    private static UnicodeBom matchUnicodeBom(byte[] bytes, int len) {
        for (UnicodeBom bom : UNICODE_BOMS) {
            if (len >= bom.prefix().length && startsWith(bytes, bom.prefix())) {
                return bom;
            }
        }
        return null;
    }

    // Detects BOM-less UTF-16 XML payloads starting with '<' encoded as 0x00 '<' (BE) or '<' 0x00 (LE).
    private static Charset detectBomlessUtf16Xml(byte[] bytes, int offset, int rem) {
        if (rem < 2) {
            return null;
        }
        if (bytes[offset] == 0x00 && bytes[offset + 1] == '<') {
            return StandardCharsets.UTF_16BE;
        }
        if (bytes[offset] == '<' && bytes[offset + 1] == 0x00) {
            return StandardCharsets.UTF_16LE;
        }
        return null;
    }

    private static boolean containsNullByte(byte[] bytes, int offset, int len) {
        for (int i = offset; i < len; i++) {
            if (bytes[i] == 0x00) {
                return true;
            }
        }
        return false;
    }

    private static String decodeUtf8Header(byte[] bytes, int offset, int rem) {
        // Trim up to 3 trailing bytes in case the 1024-byte slice cut a multi-byte UTF-8 sequence.
        for (int trim = 0; trim < 4 && rem - trim >= 0; trim++) {
            String decoded = decodeStrict(bytes, offset, rem - trim, StandardCharsets.UTF_8);
            if (decoded != null) {
                return decoded;
            }
        }
        return null;
    }

    private static String decodeStrict(byte[] bytes, int offset, int length, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
        } catch (CharacterCodingException ex) {
            return null;
        }
    }

    private static String stripLeadingWhitespace(String text) {
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
            } else {
                break;
            }
        }
        return text.substring(i);
    }

    private static boolean isXmlDeclaration(String stripped) {
        if (stripped.length() < 6) {
            return false;
        }
        if (!stripped.regionMatches(true, 0, "<?xml", 0, 5)) {
            return false;
        }
        char next = stripped.charAt(5);
        return Character.isWhitespace(next) || next == '?';
    }

    private static boolean isXmlTagStart(String stripped) {
        if (stripped.length() < 2 || stripped.charAt(0) != '<') {
            return false;
        }
        char c = stripped.charAt(1);
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_' || c == ':';
    }

    private static boolean isHtmlStart(String stripped) {
        String lower = stripped.toLowerCase(Locale.ROOT);
        if (lower.startsWith("<!doctype")) {
            String after = stripLeadingWhitespace(lower.substring(9));
            return after.startsWith("html");
        }
        if (lower.startsWith("<html")) {
            if (lower.length() == 5) {
                return true;
            }
            char next = lower.charAt(5);
            return Character.isWhitespace(next) || next == '>' || next == '/';
        }
        return false;
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static final class MagicSignature {

        private final String type;
        private final byte[] prefix;

        private MagicSignature(String type, byte[] prefix) {
            this.type = type;
            this.prefix = prefix;
        }

        private String type() {
            return type;
        }

        private byte[] prefix() {
            return prefix;
        }
    }

    private static final class UnicodeBom {

        private final byte[] prefix;
        private final int unitBytes;
        private final Charset charset;

        private UnicodeBom(byte[] prefix, int unitBytes, Charset charset) {
            this.prefix = prefix;
            this.unitBytes = unitBytes;
            this.charset = charset;
        }

        private byte[] prefix() {
            return prefix;
        }

        private int unitBytes() {
            return unitBytes;
        }

        private Charset charset() {
            return charset;
        }
    }
}
