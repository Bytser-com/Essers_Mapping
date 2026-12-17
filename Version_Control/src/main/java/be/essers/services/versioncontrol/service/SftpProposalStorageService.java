package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.config.SftpProperties;
import be.essers.services.versioncontrol.domain.dto.CompanyProposalOverviewDto;
import be.essers.services.versioncontrol.domain.dto.ProposalFileDataDto;
import be.essers.services.versioncontrol.domain.dto.ProposalFileDetailsDto;
import be.essers.services.versioncontrol.domain.dto.ProposalMetadata;
import be.essers.services.versioncontrol.domain.dto.ProposalRowDto;
import be.essers.services.versioncontrol.exception.EntityNotFoundException;
import be.essers.services.versioncontrol.exception.StorageException;
import tools.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

@Service
public class SftpProposalStorageService implements ProposalStorageService {

    private static final Logger log = LoggerFactory.getLogger(SftpProposalStorageService.class);
    private static final int MAX_COMPANY_LENGTH = 20;
    private static final int MAX_PROPOSAL_TYPE_LENGTH = 20;
    // Status of the AI review and of the conversion (story IT2627T06-63)
    private static final Set<String> STEP_STATUSES = Set.of("NOT_RUN", "RUNNING", "SUCCEEDED", "FAILED");

    private final SftpRemoteFileTemplate template;
    private final SftpProperties properties;
    private final ProposalMetadataFile metadataFile;
    private final ExcelProposalParser excelProposalParser;
    private final SftpFolders folders;
    private final ProposalOverviewReader overviews;

    @org.springframework.beans.factory.annotation.Autowired
    public SftpProposalStorageService(@org.springframework.beans.factory.annotation.Qualifier("sftpRemoteFileTemplate") SftpRemoteFileTemplate template,
                                      SftpProperties properties,
                                      ObjectMapper objectMapper,
                                      ExcelProposalParser excelProposalParser) {
        this.template = template;
        this.folders = new SftpFolders(template);
        this.properties = properties;
        this.metadataFile = new ProposalMetadataFile(template, objectMapper);
        this.overviews = new ProposalOverviewReader(folders, metadataFile);
        this.excelProposalParser = excelProposalParser != null ? excelProposalParser : new ExcelProposalParser();
    }

    public SftpProposalStorageService(SftpRemoteFileTemplate template, SftpProperties properties, ObjectMapper objectMapper) {
        this(template, properties, objectMapper, new ExcelProposalParser());
    }

    @Override
    public List<CompanyProposalOverviewDto> listProposals(String company) {
        return listProposals(company, null);
    }

    @Override
    public List<CompanyProposalOverviewDto> listProposals(String company, String proposalType) {
        try {
            String rootPath = normalizePath(properties.basePath());
            if (company == null || company.isBlank()) {
                return overviews.all(rootPath, typeFilter(proposalType));
            }
            validateCompany(company);
            String sanitizedCompany = SftpFolders.sanitizeSegment(company);
            return overviews.forCompany(rootPath, sanitizedCompany, typeFilter(proposalType));
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Failed to list proposals from SFTP share at {}: {}", properties.basePath(), e.getMessage(), e);
            throw new StorageException("Unable to read proposals from SFTP storage: " + e.getMessage(), e);
        }
    }

    @Override
    public ProposalFileDetailsDto getProposalFile(String company, String version) {
        return getProposalFile(company, version, null);
    }

    @Override
    public ProposalFileDetailsDto getProposalFile(String company, String version, String proposalType) {
        validateRequest(company, version, proposalType);
        try {
            ProposalExcel excel = readProposalExcel(locate(company, version, proposalType, true));
            ProposalMetadata metadata = excel.metadata();
            String createdDate = (metadata != null && metadata.createdDate() != null)
                    ? metadata.createdDate()
                    : IsoTimes.created(excel.entry());

            return new ProposalFileDetailsDto(
                    excel.location().company(),
                    excel.location().version(),
                    excel.entry().getFilename(),
                    excel.path(),
                    ProposalExcelFiles.contentType(excel.content()),
                    excel.content().length,
                    createdDate,
                    metadata != null ? metadata.createdBy() : null,
                    metadata != null ? metadata.description() : null,
                    Base64.getEncoder().encodeToString(excel.content()),
                    proposalTypeOf(excel.location(), metadata, proposalType)
            );
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Failed to retrieve proposal file for company '{}' and version '{}': {}", company, version, e.getMessage(), e);
            throw new StorageException("Unable to read proposal file from SFTP storage: " + e.getMessage(), e);
        }
    }

