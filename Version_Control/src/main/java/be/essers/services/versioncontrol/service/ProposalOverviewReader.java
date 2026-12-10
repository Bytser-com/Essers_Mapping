package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.domain.dto.CompanyProposalOverviewDto;
import be.essers.services.versioncontrol.domain.dto.ProposalMetadata;
import be.essers.services.versioncontrol.exception.EntityNotFoundException;
import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the proposal overview: per company the latest valid proposal of each proposal type.
 * Proposals live in {@code <root>/<company>/<version>/<type>/}, or for older ones directly in the version folder.
 */
final class ProposalOverviewReader {

    private static final Logger log = LoggerFactory.getLogger(ProposalOverviewReader.class);

    // Statuses the overview can show (same values as Mapping_Proposal writes in proposal.json)
    private static final Set<String> PROPOSAL_STATUSES =
            Set.of("AI_GENERATING", "READY_FOR_REVIEW", "IN_REVIEW", "In review", "AI_CHECKING_REVIEW", "RETURNED");
    private static final Set<String> AI_STATUSES = Set.of("RUNNING", "FAILED");

    private final SftpFolders folders;
    private final ProposalMetadataFile metadataFile;

    ProposalOverviewReader(SftpFolders folders, ProposalMetadataFile metadataFile) {
        this.folders = folders;
        this.metadataFile = metadataFile;
    }

