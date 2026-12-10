package be.essers.services.versioncontrol.service;

import org.apache.sshd.sftp.client.SftpClient;

import java.util.Locale;

/** Recognising the Excel of a proposal among the files of its folder. */
final class ProposalExcelFiles {

    private static final String XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String XLS_MIME = "application/vnd.ms-excel";

    private ProposalExcelFiles() {
    }

    /** The file named in the metadata when it is there, else the first .xlsx or .xls file; null when there is none. */
    static SftpClient.DirEntry find(SftpClient.DirEntry[] entries, String preferredFilename) {
        if (entries == null) {
            return null;
        }
        if (preferredFilename != null && !preferredFilename.isBlank()) {
            for (SftpClient.DirEntry entry : entries) {
                if (!SftpFolders.isDirectory(entry) && preferredFilename.equalsIgnoreCase(entry.getFilename())) {
                    return entry;
                }
            }
        }
        for (SftpClient.DirEntry entry : entries) {
            String name = entry.getFilename().toLowerCase(Locale.ROOT);
            if (!SftpFolders.isDirectory(entry) && (name.endsWith(".xlsx") || name.endsWith(".xls"))) {
                return entry;
            }
        }
        return null;
    }

    static String contentType(String filename) {
        return filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".xlsx") ? XLSX_MIME : XLS_MIME;
    }
}
