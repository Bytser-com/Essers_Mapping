package be.essers.services.versioncontrol.service;

import org.apache.sshd.sftp.client.SftpClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Recognising the Excel of a proposal among the files of its folder using file headers. */
final class ProposalExcelFiles {

    private ProposalExcelFiles() {
    }

    /** Returns the entry named in the metadata when present, else null. */
    static SftpClient.DirEntry findPreferred(SftpClient.DirEntry[] entries, String preferredFilename) {
        if (entries == null || preferredFilename == null || preferredFilename.isBlank()) {
            return null;
        }
        for (SftpClient.DirEntry entry : entries) {
            if (!SftpFolders.isDirectory(entry) && preferredFilename.equalsIgnoreCase(entry.getFilename())) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Returns non-directory, non-hidden, non-metadata candidate files in the folder so the caller
     * can identify the Excel workbook by magic bytes rather than filename extension.
     */
    static List<SftpClient.DirEntry> candidates(SftpClient.DirEntry[] entries) {
        if (entries == null) {
            return List.of();
        }
        List<SftpClient.DirEntry> result = new ArrayList<>();
        for (SftpClient.DirEntry entry : entries) {
            if (isCandidateEntry(entry)) {
                result.add(entry);
            }
        }
        return result;
    }

    private static boolean isCandidateEntry(SftpClient.DirEntry entry) {
        if (SftpFolders.isDirectory(entry)) {
            return false;
        }
        String name = entry.getFilename();
        if (name == null || name.isBlank() || name.startsWith(".")) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return !ProposalMetadataFile.FILENAME.equals(lower)
                && !ProposalMetadataFile.FALLBACK_FILENAME.equals(lower);
    }

    /** Resolves an Excel entry for overview listing: prefers metadata filename, else first non-metadata file. */
    static SftpClient.DirEntry find(SftpClient.DirEntry[] entries, String preferredFilename) {
        SftpClient.DirEntry preferred = findPreferred(entries, preferredFilename);
        if (preferred != null) {
            return preferred;
        }
        List<SftpClient.DirEntry> candidates = candidates(entries);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /** Resolves MIME content type from file magic bytes instead of filename extension. */
    static String contentType(byte[] content) {
        return FileTypeDetector.excelContentType(content);
    }
}
