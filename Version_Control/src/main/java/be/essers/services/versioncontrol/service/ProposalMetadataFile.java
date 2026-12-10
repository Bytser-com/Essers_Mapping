package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.domain.dto.ProposalMetadata;
import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** The metadata.json (or older proposal.json) next to the Excel of a proposal. */
final class ProposalMetadataFile {

    private static final Logger log = LoggerFactory.getLogger(ProposalMetadataFile.class);

    static final String FILENAME = "metadata.json";
    static final String FALLBACK_FILENAME = "proposal.json";

    // Written by the AI review and the conversion of an earlier Excel; cleared on a new upload
    private static final List<String> REVIEW_RESULT_FIELDS = List.of(
            "review_status", "conversion_status", "ai_status", "ai_review",
            "ai_review_error", "conversion_error", "cleanup_error");

    private final SftpRemoteFileTemplate template;
    private final ObjectMapper objectMapper;

    /** A new Excel that was uploaded for a proposal; {@code proposalType} is lowercase or null. */
    record Upload(String company, String version, String filename, String proposalType) {
    }

    ProposalMetadataFile(SftpRemoteFileTemplate template, ObjectMapper objectMapper) {
        this.template = template;
        this.objectMapper = objectMapper;
    }

    boolean exists(String folderPath) {
        return template.exists(SftpFolders.path(folderPath, FILENAME))
                || template.exists(SftpFolders.path(folderPath, FALLBACK_FILENAME));
    }

    /** The metadata of the proposal in {@code folderPath}, or null when it is missing or unreadable. */
    ProposalMetadata read(String folderPath, SftpClient.DirEntry[] entries) {
        String filename = filename(folderPath, entries);
        if (filename == null) {
            return null;
        }

        String path = SftpFolders.path(folderPath, filename);
        try {
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            if (template.get(path, in -> in.transferTo(content)) && content.size() > 0) {
                return objectMapper.readValue(content.toByteArray(), ProposalMetadata.class);
            }
        } catch (RuntimeException e) {
            log.warn("Failed to parse metadata file at {}: {}", path, e.getMessage());
        }
        return null;
    }

    /**
     * Marks the proposal as "In review" for the new Excel: clears the results of the previous one and
     * fills in what is missing. Unknown fields are kept; unreadable metadata is replaced.
     */
    void writeAfterUpload(String folderPath, SftpClient.DirEntry[] entries, Upload upload, OffsetDateTime now) {
        String filename = filename(folderPath, entries);
        String path = SftpFolders.path(folderPath, filename != null ? filename : FILENAME);
        ObjectNode metadata = filename != null ? readJson(path) : objectMapper.createObjectNode();
        String nowIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        metadata.put("status", "In review");
        REVIEW_RESULT_FIELDS.forEach(metadata::remove);
        metadata.put("updated_at", nowIso);
        metadata.put("updated_date", now.toLocalDate().toString());
        metadata.put("updated_time", now.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
        metadata.put("filename", upload.filename());
        if (upload.proposalType() != null) {
            metadata.put("proposal_type", upload.proposalType());
            metadata.put("proposalType", upload.proposalType());
        }
        if (!metadata.has("customer") && !metadata.has("company")) {
            metadata.put("company", upload.company());
            metadata.put("customer", upload.company());
        }
        if (!metadata.has("version")) {
            metadata.put("version", upload.version());
        }
        if (!metadata.has("createdDate") && !metadata.has("uploaded_at")) {
            metadata.put("createdDate", nowIso);
            metadata.put("uploaded_at", nowIso);
        }

        byte[] json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(metadata);
        template.execute(session -> {
            session.write(new ByteArrayInputStream(json), path);
            return null;
        });
    }

    // metadata.json when present, else proposal.json; asks the server only when the folder listing is unknown
    private String filename(String folderPath, SftpClient.DirEntry[] entries) {
        if (entries != null && entries.length > 0) {
            for (String candidate : List.of(FILENAME, FALLBACK_FILENAME)) {
                for (SftpClient.DirEntry entry : entries) {
                    if (candidate.equalsIgnoreCase(entry.getFilename()) && !SftpFolders.isDirectory(entry)) {
                        return entry.getFilename();
                    }
                }
            }
            return null;
        }
        if (template.exists(SftpFolders.path(folderPath, FILENAME))) {
            return FILENAME;
        }
        return template.exists(SftpFolders.path(folderPath, FALLBACK_FILENAME)) ? FALLBACK_FILENAME : null;
    }

    private ObjectNode readJson(String path) {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        if (!template.get(path, in -> in.transferTo(content)) || content.size() == 0) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode parsed = objectMapper.readTree(content.toByteArray());
            return parsed.isObject() ? (ObjectNode) parsed : objectMapper.createObjectNode();
        } catch (JacksonException e) {
            log.warn("Failed to parse existing metadata JSON at {}, recreating: {}", path, e.getMessage());
            return objectMapper.createObjectNode();
        }
    }
}
