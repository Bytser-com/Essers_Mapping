package be.pxl.services.runtime.mapping;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Identifies file types by inspecting leading magic bytes and file headers rather than
 * trusting filename extensions.
 */
public final class FileTypeDetector {

    private static final int HEADER_READ_BYTES = 1024;

    private static final byte[] ZIP_LOCAL_MAGIC = {0x50, 0x4B, 0x03, 0x04};
    private static final byte[] ZIP_EMPTY_MAGIC = {0x50, 0x4B, 0x05, 0x06};
    private static final byte[] ZIP_SPANNED_MAGIC = {0x50, 0x4B, 0x07, 0x08};
    private static final byte[] OLE2_MAGIC = {
            (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
            (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
    };
    private static final byte[] PDF_MAGIC = {'%', 'P', 'D', 'F', '-'};
    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG_MAGIC = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] GIF87_MAGIC = {'G', 'I', 'F', '8', '7', 'a'};
    private static final byte[] GIF89_MAGIC = {'G', 'I', 'F', '8', '9', 'a'};
    private static final byte[] GZIP_MAGIC = {0x1F, (byte) 0x8B};
    private static final byte[] ELF_MAGIC = {0x7F, 'E', 'L', 'F'};

    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");

    private FileTypeDetector() {
    }

    /** Returns true when the leading bytes / header identify the payload as XML. */
    public static boolean isXml(byte[] bytes) {
        return "xml".equals(detectType(bytes));
    }

    /** Identifies the file type from magic bytes / header. */
    public static String detectType(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "unknown";
        }
        if (startsWith(bytes, ZIP_LOCAL_MAGIC)
                || startsWith(bytes, ZIP_EMPTY_MAGIC)
                || startsWith(bytes, ZIP_SPANNED_MAGIC)) {
            return "zip";
        }
        if (startsWith(bytes, OLE2_MAGIC)) {
            return "xls";
        }
        if (startsWith(bytes, PDF_MAGIC)) {
            return "pdf";
        }
        if (startsWith(bytes, PNG_MAGIC)) {
            return "png";
        }
        if (startsWith(bytes, JPEG_MAGIC)) {
            return "jpeg";
        }
        if (startsWith(bytes, GIF87_MAGIC) || startsWith(bytes, GIF89_MAGIC)) {
            return "gif";
        }
        if (startsWith(bytes, GZIP_MAGIC)) {
            return "gzip";
        }
        if (startsWith(bytes, ELF_MAGIC)) {
            return "elf";
        }

        String text = decodeHeaderText(bytes);
        if (text == null) {
            return "unknown";
        }
        String stripped = stripLeadingWhitespace(text);
        if (stripped.isEmpty()) {
            return "unknown";
        }
        if (isHtmlStart(stripped)) {
            return "html";
        }
        if (isXmlDeclaration(stripped)) {
            return "xml";
        }
        if (stripped.startsWith("<!--")) {
            String rest = stripped;
            while (rest.startsWith("<!--")) {
                int end = rest.indexOf("-->");
                if (end < 0) {
                    return "xml";
                }
                rest = stripLeadingWhitespace(rest.substring(end + 3));
            }
            if (rest.isEmpty() || isXmlDeclaration(rest) || (isXmlTagStart(rest) && !isHtmlStart(rest))) {
                return "xml";
            }
            return "unknown";
        }
        if (isXmlTagStart(stripped)) {
            return "xml";
        }
        char first = stripped.charAt(0);
        if (first == '{' || first == '[') {
            return "json";
        }
        return "unknown";
    }

    private static String decodeHeaderText(byte[] bytes) {
        int len = Math.min(bytes.length, HEADER_READ_BYTES);
        if (len >= 4 && bytes[0] == 0x00 && bytes[1] == 0x00
                && bytes[2] == (byte) 0xFE && bytes[3] == (byte) 0xFF) {
            int aligned = ((len - 4) / 4) * 4;
            return decodeStrict(bytes, 4, aligned, UTF_32BE);
        }
        if (len >= 4 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE
                && bytes[2] == 0x00 && bytes[3] == 0x00) {
            int aligned = ((len - 4) / 4) * 4;
            return decodeStrict(bytes, 4, aligned, UTF_32LE);
        }
        if (len >= 2 && bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF) {
            int aligned = ((len - 2) / 2) * 2;
            return decodeStrict(bytes, 2, aligned, StandardCharsets.UTF_16BE);
        }
        if (len >= 2 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE) {
            int aligned = ((len - 2) / 2) * 2;
            return decodeStrict(bytes, 2, aligned, StandardCharsets.UTF_16LE);
        }
        int offset = 0;
        if (len >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF) {
            offset = 3;
        }
        int rem = len - offset;
        if (rem >= 2 && bytes[offset] == 0x00 && bytes[offset + 1] == '<') {
            int aligned = (rem / 2) * 2;
            return decodeStrict(bytes, offset, aligned, StandardCharsets.UTF_16BE);
        }
        if (rem >= 2 && bytes[offset] == '<' && bytes[offset + 1] == 0x00) {
            int aligned = (rem / 2) * 2;
            return decodeStrict(bytes, offset, aligned, StandardCharsets.UTF_16LE);
        }
        for (int i = offset; i < len; i++) {
            if (bytes[i] == 0x00) {
                return null;
            }
        }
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
}