    @Override
    public ProposalFileDataDto getProposalFileData(String company, String version) {
        return getProposalFileData(company, version, null);
    }

    @Override
    public ProposalFileDataDto getProposalFileData(String company, String version, String proposalType) {
        validateRequest(company, version, proposalType);
        try {
            ProposalExcel excel = readProposalExcel(locate(company, version, proposalType, true));
            ProposalMetadata metadata = excel.metadata();
            List<ProposalRowDto> rows = excelProposalParser.parseProposalRows(new ByteArrayInputStream(excel.content()));

            String companyName = (metadata != null && metadata.company() != null && !metadata.company().isBlank())
                    ? metadata.company()
                    : excel.location().company();
            String[] upload = IsoTimes.dateAndTime((metadata != null && metadata.createdDate() != null)
                    ? metadata.createdDate()
                    : IsoTimes.created(excel.entry()));
            String[] update = IsoTimes.dateAndTime((metadata != null && metadata.updatedAt() != null)
                    ? metadata.updatedAt()
                    : IsoTimes.modified(excel.entry()));

            return new ProposalFileDataDto(
                    excel.location().version(),
                    companyName,
                    proposalTypeOf(excel.location(), metadata, proposalType),
                    upload[0],
                    upload[1],
                    update[1],
                    update[0],
                    metadata != null ? metadata.createdBy() : null,
                    metadata != null ? metadata.status() : null,
                    rows,
                    metadata != null ? metadata.aiReview() : null,
                    stepStatus(metadata != null ? metadata.reviewStatus() : null),
                    stepStatus(metadata != null ? metadata.conversionStatus() : null)
            );
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Failed to retrieve proposal file data for company '{}' and version '{}': {}", company, version, e.getMessage(), e);
            throw new StorageException("Unable to read proposal file data from SFTP storage: " + e.getMessage(), e);
        }
    }

    @Override
    public ProposalFileDetailsDto overwriteProposalFile(String company, String version, byte[] fileBytes, String originalFilename) {
        return overwriteProposalFile(company, version, null, fileBytes, originalFilename);
    }

    @Override
    public ProposalFileDetailsDto overwriteProposalFile(String company, String version, String proposalType, byte[] fileBytes, String originalFilename) {
        validateRequest(company, version, proposalType);
        if (fileBytes == null || fileBytes.length == 0) {
            throw new IllegalArgumentException("File content must not be empty");
        }
        validateExcelBytes(fileBytes);

        try {
            ProposalLocation location = locate(company, version, proposalType, true);
            SftpClient.DirEntry[] entries = listProposalFolder(location.folderPath());
            ProposalMetadata metadata = metadataFile.read(location.folderPath(), entries);
            SftpClient.DirEntry existingExcel = findExistingExcelForOverwrite(location.folderPath(), entries, metadata);
            String filename = uploadFilename(existingExcel, originalFilename);
            String path = SftpFolders.path(location.folderPath(), filename);

            // Overwrite the Excel first, then mark the proposal as "In review" for it
            template.execute(session -> {
                session.write(new ByteArrayInputStream(fileBytes), path);
                return null;
            });
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            String type = uploadType(location, metadata, proposalType);
            metadataFile.writeAfterUpload(location.folderPath(), entries,
                    new ProposalMetadataFile.Upload(location.company(), location.version(), filename, type), now);

            String createdDate;
            if (metadata != null && metadata.createdDate() != null) {
                createdDate = metadata.createdDate();
            } else if (existingExcel != null) {
                createdDate = IsoTimes.created(existingExcel);
            } else {
                createdDate = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }

            return new ProposalFileDetailsDto(
                    location.company(),
                    location.version(),
                    filename,
                    path,
                    ProposalExcelFiles.contentType(fileBytes),
                    fileBytes.length,
                    createdDate,
                    metadata != null ? metadata.createdBy() : null,
                    metadata != null ? metadata.description() : null,
                    Base64.getEncoder().encodeToString(fileBytes),
                    type
            );
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Failed to overwrite proposal file for company '{}' and version '{}': {}", company, version, e.getMessage(), e);
            throw new StorageException("Unable to overwrite proposal file on SFTP storage: " + e.getMessage(), e);
        }
    }

