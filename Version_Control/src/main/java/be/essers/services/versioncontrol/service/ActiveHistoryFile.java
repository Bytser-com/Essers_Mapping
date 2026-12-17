package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.domain.dto.ActiveHistoryEntry;
import be.essers.services.versioncontrol.exception.StorageException;
import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Activation audit log per package type of one company:
 * {@code <sftp.packages-path>/<company>/active-history.json}, e.g.
 * {@code {"inbound": [{"version": "v2", "previous_version": "v1", "activated_at": "...", "activated_by": "..."}]}}.
 * Entries are stored newest-first so the UI can display them directly without re-sorting.
 */
final class ActiveHistoryFile {

    static final String FILENAME = "active-history.json";

    private static final Logger log = LoggerFactory.getLogger(ActiveHistoryFile.class);

    private final SftpRemoteFileTemplate template;
    private final SftpFolders folders;
    private final ObjectMapper objectMapper;

    ActiveHistoryFile(SftpRemoteFileTemplate template, SftpFolders folders, ObjectMapper objectMapper) {
        this.template = template;
        this.folders = folders;
        this.objectMapper = objectMapper;
    }

    /**
     * All activation entries per package type (lowercase). Empty map when missing or unreadable.
     */
    Map<String, List<ActiveHistoryEntry>> readAll(String companyPath) {
        String path = SftpFolders.path(companyPath, FILENAME);
        if (!folders.exists(path)) {
            return new LinkedHashMap<>();
        }
        try {
            byte[] content = download(path);
            return content.length == 0 ? new LinkedHashMap<>() : parse(content);
        } catch (Exception e) {
            log.warn("Failed to read active-history.json at {}: {}", path, e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /**
     * Activation entries for one package type (newest first).
     */
    List<ActiveHistoryEntry> read(String companyPath, String packageType) {
        List<ActiveHistoryEntry> entries = readAll(companyPath).get(packageType.toLowerCase());
        return entries != null ? List.copyOf(entries) : Collections.emptyList();
    }

    /**
     * Prepends a new activation entry for {@code packageType} and writes atomically via temp file + rename.
     */
    void appendEntry(String companyPath, String packageType, ActiveHistoryEntry entry) {
        String type = packageType.toLowerCase();
        Map<String, List<ActiveHistoryEntry>> historyByType = readAll(companyPath);
        List<ActiveHistoryEntry> updated = new ArrayList<>();
        updated.add(entry);
        List<ActiveHistoryEntry> existing = historyByType.get(type);
        if (existing != null) {
            updated.addAll(existing);
        }
        historyByType.put(type, updated);
        write(companyPath, historyByType);
    }

    private void write(String companyPath, Map<String, List<ActiveHistoryEntry>> historyByType) {
        String path = SftpFolders.path(companyPath, FILENAME);
        String tempPath = SftpFolders.path(companyPath, "." + FILENAME + ".tmp");
        try {
            byte[] content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(historyByType);
            template.execute(session -> {
                session.write(new ByteArrayInputStream(content), tempPath);
                replace(session, tempPath, path);
                return null;
            });
        } catch (Exception e) {
            log.error("Failed to write active-history.json at {}: {}", path, e.getMessage(), e);
            throw new StorageException("Unable to update active-history.json: " + e.getMessage(), e);
        }
    }

    private byte[] download(String path) {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        boolean found = template.get(path, in -> in.transferTo(content));
        return found ? content.toByteArray() : new byte[0];
    }

    private Map<String, List<ActiveHistoryEntry>> parse(byte[] content) {
        Map<String, List<ActiveHistoryEntry>> result = new LinkedHashMap<>();
        JsonNode root = objectMapper.readTree(content);
        if (root == null || !root.isObject()) {
            return result;
        }
        for (var entry : root.properties()) {
            JsonNode arrayNode = entry.getValue();
            if (arrayNode == null || !arrayNode.isArray()) {
                continue;
            }
            List<ActiveHistoryEntry> items = new ArrayList<>();
            for (JsonNode item : arrayNode) {
                ActiveHistoryEntry parsed = objectMapper.treeToValue(item, ActiveHistoryEntry.class);
                if (parsed != null && parsed.version() != null && !parsed.version().isBlank()) {
                    items.add(parsed);
                }
            }
            result.put(entry.getKey().toLowerCase(), items);
        }
        return result;
    }

    private static void replace(Session<SftpClient.DirEntry> session, String from, String to) throws IOException {
        try {
            session.rename(from, to);
        } catch (IOException renameFailed) {
            removeIfPresent(session, to);
            session.rename(from, to);
        }
    }

    private static void removeIfPresent(Session<SftpClient.DirEntry> session, String path) {
        try {
            session.remove(path);
        } catch (IOException e) {
            log.debug("Could not remove {} before renaming: {}", path, e.getMessage());
        }
    }
}
