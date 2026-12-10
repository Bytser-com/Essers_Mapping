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
import java.util.Base64;
import java.util.List;
import java.util.Locale;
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
        } catch (Exception e) {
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
                    ProposalExcelFiles.contentType(excel.entry().getFilename()),
                    excel.content().length,
                    createdDate,
                    metadata != null ? metadata.createdBy() : null,
                    metadata != null ? metadata.description() : null,
                    Base64.getEncoder().encodeToString(excel.content()),
                    proposalTypeOf(excel.location(), metadata, proposalType)
            );
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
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
        } catch (Exception e) {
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
            String targetFolderPath = location.folderPath();
            String resolvedCompany = location.company();
            String resolvedVersion = location.version();
            String resolvedProposalType = location.type();

            SftpClient.DirEntry[] folderEntries = listProposalFolder(targetFolderPath);
            ProposalMetadata metadata = metadataFile.read(targetFolderPath, folderEntries);
            SftpClient.DirEntry existingExcelEntry = ProposalExcelFiles.find(folderEntries, metadata != null ? metadata.filename() : null);

            String targetFilename;
            if (existingExcelEntry != null) {
                targetFilename = existingExcelEntry.getFilename();
            } else if (originalFilename != null && !originalFilename.isBlank()) {
                targetFilename = SftpFolders.sanitizeSegment(originalFilename);
            } else {
                targetFilename = "mappingproposal.xlsx";
            }

            String targetFullPath = SftpFolders.path(targetFolderPath, targetFilename);

            // Overwrite the Excel first, then mark the proposal as "In review" for it
            template.execute(session -> {
                session.write(new ByteArrayInputStream(fileBytes), targetFullPath);
                return null;
            });

            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            String effectiveType = (resolvedProposalType != null)
                    ? resolvedProposalType.toLowerCase()
                    : (proposalType != null ? proposalType.toLowerCase() : (metadata != null && metadata.proposalType() != null ? metadata.proposalType().toLowerCase() : null));
            metadataFile.writeAfterUpload(targetFolderPath, folderEntries,
                    new ProposalMetadataFile.Upload(resolvedCompany, resolvedVersion, targetFilename, effectiveType), now);
            String nowIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

            String base64Content = Base64.getEncoder().encodeToString(fileBytes);
            String contentType = ProposalExcelFiles.contentType(targetFilename);
            String createdDate = (metadata != null && metadata.createdDate() != null)
                    ? metadata.createdDate()
                    : (existingExcelEntry != null ? IsoTimes.created(existingExcelEntry) : nowIso);
            String createdBy = (metadata != null) ? metadata.createdBy() : null;
            String description = (metadata != null) ? metadata.description() : null;

            return new ProposalFileDetailsDto(
                    resolvedCompany,
                    resolvedVersion,
                    targetFilename,
                    targetFullPath,
                    contentType,
                    fileBytes.length,
                    createdDate,
                    createdBy,
                    description,
                    base64Content,
                    effectiveType
            );
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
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
            String targetDeletePath = location.folderPath();
            String versionPath = location.versionPath();
            String companyPath = location.companyPath();
            boolean finalIsTypeSubdir = location.type() != null;
            SftpClient.DirEntry[] targetEntries = template.list(targetDeletePath);

            template.execute(session -> {
                if (targetEntries != null) {
                    for (SftpClient.DirEntry entry : targetEntries) {
                        String name = entry.getFilename();
                        if (SftpFolders.isSpecial(name)) {
                            continue;
                        }
                        String childPath = SftpFolders.path(targetDeletePath, name);
                        if (SftpFolders.isDirectory(entry)) {
                            deleteRecursively(session, childPath);
                        } else {
                            session.remove(childPath);
                        }
                    }
                }
                session.rmdir(targetDeletePath);

                // If deleted a type subdirectory, clean up empty version directory if no other entries remain
                if (finalIsTypeSubdir) {
                    SftpClient.DirEntry[] remainingInVersion = template.list(versionPath);
                    boolean versionEmpty = true;
                    if (remainingInVersion != null) {
                        for (SftpClient.DirEntry entry : remainingInVersion) {
                            if (!SftpFolders.isSpecial(entry.getFilename())) {
                                versionEmpty = false;
                                break;
                            }
                        }
                    }
                    if (versionEmpty) {
                        try {
                            session.rmdir(versionPath);
                            log.info("Cleaned up empty version directory '{}'", versionPath);
                        } catch (Exception ex) {
                            log.warn("Could not remove empty version directory '{}': {}", versionPath, ex.getMessage());
                        }
                    }
                }

                // Clean up empty company directory if no other versions/files remain
                SftpClient.DirEntry[] remaining = template.list(companyPath);
                boolean isEmpty = true;
                if (remaining != null) {
                    for (SftpClient.DirEntry entry : remaining) {
                        if (!SftpFolders.isSpecial(entry.getFilename())) {
                            isEmpty = false;
                            break;
                        }
                    }
                }
                if (isEmpty) {
                    try {
                        session.rmdir(companyPath);
                        log.info("Cleaned up empty company directory '{}'", companyPath);
                    } catch (Exception ex) {
                        log.warn("Could not remove empty company directory '{}': {}", companyPath, ex.getMessage());
                    }
                }
                return null;
            });

            log.info("Successfully deleted proposal directory '{}' from SFTP", targetDeletePath);
        } catch (EntityNotFoundException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to delete proposal for company '{}' and version '{}': {}", company, version, e.getMessage(), e);
            throw new StorageException("Unable to delete proposal from SFTP storage: " + e.getMessage(), e);
        }
    }

    private void deleteRecursively(Session<SftpClient.DirEntry> session, String path) throws IOException {
        SftpClient.DirEntry[] entries = session.list(path);
        if (entries != null) {
            for (SftpClient.DirEntry entry : entries) {
                String name = entry.getFilename();
                if (SftpFolders.isSpecial(name)) {
                    continue;
                }
                String childPath = SftpFolders.path(path, name);
                if (SftpFolders.isDirectory(entry)) {
                    deleteRecursively(session, childPath);
                } else {
                    session.remove(childPath);
                }
            }
        }
        session.rmdir(path);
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
            type = folders.findSubfolder(versionPath, SftpFolders.sanitizeSegment(proposalType).toLowerCase());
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

    private ProposalExcel readProposalExcel(ProposalLocation location) {
        SftpClient.DirEntry[] entries = listProposalFolder(location.folderPath());
        ProposalMetadata metadata = metadataFile.read(location.folderPath(), entries);
        SftpClient.DirEntry entry = ProposalExcelFiles.find(entries, metadata != null ? metadata.filename() : null);
        if (entry == null) {
            throw new EntityNotFoundException("No Excel proposal file found for company '" + location.company()
                    + "' and version '" + location.version() + "'");
        }

        String path = SftpFolders.path(location.folderPath(), entry.getFilename());
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        if (!template.get(path, in -> in.transferTo(content))) {
            throw new StorageException("Failed to read file from SFTP storage: " + path);
        }
        return new ProposalExcel(location, metadata, entry, path, content.toByteArray());
    }

    // Type folder name, else the type in the metadata, else the requested type; always lowercase
    private static String proposalTypeOf(ProposalLocation location, ProposalMetadata metadata, String requestedType) {
        if (location.type() != null) {
            return location.type().toLowerCase();
        }
        if (metadata != null && metadata.proposalType() != null) {
            return metadata.proposalType().toLowerCase();
        }
        return requestedType != null ? requestedType.toLowerCase() : null;
    }

    private void validateExcelBytes(byte[] fileBytes) {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(fileBytes))) {
            if (wb.getNumberOfSheets() == 0) {
                throw new IllegalArgumentException("Uploaded Excel file has no sheets");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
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
        return SftpFolders.sanitizeSegment(proposalType).toLowerCase();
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
