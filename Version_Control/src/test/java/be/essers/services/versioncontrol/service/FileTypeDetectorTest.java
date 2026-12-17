package be.essers.services.versioncontrol.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileTypeDetectorTest {

    private static byte[] zipWithEntry(String entryName, String content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("isXlsx detects OOXML Excel container by magic bytes and xl/workbook.xml")
    void isXlsx_validContainer_returnsTrue() throws IOException {
        byte[] xlsx = zipWithEntry("xl/workbook.xml", "<workbook/>");
        assertTrue(FileTypeDetector.isXlsx(xlsx));
        assertTrue(FileTypeDetector.isExcel(xlsx));
        assertEquals(FileTypeDetector.XLSX_MIME, FileTypeDetector.excelContentType(xlsx));
    }

    @Test
    @DisplayName("isXlsx rejects plain ZIP, DOCX, PDF, and truncated PK header")
    void isXlsx_nonXlsxPayloads_returnsFalse() throws IOException {
        byte[] plainZip = zipWithEntry("notes.txt", "hello");
        byte[] docx = zipWithEntry("word/document.xml", "<document/>");

        assertFalse(FileTypeDetector.isXlsx(plainZip));
        assertFalse(FileTypeDetector.isXlsx(docx));
        assertFalse(FileTypeDetector.isXlsx(new byte[]{0x50, 0x4B, 0x03, 0x04}));
        assertFalse(FileTypeDetector.isXlsx("%PDF-1.4".getBytes(StandardCharsets.UTF_8)));
        assertFalse(FileTypeDetector.isXlsx(null));
        assertFalse(FileTypeDetector.isXlsx(new byte[0]));
    }

    @Test
    @DisplayName("isXls detects OLE2 Compound Binary magic bytes")
    void isXls_ole2Header_returnsTrue() {
        byte[] ole2 = new byte[]{
                (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1,
                0x00, 0x00
        };
        assertTrue(FileTypeDetector.isXls(ole2));
        assertTrue(FileTypeDetector.isExcel(ole2));
        assertFalse(FileTypeDetector.isXlsx(ole2));
        assertEquals(FileTypeDetector.XLS_MIME, FileTypeDetector.excelContentType(ole2));
    }
}