    @Override
    public void deleteProposal(String company, String version) {
        deleteProposal(company, version, null);
    }

    @Override
    public void deleteProposal(String company, String version, String proposalType) {
        validateRequest(company, version, proposalType);
        try {
            ProposalLocation location = locate(company, version, proposalType, false);
            SftpClient.DirEntry[] entries = template.list(location.folderPath());

            template.execute(session -> {
                deleteContents(session, location.folderPath(), entries);
                session.rmdir(location.folderPath());
                // Deleting a type folder can leave an empty version folder, and that an empty company folder
                if (location.type() != null) {
                    removeIfEmpty(session, location.versionPath(), "version");
                }
                removeIfEmpty(session, location.companyPath(), "company");
                return null;
            });

            log.info("Successfully deleted proposal directory '{}' from SFTP", location.folderPath());
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Failed to delete proposal for company '{}' and version '{}': {}", company, version, e.getMessage(), e);
            throw new StorageException("Unable to delete proposal from SFTP storage: " + e.getMessage(), e);
        }
    }

    private void deleteRecursively(Session<SftpClient.DirEntry> session, String path) throws IOException {
        deleteContents(session, path, session.list(path));
        session.rmdir(path);
    }

    private void deleteContents(Session<SftpClient.DirEntry> session, String path, SftpClient.DirEntry[] entries) throws IOException {
        if (entries == null) {
            return;
        }
        for (SftpClient.DirEntry entry : entries) {
            if (SftpFolders.isSpecial(entry.getFilename())) {
                continue;
            }
            String childPath = SftpFolders.path(path, entry.getFilename());
            if (SftpFolders.isDirectory(entry)) {
                deleteRecursively(session, childPath);
            } else {
                session.remove(childPath);
            }
        }
    }

    // Removes a folder that has nothing left in it; failing to do so does not fail the delete
    private void removeIfEmpty(Session<SftpClient.DirEntry> session, String path, String kind) {
        try {
            SftpClient.DirEntry[] entries = session.list(path);
            if (entries != null) {
                for (SftpClient.DirEntry entry : entries) {
                    if (!SftpFolders.isSpecial(entry.getFilename())) {
                        return;
                    }
                }
            }
            session.rmdir(path);
            log.info("Cleaned up empty {} directory '{}'", kind, path);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not remove empty {} directory '{}': {}", kind, path, e.getMessage());
        }
    }

    // The existing Excel keeps its name; otherwise the uploaded name, or a default
    private static String uploadFilename(SftpClient.DirEntry existingExcel, String originalFilename) {
        if (existingExcel != null) {
            return existingExcel.getFilename();
        }
        if (originalFilename != null && !originalFilename.isBlank()) {
            return SftpFolders.sanitizeSegment(originalFilename);
        }
        return "mappingproposal.xlsx";
    }

    // Type folder name, else the requested type, else the type in the metadata; always lowercase
    private static String uploadType(ProposalLocation location, ProposalMetadata metadata, String requestedType) {
        if (location.type() != null) {
            return location.type().toLowerCase(Locale.ROOT);
        }
        if (requestedType != null) {
            return requestedType.toLowerCase(Locale.ROOT);
        }
        return metadata != null && metadata.proposalType() != null ? metadata.proposalType().toLowerCase(Locale.ROOT) : null;
    }

    /**
     * Where a proposal lives on SFTP. {@code folderPath} is the type folder when the version has one,
     * otherwise the version folder itself; {@code type} is the actual name of that type folder, or null.
     */
    private record ProposalLocation(String company, String version, String companyPath,
                                    String versionPath, String folderPath, String type) {
    }