    /** Latest proposals of all companies, newest upload first. */
    List<CompanyProposalOverviewDto> all(String rootPath, String typeFilter) {
        if (!folders.exists(rootPath)) {
            log.warn("Root proposals directory '{}' does not exist on SFTP server", rootPath);
            return Collections.emptyList();
        }

        List<CompanyProposalOverviewDto> results = new ArrayList<>();
        for (String company : folders.subfolders(rootPath)) {
            String companyPath = SftpFolders.path(rootPath, company);
            results.addAll(latestPerType(companyPath, company, versions(companyPath), typeFilter));
        }

        // Newest upload first; the company name keeps the order stable
        results.sort(Comparator
                .comparing((CompanyProposalOverviewDto p) -> IsoTimes.parse(p.createdDate()),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(CompanyProposalOverviewDto::company, String.CASE_INSENSITIVE_ORDER));
        return results;
    }

    /**
     * Latest proposals of one company. When none is valid, the newest version is still shown so the
     * company does not disappear from the overview.
     */
    List<CompanyProposalOverviewDto> forCompany(String rootPath, String company, String typeFilter) {
        String resolvedCompany = folders.findSubfolder(rootPath, company);
        if (resolvedCompany == null) {
            throw new EntityNotFoundException("Company directory '" + company + "' does not exist at " + rootPath);
        }

        String companyPath = SftpFolders.path(rootPath, resolvedCompany);
        List<String> versions = versions(companyPath);
        if (versions.isEmpty()) {
            throw noVersions(resolvedCompany);
        }

        List<CompanyProposalOverviewDto> overviews = latestPerType(companyPath, resolvedCompany, versions, typeFilter);
        if (!overviews.isEmpty()) {
            return overviews;
        }
        String latestVersion = versions.get(versions.size() - 1);
        CompanyProposalOverviewDto fallback = newestVersion(resolvedCompany, latestVersion,
                SftpFolders.path(companyPath, latestVersion), typeFilter);
        if (fallback == null) {
            throw noVersions(resolvedCompany);
        }
        return List.of(fallback);
    }

    // Walks the versions from newest to oldest and keeps the first valid proposal per type
    private List<CompanyProposalOverviewDto> latestPerType(String companyPath, String company,
                                                           List<String> versions, String typeFilter) {
        Map<String, CompanyProposalOverviewDto> latestByType = new LinkedHashMap<>();
        for (int i = versions.size() - 1; i >= 0; i--) {
            String version = versions.get(i);
            String versionPath = SftpFolders.path(companyPath, version);
            SftpClient.DirEntry[] versionEntries = folders.list(versionPath);
            List<String> typeFolders = subfolderNames(versionEntries);

            if (typeFolders.isEmpty()) {
                addVersionFolder(latestByType, company, version, versionPath, versionEntries, typeFilter);
            }
            for (String typeName : typeFolders) {
                if (matches(typeName, typeFilter) && !latestByType.containsKey(typeName.toLowerCase(Locale.ROOT))) {
                    addTypeFolder(latestByType, company, version, SftpFolders.path(versionPath, typeName), typeName);
                }
            }

            if (typeFilter != null && !latestByType.isEmpty()) {
                break;
            }
        }
        return new ArrayList<>(latestByType.values());
    }

    private void addTypeFolder(Map<String, CompanyProposalOverviewDto> latestByType, String company,
                               String version, String typePath, String typeName) {
        SftpClient.DirEntry[] entries = folders.list(typePath);
        ProposalMetadata metadata = metadataFile.read(typePath, entries);
        if (isShowable(metadata, typePath)) {
            String type = typeName.toLowerCase(Locale.ROOT);
            latestByType.put(type, toOverview(company, version, typePath, type, entries, metadata));
        }
    }

    // Older proposals: the files and the type in the metadata sit directly in the version folder
    private void addVersionFolder(Map<String, CompanyProposalOverviewDto> latestByType, String company, String version,
                                  String versionPath, SftpClient.DirEntry[] entries, String typeFilter) {
        ProposalMetadata metadata = metadataFile.read(versionPath, entries);
        if (!isShowable(metadata, versionPath)) {
            return;
        }
        String type = metadata.proposalType() != null ? metadata.proposalType().toLowerCase(Locale.ROOT) : "";
        if (typeFilter == null || typeFilter.equalsIgnoreCase(type)) {
            latestByType.computeIfAbsent(type, key -> toOverview(company, version, versionPath, key, entries, metadata));
        }
    }

    // The newest version as it is, also when its metadata is missing or invalid
    private CompanyProposalOverviewDto newestVersion(String company, String version, String versionPath, String typeFilter) {
        SftpClient.DirEntry[] versionEntries = folders.list(versionPath);
        for (String typeFolder : subfolderNames(versionEntries)) {
            if (matches(typeFolder, typeFilter)) {
                String typePath = SftpFolders.path(versionPath, typeFolder);
                SftpClient.DirEntry[] typeEntries = folders.list(typePath);
                return toOverview(company, version, typePath, typeFolder.toLowerCase(Locale.ROOT), typeEntries,
                        metadataFile.read(typePath, typeEntries));
            }
        }
        ProposalMetadata metadata = metadataFile.read(versionPath, versionEntries);
        String type = metadata != null && metadata.proposalType() != null ? metadata.proposalType().toLowerCase(Locale.ROOT) : null;
        if (typeFilter != null && (type == null || !type.equalsIgnoreCase(typeFilter))) {
            return null;
        }
        return toOverview(company, version, versionPath, type, versionEntries, metadata);
    }

    // Proposals without metadata or status are skipped silently; invalid ones are logged
    private static boolean isShowable(ProposalMetadata metadata, String path) {
        if (metadata == null || metadata.status() == null) {
            return false;
        }
        String problem = problem(metadata);
        if (problem != null) {
            log.warn("Skipping proposal {}: {}", path, problem);
        }
        return problem == null;
    }

    // Why the proposal cannot be shown in the overview, or null when it is valid
    private static String problem(ProposalMetadata metadata) {
        if (!PROPOSAL_STATUSES.contains(metadata.status())) {
            return "unknown status '" + metadata.status() + "'";
        }
        if (metadata.aiStatus() != null && !metadata.aiStatus().isBlank() && !AI_STATUSES.contains(metadata.aiStatus())) {
            return "unknown AI status '" + metadata.aiStatus() + "'";
        }
        if (IsoTimes.parse(metadata.createdDate()) == null) {
            return "upload time is missing or not an ISO 8601 timestamp";
        }
        return null;
    }

    private static CompanyProposalOverviewDto toOverview(String company, String version, String folderPath, String proposalType,
                                                         SftpClient.DirEntry[] entries, ProposalMetadata metadata) {
        SftpClient.DirEntry excelEntry = ProposalExcelFiles.find(entries, metadata != null ? metadata.filename() : null);
        String filename = filename(excelEntry, metadata);
        String createdDate = createdDate(excelEntry, metadata);
        String type = overviewType(proposalType, metadata);

        return new CompanyProposalOverviewDto(
                company,
                version,
                filename,
                filename != null ? SftpFolders.path(folderPath, filename) : null,
                createdDate,
                metadata != null ? metadata.createdBy() : null,
                metadata != null ? metadata.description() : null,
                metadata != null ? metadata.status() : null,
                metadata != null ? metadata.aiStatus() : null,
                metadata != null ? metadata.company() : null,
                type
        );
    }

    // The Excel found in the folder, else the name in the metadata
    private static String filename(SftpClient.DirEntry excelEntry, ProposalMetadata metadata) {
        if (excelEntry != null) {
            return excelEntry.getFilename();
        }
        return metadata != null ? metadata.filename() : null;
    }

    // Upload time from the metadata, else when the Excel was created on SFTP
    private static String createdDate(SftpClient.DirEntry excelEntry, ProposalMetadata metadata) {
        if (metadata != null && metadata.createdDate() != null) {
            return metadata.createdDate();
        }
        return IsoTimes.created(excelEntry);
    }

    // Type folder name, else the type in the metadata; lowercase
    private static String overviewType(String proposalType, ProposalMetadata metadata) {
        if (proposalType != null && !proposalType.isBlank()) {
            return proposalType.toLowerCase(Locale.ROOT);
        }
        return metadata != null && metadata.proposalType() != null ? metadata.proposalType().toLowerCase(Locale.ROOT) : null;
    }

    // Version folders of a company, sorted from oldest to newest (v2 before v10)
    private List<String> versions(String companyPath) {
        List<String> versions = folders.subfolders(companyPath);
        versions.sort(VersionComparator.INSTANCE);
        return versions;
    }

    private static List<String> subfolderNames(SftpClient.DirEntry[] entries) {
        List<String> names = new ArrayList<>();
        for (SftpClient.DirEntry entry : entries) {
            if (!SftpFolders.isSpecial(entry.getFilename()) && SftpFolders.isDirectory(entry)) {
                names.add(entry.getFilename());
            }
        }
        return names;
    }

    private static boolean matches(String typeName, String typeFilter) {
        return typeFilter == null || typeName.equalsIgnoreCase(typeFilter);
    }

    private static EntityNotFoundException noVersions(String company) {
        return new EntityNotFoundException("No proposal versions found for company '" + company + "'");
    }
}
