package be.pxl.services.runtime.mapping;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileTypeDetectorTest {

    @Test
    @DisplayName("isXml accepts XML declarations, BOMs, UTF-16, comments, and root elements")
    void isXml_acceptsValidXmlHeaders() {
        assertTrue(FileTypeDetector.isXml("<?xml version=\"1.0\"?><Order/>".getBytes(StandardCharsets.UTF_8)));
        assertTrue(FileTypeDetector.isXml("  \n\t<Order><Id>1</Id></Order>".getBytes(StandardCharsets.UTF_8)));
        assertTrue(FileTypeDetector.isXml("<!-- note --><ns:Order/>".getBytes(StandardCharsets.UTF_8)));

        byte[] utf8Bom = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                "<Order/>".getBytes(StandardCharsets.UTF_8));
        assertTrue(FileTypeDetector.isXml(utf8Bom));

        byte[] utf16LeBom = concat(new byte[]{(byte) 0xFF, (byte) 0xFE},
                "<?xml version=\"1.0\"?><Order/>".getBytes(StandardCharsets.UTF_16LE));
        assertTrue(FileTypeDetector.isXml(utf16LeBom));

        byte[] utf16BeNoBom = "<Order/>".getBytes(StandardCharsets.UTF_16BE);
        assertTrue(FileTypeDetector.isXml(utf16BeNoBom));
    }

    @Test
    @DisplayName("isXml rejects binary magic bytes, HTML, JSON, plain text, and empty payloads")
    void isXml_rejectsNonXmlPayloads() {
        assertEquals("pdf", FileTypeDetector.detectType("%PDF-1.4".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FileTypeDetector.isXml("%PDF-1.4".getBytes(StandardCharsets.UTF_8)));

        assertEquals("zip", FileTypeDetector.detectType(new byte[]{0x50, 0x4B, 0x03, 0x04}));
        assertFalse(FileTypeDetector.isXml(new byte[]{0x50, 0x4B, 0x03, 0x04}));

        assertEquals("png", FileTypeDetector.detectType(
                new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}));
        assertFalse(FileTypeDetector.isXml(
                new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}));

        assertEquals("html", FileTypeDetector.detectType("<!DOCTYPE html><html></html>".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FileTypeDetector.isXml("<html><body>hi</body></html>".getBytes(StandardCharsets.UTF_8)));

        assertEquals("json", FileTypeDetector.detectType("{\"key\": 1}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FileTypeDetector.isXml("{\"key\": 1}".getBytes(StandardCharsets.UTF_8)));

        assertFalse(FileTypeDetector.isXml("plain text".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FileTypeDetector.isXml(new byte[0]));
        assertFalse(FileTypeDetector.isXml(null));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = new byte[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }
}