    /** The Excel of a proposal with the metadata next to it. */
    private record ProposalExcel(ProposalLocation location, ProposalMetadata metadata,
                                 SftpClient.DirEntry entry, String path, byte[] content) {

        // A record compares arrays by reference; compare the Excel content instead
        @Override
        public boolean equals(Object other) {
            return other instanceof ProposalExcel(var otherLocation, var otherMetadata, var otherEntry,
                                                  var otherPath, var otherContent)
                    && Objects.equals(location, otherLocation)
                    && Objects.equals(metadata, otherMetadata)
                    && Objects.equals(entry, otherEntry)
                    && Objects.equals(path, otherPath)
                    && Arrays.equals(content, otherContent);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(location, metadata, entry, path) + Arrays.hashCode(content);
        }

        @Override
        public String toString() {
            return "ProposalExcel[path=" + path + ", bytes=" + content.length + "]";
        }
    }

    private void validateRequest(String company, String version, String proposalType) {
        validateCompany(company);
        validateVersion(version);
        validateProposalTypeIfPresent(proposalType);
        SftpFolders.sanitizeSegment(company);
        SftpFolders.sanitizeSegment(version);
        if (proposalType != null) {
            SftpFolders.sanitizeSegment(proposalType);
        }
    }

    /**
     * Finds company, version and proposal type folders, case-insensitively. Without a requested type,
     * {@code pickFirstType} decides whether the first type folder of the version is used (reading,
     * uploading) or the whole version folder (deleting).
     */
    private ProposalLocation locate(String company, String version, String proposalType, boolean pickFirstType) {
        String rootPath = normalizePath(properties.basePath());
        String resolvedCompany = folders.findSubfolder(rootPath, SftpFolders.sanitizeSegment(company));
        if (resolvedCompany == null) {
            throw new EntityNotFoundException("Company directory '" + company + "' does not exist");
        }

        String companyPath = SftpFolders.path(rootPath, resolvedCompany);
        String resolvedVersion = folders.findSubfolder(companyPath, SftpFolders.sanitizeSegment(version));
        if (resolvedVersion == null) {
            throw new EntityNotFoundException("Version directory '" + version + "' does not exist for company '" + resolvedCompany + "'");
        }

        String versionPath = SftpFolders.path(companyPath, resolvedVersion);
        String type = null;
        if (proposalType != null && !proposalType.isBlank()) {
            type = folders.findSubfolder(versionPath, SftpFolders.sanitizeSegment(proposalType).toLowerCase(Locale.ROOT));
            // Older proposals keep their files directly in the version folder
            if (type == null && !metadataFile.exists(versionPath)) {
                throw new EntityNotFoundException("Proposal type directory '" + proposalType + "' does not exist for company '"
                        + resolvedCompany + "' and version '" + resolvedVersion + "'");
            }
        } else if (pickFirstType) {
            type = folders.subfolders(versionPath).stream().findFirst().orElse(null);
        }

        String folderPath = type != null ? SftpFolders.path(versionPath, type) : versionPath;
        return new ProposalLocation(resolvedCompany, resolvedVersion, companyPath, versionPath, folderPath, type);
    }

    private SftpClient.DirEntry[] listProposalFolder(String folderPath) {
        SftpClient.DirEntry[] entries = folders.list(folderPath);
        if (entries.length == 0) {
            throw new EntityNotFoundException("No files found in directory '" + folderPath + "'");
        }
        return entries;
    }

    private SftpClient.DirEntry findExistingExcelForOverwrite(
            String folderPath, SftpClient.DirEntry[] entries, ProposalMetadata metadata) {
        String preferredFilename = metadata != null ? metadata.filename() : null;
        SftpClient.DirEntry preferred = ProposalExcelFiles.findPreferred(entries, preferredFilename);
        if (preferred != null) {
            return preferred;
        }
        SftpClient.DirEntry unreadableExcelFallback = null;
        for (SftpClient.DirEntry candidate : ProposalExcelFiles.candidates(entries)) {
            String candidatePath = SftpFolders.path(folderPath, candidate.getFilename());
            try {
                byte[] bytes = readRemoteFile(candidatePath);
                if (FileTypeDetector.isExcel(bytes)) {
                    return candidate;
                }
            } catch (RuntimeException e) {
                log.debug("Skipping unreadable overwrite candidate '{}': {}", candidatePath, e.getMessage());
                String lower = candidate.getFilename().toLowerCase(Locale.ROOT);
                if (unreadableExcelFallback == null && (lower.endsWith(".xlsx") || lower.endsWith(".xls"))) {
                    unreadableExcelFallback = candidate;
                }
            }
        }
        return unreadableExcelFallback;
    }

