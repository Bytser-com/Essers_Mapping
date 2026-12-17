package be.essers.services.versioncontrol.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Identifies file types by inspecting leading magic bytes and container headers rather than
 * trusting filename extensions.
 */
public final class FileTypeDetector {

    public static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    public static final String XLS_MIME = "application/vnd.ms-excel";

    private static final byte[] ZIP_LOCAL_HEADER_MAGIC = {0x50, 0x4B, 0x03, 0x04};
    private static final byte[] OLE2_MAGIC = {
            (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
            (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
    };

    private FileTypeDetector() {
    }

    /** Returns true when the bytes begin with the ZIP local file header (PK 0x03 0x04). */
    public static boolean hasZipMagic(byte[] bytes) {
        return startsWith(bytes, ZIP_LOCAL_HEADER_MAGIC);
    }

    /** Returns true when the bytes begin with the OLE2 Compound Binary signature (.xls). */
    public static boolean isXls(byte[] bytes) {
        return startsWith(bytes, OLE2_MAGIC);
    }

    /**
     * Returns true when the bytes begin with the ZIP magic header and contain OOXML Excel
     * workbook entries ({@code xl/workbook.xml} or {@code xl/}), distinguishing {@code .xlsx}
     * from plain ZIP archives, {@code .docx}, or {@code .pptx} files.
     */
    public static boolean isXlsx(byte[] bytes) {
        if (!hasZipMagic(bytes)) {
            return false;
        }
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if ("xl/workbook.xml".equals(name) || name.startsWith("xl/")) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Returns true when the bytes match an OOXML (.xlsx) or OLE2 (.xls) Excel file. */
    public static boolean isExcel(byte[] bytes) {
        return isXlsx(bytes) || isXls(bytes);
    }

    /** Resolves the Excel MIME type from file magic bytes rather than filename extension. */
    public static String excelContentType(byte[] bytes) {
        return isXls(bytes) ? XLS_MIME : XLSX_MIME;
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes == null || bytes.length < prefix.length) {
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