    private ProposalExcel readProposalExcel(ProposalLocation location) {
        SftpClient.DirEntry[] entries = listProposalFolder(location.folderPath());
        ProposalMetadata metadata = metadataFile.read(location.folderPath(), entries);
        String preferredFilename = metadata != null ? metadata.filename() : null;
        SftpClient.DirEntry preferred = ProposalExcelFiles.findPreferred(entries, preferredFilename);
        if (preferred != null) {
            String path = SftpFolders.path(location.folderPath(), preferred.getFilename());
            byte[] bytes = readRemoteFile(path);
            return new ProposalExcel(location, metadata, preferred, path, bytes);
        }

        for (SftpClient.DirEntry candidate : ProposalExcelFiles.candidates(entries)) {
            String path = SftpFolders.path(location.folderPath(), candidate.getFilename());
            byte[] bytes = readRemoteFile(path);
            if (FileTypeDetector.isExcel(bytes)) {
                return new ProposalExcel(location, metadata, candidate, path, bytes);
            }
        }

        throw new EntityNotFoundException("No Excel proposal file found for company '" + location.company()
                + "' and version '" + location.version() + "'");
    }

    private byte[] readRemoteFile(String path) {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        if (!template.get(path, in -> in.transferTo(content))) {
            throw new StorageException("Failed to read file from SFTP storage: " + path);
        }
        return content.toByteArray();
    }

    // Type folder name, else the type in the metadata, else the requested type; always lowercase
    private static String proposalTypeOf(ProposalLocation location, ProposalMetadata metadata, String requestedType) {
        if (location.type() != null) {
            return location.type().toLowerCase(Locale.ROOT);
        }
        if (metadata != null && metadata.proposalType() != null) {
            return metadata.proposalType().toLowerCase(Locale.ROOT);
        }
        return requestedType != null ? requestedType.toLowerCase(Locale.ROOT) : null;
    }

    private void validateExcelBytes(byte[] fileBytes) {
        if (!FileTypeDetector.isExcel(fileBytes)) {
            throw new IllegalArgumentException("Uploaded file is not a valid Excel file (.xlsx or .xls)");
        }
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(fileBytes))) {
            if (wb.getNumberOfSheets() == 0) {
                throw new IllegalArgumentException("Uploaded Excel file has no sheets");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("Uploaded file is not a valid Excel file (.xlsx or .xls): " + e.getMessage(), e);
        }
    }

    // A known step status, or null (the frontend then shows "Niet uitgevoerd")
    private static String stepStatus(String value) {
        if (value == null) {
            return null;
        }
        String upper = value.trim().toUpperCase(Locale.ROOT);
        return STEP_STATUSES.contains(upper) ? upper : null;
    }

    // The requested proposal type in lowercase, or null to show all types
    private String typeFilter(String proposalType) {
        if (proposalType == null || proposalType.isBlank()) {
            return null;
        }
        validateProposalTypeIfPresent(proposalType);
        return SftpFolders.sanitizeSegment(proposalType).toLowerCase(Locale.ROOT);
    }

    private void validateCompany(String company) {
        if (company == null || company.isBlank()) {
            throw new IllegalArgumentException("Company parameter must not be empty");
        }
        if (company.length() > MAX_COMPANY_LENGTH) {
            throw new IllegalArgumentException("Company parameter must not exceed " + MAX_COMPANY_LENGTH + " characters");
        }
    }

    private void validateVersion(String version) {
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("Version parameter must not be empty");
        }
    }

    private void validateProposalTypeIfPresent(String proposalType) {
        if (proposalType != null) {
            if (proposalType.isBlank()) {
                throw new IllegalArgumentException("Proposal type parameter must not be empty");
            }
            if (proposalType.length() > MAX_PROPOSAL_TYPE_LENGTH) {
                throw new IllegalArgumentException("Proposal type parameter must not exceed " + MAX_PROPOSAL_TYPE_LENGTH + " characters");
            }
        }
    }

    private String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "/Proposals";
        }
        String trimmed = path.trim();
        if (trimmed.endsWith(SftpFolders.SEPARATOR)) {
            return trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
