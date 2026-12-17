package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.config.SftpProperties;
import be.essers.services.versioncontrol.domain.dto.CompanyProposalOverviewDto;
import be.essers.services.versioncontrol.domain.dto.ProposalFileDataDto;
import be.essers.services.versioncontrol.domain.dto.ProposalFileDetailsDto;
import be.essers.services.versioncontrol.domain.dto.ProposalRowDto;
import be.essers.services.versioncontrol.exception.EntityNotFoundException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.integration.file.remote.InputStreamCallback;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SftpProposalStorageServiceTest {

    @Mock
    private SftpRemoteFileTemplate template;

    private SftpProperties properties;
    private ObjectMapper objectMapper;
    private SftpProposalStorageService service;

    @BeforeEach
    void setUp() {
        properties = new SftpProperties("localhost", 22, "sftpuser", "sftppass", null, null, "/Proposals", true);
        objectMapper = new ObjectMapper();
        service = new SftpProposalStorageService(template, properties, objectMapper);
    }

    private SftpClient.DirEntry createEntry(String name, boolean isDir) {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(isDir ? SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY : SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        attrs.setPermissions(isDir ? 0040755 : 0100644);
        attrs.setModifyTime(FileTime.from(Instant.parse("2026-11-10T12:00:00Z")));
        return new SftpClient.DirEntry(name, name, attrs);
    }

    @Test
    @DisplayName("listProposals for company returns latest version and metadata")
    void listProposals_forCompany_returnsLatestVersionWithMetadata() {
        String company = "VanRoey";
        String companyPath = "/Proposals/VanRoey";

        when(template.exists(companyPath)).thenReturn(true);

        SftpClient.DirEntry v1 = createEntry("v1", true);
        SftpClient.DirEntry v2 = createEntry("v2", true);
        SftpClient.DirEntry v3 = createEntry("v3", true);
        when(template.list(companyPath)).thenReturn(new SftpClient.DirEntry[]{v1, v2, v3});

        String v3Path = "/Proposals/VanRoey/v3";
        SftpClient.DirEntry excelFile = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaFile = createEntry("metadata.json", false);
        when(template.list(v3Path)).thenReturn(new SftpClient.DirEntry[]{excelFile, metaFile});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "filename": "mappingproposal.xlsx",
                  "createdDate": "2026-11-10T14:30:00Z",
                  "createdBy": "Jane Doe",
                  "description": "Warehouse update",
                  "status": "READY_FOR_REVIEW",
                  "ai_status": null
                }
                """;

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v3/metadata.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> results = service.listProposals(company);

        assertEquals(1, results.size());
        CompanyProposalOverviewDto dto = results.get(0);
        assertEquals("VanRoey", dto.company());
        assertEquals("v3", dto.latestVersion());
        assertEquals("mappingproposal.xlsx", dto.filename());
        assertEquals("/Proposals/VanRoey/v3/mappingproposal.xlsx", dto.fullPath());
        assertEquals("2026-11-10T14:30:00Z", dto.createdDate());
        assertEquals("Jane Doe", dto.createdBy());
        assertEquals("Warehouse update", dto.description());
        assertEquals("READY_FOR_REVIEW", dto.status());
        assertNull(dto.aiStatus());
    }

    @Test
    @DisplayName("listProposals supports proposal.json fallback with Python fields")
    void listProposals_supportsProposalJsonFallback() {
        String company = "Ostavel";
        String companyPath = "/Proposals/Ostavel";

        when(template.exists(companyPath)).thenReturn(true);

        SftpClient.DirEntry v1 = createEntry("v1", true);
        when(template.list(companyPath)).thenReturn(new SftpClient.DirEntry[]{v1});

        String v1Path = "/Proposals/Ostavel/v1";
        SftpClient.DirEntry excelFile = createEntry("MProposal-Ostavel_V1.xlsx", false);
        SftpClient.DirEntry proposalFile = createEntry("proposal.json", false);
        when(template.list(v1Path)).thenReturn(new SftpClient.DirEntry[]{excelFile, proposalFile});

        String proposalJson = """
                {
                  "customer": "Ostavel",
                  "uploaded_at": "2026-10-30T13:30:00+01:00",
                  "status": "AI_GENERATING",
                  "ai_status": "RUNNING"
                }
                """;

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(proposalJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/Ostavel/v1/proposal.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> results = service.listProposals(company);

        assertEquals(1, results.size());
        CompanyProposalOverviewDto dto = results.get(0);
        assertEquals("Ostavel", dto.company());
        assertEquals("v1", dto.latestVersion());
        assertEquals("MProposal-Ostavel_V1.xlsx", dto.filename());
        assertEquals("2026-10-30T13:30:00+01:00", dto.createdDate());
        assertEquals("AI_GENERATING", dto.status());
        assertEquals("RUNNING", dto.aiStatus());
    }

    @Test
    @DisplayName("listProposals falls back to file modify time when metadata.json is absent")
    void listProposals_fallbackWhenMetadataMissing() {
        String company = "VanRoey";
        String companyPath = "/Proposals/VanRoey";

        when(template.exists(companyPath)).thenReturn(true);

        SftpClient.DirEntry v1 = createEntry("v1", true);
        when(template.list(companyPath)).thenReturn(new SftpClient.DirEntry[]{v1});

        String v1Path = "/Proposals/VanRoey/v1";
        SftpClient.DirEntry excelFile = createEntry("proposal.xlsx", false);
        when(template.list(v1Path)).thenReturn(new SftpClient.DirEntry[]{excelFile});

        List<CompanyProposalOverviewDto> results = service.listProposals(company);

        assertEquals(1, results.size());
        CompanyProposalOverviewDto dto = results.get(0);
        assertEquals("VanRoey", dto.company());
        assertEquals("v1", dto.latestVersion());
        assertEquals("proposal.xlsx", dto.filename());
        assertEquals("2026-11-10T12:00:00Z", dto.createdDate());
        assertNull(dto.createdBy());
    }

    // Puts a version folder with an Excel file and a proposal.json with the given content on the mocked SFTP
    private void mockVersionWithProposalJson(String versionPath, String proposalJson) {
        SftpClient.DirEntry excel = createEntry("proposal.xlsx", false);
        SftpClient.DirEntry json = createEntry("proposal.json", false);
        when(template.list(versionPath)).thenReturn(new SftpClient.DirEntry[]{excel, json});
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(proposalJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(versionPath + "/proposal.json"), any(InputStreamCallback.class));
    }

    private String proposalJson(String uploadedAt, String status) {
        return "{\"uploaded_at\": \"" + uploadedAt + "\", \"status\": \"" + status + "\"}";
    }

    private void mockCompanies(String... companies) {
        when(template.exists("/Proposals")).thenReturn(true);
        SftpClient.DirEntry[] entries = new SftpClient.DirEntry[companies.length];
        for (int i = 0; i < companies.length; i++) {
            entries[i] = createEntry(companies[i], true);
        }
        when(template.list("/Proposals")).thenReturn(entries);
    }

    private void mockVersions(String company, String... versions) {
        SftpClient.DirEntry[] entries = new SftpClient.DirEntry[versions.length];
        for (int i = 0; i < versions.length; i++) {
            entries[i] = createEntry(versions[i], true);
        }
        when(template.list("/Proposals/" + company)).thenReturn(entries);
    }

    @Test
    @DisplayName("TC-57-02 listProposals without company returns all companies with their latest version")
    void listProposals_allCompanies_returnsLatestVersionForEach() {
        mockCompanies("VanRoey", "Google");

        // VanRoey has v1 and v10 -> v10 is latest
        mockVersions("VanRoey", "v1", "v10");
        mockVersionWithProposalJson("/Proposals/VanRoey/v1", proposalJson("2026-11-01T10:00:00+01:00", "READY_FOR_REVIEW"));
        mockVersionWithProposalJson("/Proposals/VanRoey/v10", proposalJson("2026-11-10T10:00:00+01:00", "READY_FOR_REVIEW"));

        // Google has v2 -> v2 is latest
        mockVersions("Google", "v2");
        mockVersionWithProposalJson("/Proposals/Google/v2", proposalJson("2026-11-09T10:00:00+01:00", "IN_REVIEW"));

        List<CompanyProposalOverviewDto> results = service.listProposals(null);

        assertEquals(2, results.size());
        assertEquals("VanRoey", results.get(0).company());
        assertEquals("v10", results.get(0).latestVersion());
        assertEquals("Google", results.get(1).company());
        assertEquals("v2", results.get(1).latestVersion());
    }

    @Test
    @DisplayName("TC-57-03 the newest upload is first, also when the timezones differ")
    void listProposals_allCompanies_newestUploadFirst() {
        mockCompanies("KlantA", "KlantB", "KlantC", "KlantD");
        mockVersions("KlantA", "v1");
        mockVersionWithProposalJson("/Proposals/KlantA/v1", proposalJson("2026-10-20T10:00:00+02:00", "READY_FOR_REVIEW"));
        mockVersions("KlantB", "v1");
        mockVersionWithProposalJson("/Proposals/KlantB/v1", proposalJson("2026-10-22T10:00:00+02:00", "READY_FOR_REVIEW"));
        mockVersions("KlantC", "v1");
        mockVersionWithProposalJson("/Proposals/KlantC/v1", proposalJson("2026-10-21T10:00:00+02:00", "READY_FOR_REVIEW"));
        // 09:30 UTC = 11:30 in Brussels, so newer than KlantB
        mockVersions("KlantD", "v1");
        mockVersionWithProposalJson("/Proposals/KlantD/v1", proposalJson("2026-10-22T09:30:00Z", "READY_FOR_REVIEW"));

        List<CompanyProposalOverviewDto> results = service.listProposals(null);

        assertEquals(List.of("KlantD", "KlantB", "KlantC", "KlantA"),
                results.stream().map(CompanyProposalOverviewDto::company).toList());
    }

    @Test
    @DisplayName("TC-86-02 the overview sends the customer name from proposal.json next to the folder name")
    void listProposals_allCompanies_returnsCustomerNameFromProposalJson() {
        mockCompanies("klant-b");
        mockVersions("klant-b", "v1");
        mockVersionWithProposalJson("/Proposals/klant-b/v1",
                "{\"customer\": \"Klant B\", \"uploaded_at\": \"2026-10-22T10:00:00+02:00\", \"status\": \"READY_FOR_REVIEW\"}");

        List<CompanyProposalOverviewDto> results = service.listProposals(null);

        assertEquals(1, results.size());
        assertEquals("klant-b", results.get(0).company());
        assertEquals("Klant B", results.get(0).customerName());
    }

    @Test
    @DisplayName("TC-57-01 a proposal with missing or invalid data is skipped, the others are shown")
    void listProposals_allCompanies_skipsInvalidProposals() {
        mockCompanies("KlantB", "BadJson", "UnknownStatus", "NoUploadTime", "NoProposalJson");

        mockVersions("KlantB", "v1");
        mockVersionWithProposalJson("/Proposals/KlantB/v1", proposalJson("2026-10-22T10:00:00+02:00", "READY_FOR_REVIEW"));

        mockVersions("BadJson", "v1");
        mockVersionWithProposalJson("/Proposals/BadJson/v1", "INVALID_JSON_@@@");

        mockVersions("UnknownStatus", "v1");
        mockVersionWithProposalJson("/Proposals/UnknownStatus/v1", proposalJson("2026-10-22T10:00:00+02:00", "DONE"));

        mockVersions("NoUploadTime", "v1");
        mockVersionWithProposalJson("/Proposals/NoUploadTime/v1", "{\"status\": \"READY_FOR_REVIEW\"}");

        mockVersions("NoProposalJson", "v1");
        when(template.list("/Proposals/NoProposalJson/v1"))
                .thenReturn(new SftpClient.DirEntry[]{createEntry("proposal.xlsx", false)});

        List<CompanyProposalOverviewDto> results = service.listProposals(null);

        assertEquals(1, results.size());
        assertEquals("KlantB", results.get(0).company());
    }

    @Test
    @DisplayName("TC-57-01 when the newest version is broken, the newest valid version is shown")
    void listProposals_allCompanies_brokenNewestVersionFallsBackToPreviousVersion() {
        mockCompanies("KlantA");
        mockVersions("KlantA", "v1", "v2");
        mockVersionWithProposalJson("/Proposals/KlantA/v1", proposalJson("2026-10-20T10:00:00+02:00", "IN_REVIEW"));
        mockVersionWithProposalJson("/Proposals/KlantA/v2", "INVALID_JSON_@@@");

        List<CompanyProposalOverviewDto> results = service.listProposals(null);

        assertEquals(1, results.size());
        assertEquals("v1", results.get(0).latestVersion());
        assertEquals("IN_REVIEW", results.get(0).status());
    }

    @Test
    @DisplayName("listProposals with non-existent company throws EntityNotFoundException")
    void listProposals_companyNotFound_throwsEntityNotFound() {
        when(template.exists("/Proposals/UnknownCompany")).thenReturn(false);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () -> service.listProposals("UnknownCompany"));
    }

    @Test
    @DisplayName("listProposals with path traversal throws IllegalArgumentException")
    void listProposals_pathTraversal_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> service.listProposals("../etc"));
        assertThrows(IllegalArgumentException.class, () -> service.listProposals("VanRoey/sub"));
    }

    @Test
    @DisplayName("getProposalFile returns file content encoded as Base64 with metadata")
    void getProposalFile_success() {
        String company = "VanRoey";
        String version = "v3";
        String versionPath = "/Proposals/VanRoey/v3";

        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("metadata.json", false);
        when(template.list(versionPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "filename": "mappingproposal.xlsx",
                  "createdDate": "2026-11-10T14:30:00Z",
                  "createdBy": "Jane Doe",
                  "description": "Warehouse update"
                }
                """;

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v3/metadata.json"), any(InputStreamCallback.class));

        byte[] fakeExcelBytes = "FAKE_EXCEL_DATA_CONTENT".getBytes(StandardCharsets.UTF_8);
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(fakeExcelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v3/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDetailsDto result = service.getProposalFile(company, version);

        assertNotNull(result);
        assertEquals("VanRoey", result.company());
        assertEquals("v3", result.version());
        assertEquals("mappingproposal.xlsx", result.filename());
        assertEquals("/Proposals/VanRoey/v3/mappingproposal.xlsx", result.fullPath());
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", result.contentType());
        assertEquals(fakeExcelBytes.length, result.sizeBytes());
        assertEquals("2026-11-10T14:30:00Z", result.createdDate());
        assertEquals("Jane Doe", result.createdBy());
        assertEquals("Warehouse update", result.description());
        assertEquals(Base64.getEncoder().encodeToString(fakeExcelBytes), result.fileContentBase64());
    }

    @Test
    @DisplayName("getProposalFile throws EntityNotFoundException when company or version does not exist")
    void getProposalFile_notFound_throwsEntityNotFound() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(false);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () -> service.getProposalFile("VanRoey", "v1"));
    }

    @Test
    @DisplayName("getProposalFile resolves company and version case-insensitively")
    void getProposalFile_caseInsensitiveResolution() {
        when(template.exists("/Proposals/vanroey")).thenReturn(false);
        SftpClient.DirEntry vanRoeyDir = createEntry("VanRoey", true);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[]{vanRoeyDir});

        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(false);
        SftpClient.DirEntry v3Dir = createEntry("V3", true);
        when(template.list("/Proposals/VanRoey")).thenReturn(new SftpClient.DirEntry[]{v3Dir});

        SftpClient.DirEntry excel = createEntry("test.xls", false);
        when(template.list("/Proposals/VanRoey/V3")).thenReturn(new SftpClient.DirEntry[]{excel});

        byte[] xlsBytes = new byte[]{
                (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1,
                0x00, 0x00
        };
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(xlsBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/V3/test.xls"), any(InputStreamCallback.class));

        ProposalFileDetailsDto result = service.getProposalFile("vanroey", "v3");

        assertEquals("VanRoey", result.company());
        assertEquals("V3", result.version());
        assertEquals("test.xls", result.filename());
        assertEquals("application/vnd.ms-excel", result.contentType());
    }

    @Test
    @DisplayName("listAllProposals returns empty list when rootPath does not exist")
    void listAllProposals_rootNotExists_returnsEmptyList() {
        when(template.exists("/Proposals")).thenReturn(false);

        List<CompanyProposalOverviewDto> list = service.listProposals(null);

        assertTrue(list.isEmpty());
    }

    @Test
    @DisplayName("listAllProposals ignores non-directory entries in root")
    void listAllProposals_ignoresNonDirectoryEntriesInRoot() {
        when(template.exists("/Proposals")).thenReturn(true);
        SftpClient.DirEntry fileInRoot = createEntry("readme.txt", false);
        SftpClient.DirEntry dotDir = createEntry(".", true);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[]{fileInRoot, dotDir});

        List<CompanyProposalOverviewDto> list = service.listProposals(null);

        assertTrue(list.isEmpty());
    }

    @Test
    @DisplayName("listProposals for company with no versions throws EntityNotFoundException")
    void listProposals_companyWithNoVersions_throwsEntityNotFound() {
        when(template.exists("/Proposals/EmptyCompany")).thenReturn(true);
        when(template.list("/Proposals/EmptyCompany")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () -> service.listProposals("EmptyCompany"));
    }

    @Test
    @DisplayName("getProposalFile throws EntityNotFoundException when no Excel file exists in version folder")
    void getProposalFile_noExcelInVersion_throwsEntityNotFound() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v1")).thenReturn(true);

        SftpClient.DirEntry txtFile = createEntry("notes.txt", false);
        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{txtFile});
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream("plain text notes".getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/notes.txt"), any(InputStreamCallback.class));

        assertThrows(EntityNotFoundException.class, () -> service.getProposalFile("VanRoey", "v1"));
    }

    @Test
    @DisplayName("getProposalFile throws StorageException when SFTP read fails")
    void getProposalFile_sftpReadFails_throwsStorageException() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v1")).thenReturn(true);

        SftpClient.DirEntry excel = createEntry("plan.xlsx", false);
        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{excel});

        when(template.get(eq("/Proposals/VanRoey/v1/plan.xlsx"), any(InputStreamCallback.class))).thenReturn(false);

        assertThrows(be.essers.services.versioncontrol.exception.StorageException.class,
                () -> service.getProposalFile("VanRoey", "v1"));
    }

    @Test
    @DisplayName("Handles corrupted metadata.json gracefully by logging warning and falling back")
    void readMetadata_corruptedJson_fallsBackGracefully() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        SftpClient.DirEntry v1 = createEntry("v1", true);
        when(template.list("/Proposals/VanRoey")).thenReturn(new SftpClient.DirEntry[]{v1});

        SftpClient.DirEntry excel = createEntry("plan.xlsx", false);
        SftpClient.DirEntry meta = createEntry("metadata.json", false);
        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{excel, meta});

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream("INVALID_JSON_@@@".getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/metadata.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> result = service.listProposals("VanRoey");

        assertEquals(1, result.size());
        assertEquals("plan.xlsx", result.get(0).filename());
        assertNull(result.get(0).createdBy());
    }

    @Test
    @DisplayName("getProposalFile throws IllegalArgumentException for empty parameters or path traversal")
    void getProposalFile_invalidParams_throwsException() {
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFile("", "v1"));
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFile("VanRoey", ""));
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFile("../etc", "v1"));
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFile("VanRoey", "../etc"));
    }

    @Test
    @DisplayName("readMetadata falls back to template.exists when versionEntries is null")
    void readMetadata_fallsBackToTemplateExistsWhenVersionEntriesNull() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        SftpClient.DirEntry v1 = createEntry("v1", true);
        when(template.list("/Proposals/VanRoey")).thenReturn(new SftpClient.DirEntry[]{v1});

        when(template.list("/Proposals/VanRoey/v1")).thenReturn(null);
        when(template.exists("/Proposals/VanRoey/v1/metadata.json")).thenReturn(true);

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v1",
                  "filename": "mappingproposal.xlsx",
                  "status": "APPROVED"
                }
                """;

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/metadata.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> results = service.listProposals("VanRoey");
        assertEquals(1, results.size());
        assertEquals("APPROVED", results.get(0).status());
    }

    @Test
    @DisplayName("listProposals handles general exception with StorageException")
    void listProposals_generalException_throwsStorageException() {
        when(template.exists("/Proposals")).thenThrow(new RuntimeException("Connection failed"));
        assertThrows(be.essers.services.versioncontrol.exception.StorageException.class,
                () -> service.listProposals(null));
    }

    @Test
    @DisplayName("getProposalFileData returns parsed Excel rows and file metadata")
    void getProposalFileData_success() throws Exception {
        String company = "VanRoey";
        String version = "v3";
        String versionPath = "/Proposals/VanRoey/v3";

        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("metadata.json", false);
        when(template.list(versionPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "filename": "mappingproposal.xlsx",
                  "uploaded_at": "2026-10-20T16:45:00+02:00",
                  "updated_at": "2026-11-11T23:03:02+00:00",
                  "createdBy": "Jane Doe",
                  "status": "READY_FOR_REVIEW"
                }
                """;

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v3/metadata.json"), any(InputStreamCallback.class));

        // Create Excel in memory with Apache POI
        byte[] excelBytes;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("Mapping Proposal");
            org.apache.poi.ss.usermodel.Row r0 = sheet.createRow(0);
            r0.createCell(0).setCellValue("source_field");
            r0.createCell(1).setCellValue("target_field");
            r0.createCell(2).setCellValue("score");
            r0.createCell(3).setCellValue("comment");

            org.apache.poi.ss.usermodel.Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("OrderNo");
            r1.createCell(1).setCellValue("DeliveryNumber");
            r1.createCell(2).setCellValue(95);
            r1.createCell(3).setCellValue("Direct semantic match");

            org.apache.poi.ss.usermodel.Row r2 = sheet.createRow(2);
            r2.createCell(0).setCellValue("CustomerRef");
            r2.createCell(1).setCellValue("AccountRef");
            r2.createCell(2).setCellValue(70.5);
            r2.createCell(3).setCellValue("Review required");

            wb.write(baos);
            excelBytes = baos.toByteArray();
        }

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(excelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v3/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDataDto result = service.getProposalFileData(company, version);

        assertNotNull(result);
        assertEquals("v3", result.version());
        assertEquals("VanRoey", result.companyname());
        assertEquals("2026-10-20", result.uploadDate());
        assertEquals("16:45:00", result.uploadTime());
        assertEquals("2026-11-11", result.updatedDate());
        assertEquals("23:03:02", result.updatedTime());
        assertEquals("Jane Doe", result.createdBy());
        assertEquals("READY_FOR_REVIEW", result.status());
        assertNotNull(result.rows());
        assertEquals(2, result.rows().size());

        ProposalRowDto row1 = result.rows().get(0);
        assertEquals("OrderNo", row1.sourceField());
        assertEquals("DeliveryNumber", row1.targetField());
        assertEquals(95, row1.score());
        assertEquals("Direct semantic match", row1.comment());

        ProposalRowDto row2 = result.rows().get(1);
        assertEquals("CustomerRef", row2.sourceField());
        assertEquals("AccountRef", row2.targetField());
        assertEquals(70.5, row2.score());
        assertEquals("Review required", row2.comment());
    }

    // A proposal folder with the given metadata.json and a small Excel (story IT2627T06-63 tests)
    private void mockProposalWithMetadata(String metaJson) throws Exception {
        String versionPath = "/Proposals/VanRoey/v3";
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists(versionPath)).thenReturn(true);
        when(template.list(versionPath)).thenReturn(new SftpClient.DirEntry[]{
                createEntry("mappingproposal.xlsx", false), createEntry("metadata.json", false)});
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(versionPath + "/metadata.json"), any(InputStreamCallback.class));

        byte[] excelBytes;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Row header = wb.createSheet("Mapping Proposal").createRow(0);
            header.createCell(0).setCellValue("source_field");
            header.createCell(1).setCellValue("target_field");
            wb.write(baos);
            excelBytes = baos.toByteArray();
        }
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(excelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(versionPath + "/mappingproposal.xlsx"), any(InputStreamCallback.class));
    }

    @Test
    @DisplayName("TC-63-04 getProposalFileData returns the status of the AI review and of the conversion")
    void getProposalFileData_returnsReviewAndConversionStatus() throws Exception {
        mockProposalWithMetadata("""
                {"company": "VanRoey", "status": "AI_CHECKING_REVIEW",
                 "review_status": "SUCCEEDED", "conversion_status": "FAILED"}
                """);

        ProposalFileDataDto result = service.getProposalFileData("VanRoey", "v3");

        assertEquals("SUCCEEDED", result.reviewStatus());
        assertEquals("FAILED", result.conversionStatus());
    }

    @Test
    @DisplayName("TC-63-01 getProposalFileData returns no step status for a proposal that was not submitted")
    void getProposalFileData_withoutStepStatus_returnsNull() throws Exception {
        mockProposalWithMetadata("""
                {"company": "VanRoey", "status": "READY_FOR_REVIEW"}
                """);

        ProposalFileDataDto result = service.getProposalFileData("VanRoey", "v3");

        // The frontend shows "Niet uitgevoerd" for a missing status
        assertNull(result.reviewStatus());
        assertNull(result.conversionStatus());
    }

    @Test
    @DisplayName("getProposalFileData ignores an unknown step status and accepts lower case")
    void getProposalFileData_unknownStepStatus_returnsNull() throws Exception {
        mockProposalWithMetadata("""
                {"company": "VanRoey", "status": "AI_CHECKING_REVIEW",
                 "review_status": "running", "conversion_status": "HALF_DONE"}
                """);

        ProposalFileDataDto result = service.getProposalFileData("VanRoey", "v3");

        assertEquals("RUNNING", result.reviewStatus());
        assertNull(result.conversionStatus());
    }

    @Test
    @DisplayName("getProposalFileData throws EntityNotFoundException when company does not exist")
    void getProposalFileData_companyNotFound_throwsEntityNotFound() {
        when(template.exists("/Proposals/NonExisting")).thenReturn(false);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class,
                () -> service.getProposalFileData("NonExisting", "v1"));
    }

    @Test
    @DisplayName("getProposalFileData throws IllegalArgumentException for empty or invalid parameters")
    void getProposalFileData_invalidParams_throwsException() {
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFileData("", "v1"));
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFileData("VanRoey", ""));
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFileData("../etc", "v1"));
        assertThrows(IllegalArgumentException.class, () -> service.getProposalFileData("VanRoey", "../etc"));
    }

    @Test
    @DisplayName("getProposalFileData throws StorageException when SFTP read fails")
    void getProposalFileData_sftpReadFails_throwsStorageException() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v1")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("plan.xlsx", false);
        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{excelEntry});

        when(template.get(eq("/Proposals/VanRoey/v1/plan.xlsx"), any(InputStreamCallback.class)))
                .thenReturn(false);

        assertThrows(be.essers.services.versioncontrol.exception.StorageException.class,
                () -> service.getProposalFileData("VanRoey", "v1"));
    }

    @Test
    @DisplayName("getProposalFileData resolves company and version case-insensitively")
    void getProposalFileData_caseInsensitiveResolution() throws Exception {
        when(template.exists("/Proposals/vanroey")).thenReturn(false);
        SftpClient.DirEntry companyEntry = createEntry("VanRoey", true);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[]{companyEntry});

        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        when(template.list("/Proposals/VanRoey/v3")).thenReturn(new SftpClient.DirEntry[]{excelEntry});

        byte[] excelBytes;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("Mapping Proposal");
            org.apache.poi.ss.usermodel.Row r0 = sheet.createRow(0);
            r0.createCell(0).setCellValue("source_field");
            r0.createCell(1).setCellValue("target_field");
            r0.createCell(2).setCellValue("score");
            r0.createCell(3).setCellValue("comment");
            org.apache.poi.ss.usermodel.Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("SrcA");
            r1.createCell(1).setCellValue("TgtA");
            r1.createCell(2).setCellValue(99);
            r1.createCell(3).setCellValue("OK");
            wb.write(baos);
            excelBytes = baos.toByteArray();
        }

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(excelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v3/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDataDto result = service.getProposalFileData("vanroey", "v3");

        assertNotNull(result);
        assertEquals("VanRoey", result.companyname());
        assertEquals("v3", result.version());
        assertEquals(1, result.rows().size());
        assertEquals("SrcA", result.rows().get(0).sourceField());
    }

    @Test
    @DisplayName("getProposalFileData throws EntityNotFoundException when version does not exist")
    void getProposalFileData_versionNotFound_throwsEntityNotFound() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v99")).thenReturn(false);
        when(template.list("/Proposals/VanRoey")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class,
                () -> service.getProposalFileData("VanRoey", "v99"));
    }

    @Test
    @DisplayName("getProposalFileData throws EntityNotFoundException when no Excel exists in version folder")
    void getProposalFileData_noExcelInVersion_throwsEntityNotFound() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v1")).thenReturn(true);

        SftpClient.DirEntry textEntry = createEntry("notes.txt", false);
        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{textEntry});
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream("plain text notes".getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/notes.txt"), any(InputStreamCallback.class));

        assertThrows(EntityNotFoundException.class,
                () -> service.getProposalFileData("VanRoey", "v1"));
    }

    @Test
    @DisplayName("getProposalFileData falls back to proposal.json when metadata.json is not present")
    void getProposalFileData_fallbackToProposalJson() throws Exception {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v1")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("proposal.xlsx", false);
        SftpClient.DirEntry proposalJsonEntry = createEntry("proposal.json", false);
        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{excelEntry, proposalJsonEntry});

        String proposalJson = """
                {
                  "customer": "VanRoey Customer",
                  "version": "v1",
                  "uploaded_at": "2026-10-15T08:30:00Z",
                  "status": "IN_REVIEW",
                  "creator": "System"
                }
                """;

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(proposalJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/proposal.json"), any(InputStreamCallback.class));

        byte[] emptyExcelBytes;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Mapping Proposal");
            wb.write(baos);
            emptyExcelBytes = baos.toByteArray();
        }

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(emptyExcelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/proposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDataDto result = service.getProposalFileData("VanRoey", "v1");

        assertNotNull(result);
        assertEquals("VanRoey Customer", result.companyname());
        assertEquals("2026-10-15", result.uploadDate());
        assertEquals("08:30:00", result.uploadTime());
        assertEquals("IN_REVIEW", result.status());
        assertEquals("System", result.createdBy());
        assertTrue(result.rows().isEmpty());
    }

    @Test
    @DisplayName("getProposalFileData falls back to Excel file modify time when updated_at is absent")
    void getProposalFileData_updatedAtFromModifyTimeFallback() throws Exception {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v1")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        // modify time set on excelEntry
        excelEntry.getAttributes().setModifyTime(FileTime.from(Instant.parse("2026-11-12T11:22:33Z")));

        when(template.list("/Proposals/VanRoey/v1")).thenReturn(new SftpClient.DirEntry[]{excelEntry});

        byte[] excelBytes;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Mapping Proposal");
            wb.write(baos);
            excelBytes = baos.toByteArray();
        }

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(excelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/VanRoey/v1/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDataDto result = service.getProposalFileData("VanRoey", "v1");

        assertNotNull(result);
        assertEquals("2026-11-12", result.updatedDate());
        assertEquals("11:22:33", result.updatedTime());
    }

    @Test
    @DisplayName("overwriteProposalFile successfully overwrites Excel and updates metadata")
    void overwriteProposalFile_success() throws Exception {
        when(template.exists("/Proposals/vanroey")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v3")).thenReturn(true);

        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("proposal.json", false);
        when(template.list("/Proposals/vanroey/v3")).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String initialJson = """
                {
                  "company": "vanroey",
                  "version": "v3",
                  "status": "AI_GENERATING",
                  "createdDate": "2026-11-01T10:00:00Z"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(initialJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/vanroey/v3/proposal.json"), any(InputStreamCallback.class));

        Session<SftpClient.DirEntry> session = org.mockito.Mockito.mock();
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());

        byte[] validExcel;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Sheet1");
            wb.write(baos);
            validExcel = baos.toByteArray();
        }

        ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", validExcel, "new_name.xlsx");

        assertNotNull(details);
        assertEquals("vanroey", details.company());
        assertEquals("v3", details.version());
        assertEquals("mappingproposal.xlsx", details.filename());
        assertEquals("/Proposals/vanroey/v3/mappingproposal.xlsx", details.fullPath());

        // Verify excel written to target path
        org.mockito.Mockito.verify(session).write(any(InputStream.class), eq("/Proposals/vanroey/v3/mappingproposal.xlsx"));

        // Verify metadata written to proposal.json with status "In review"
        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        org.mockito.Mockito.verify(session).write(streamCaptor.capture(), eq("/Proposals/vanroey/v3/proposal.json"));

        List<InputStream> capturedStreams = streamCaptor.getAllValues();
        // The last captured stream is the metadata JSON
        InputStream metaStream = capturedStreams.get(capturedStreams.size() - 1);
        String savedMeta = new String(metaStream.readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(savedMeta.contains("\"status\" : \"In review\"") || savedMeta.contains("\"status\":\"In review\""));
        assertTrue(savedMeta.contains("updated_time"));
        assertTrue(savedMeta.contains("updated_date"));
    }

    @Test
    @DisplayName("overwriteProposalFile clears the review and conversion results of the previous Excel")
    void overwriteProposalFile_clearsPreviousReviewResults() throws Exception {
        String savedMeta = overwriteAndReadMetadata("""
                {
                  "company": "vanroey",
                  "version": "v3",
                  "status": "IN_REVIEW",
                  "ai_status": "FAILED",
                  "review_status": "SUCCEEDED",
                  "conversion_status": "FAILED",
                  "ai_review": { "decision": "REJECTED" },
                  "ai_review_error": "timeout",
                  "conversion_error": "Packages storage not reachable",
                  "approval_description": "Eerste versie"
                }
                """);

        JsonNode meta = objectMapper.readTree(savedMeta);
        for (String field : List.of("review_status", "conversion_status", "ai_status", "ai_review",
                "ai_review_error", "conversion_error")) {
            assertFalse(meta.has(field), field + " should be removed");
        }
        assertEquals("In review", meta.get("status").asString());
        assertEquals("Eerste versie", meta.get("approval_description").asString());
    }

    /** Uploads a new Excel over a proposal with the given proposal.json and returns the saved metadata. */
    private String overwriteAndReadMetadata(String initialJson) throws Exception {
        when(template.exists("/Proposals/vanroey")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v3")).thenReturn(true);
        when(template.list("/Proposals/vanroey/v3")).thenReturn(new SftpClient.DirEntry[]{
                createEntry("mappingproposal.xlsx", false), createEntry("proposal.json", false)});
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(initialJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/vanroey/v3/proposal.json"), any(InputStreamCallback.class));

        Session<SftpClient.DirEntry> session = org.mockito.Mockito.mock();
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());

        byte[] excel;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Sheet1");
            wb.write(out);
            excel = out.toByteArray();
        }
        service.overwriteProposalFile("vanroey", "v3", excel, "new_name.xlsx");

        ArgumentCaptor<InputStream> metaCaptor = ArgumentCaptor.forClass(InputStream.class);
        org.mockito.Mockito.verify(session).write(metaCaptor.capture(), eq("/Proposals/vanroey/v3/proposal.json"));
        return new String(metaCaptor.getValue().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("overwriteProposalFile throws IllegalArgumentException for corrupt non-Excel data")
    void overwriteProposalFile_invalidExcel_throwsIllegalArgument() {
        byte[] invalidData = "not an excel file".getBytes(StandardCharsets.UTF_8);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.overwriteProposalFile("vanroey", "v3", invalidData, "test.xlsx"));
        assertTrue(ex.getMessage().contains("not a valid Excel file"));
    }

    @Test
    @DisplayName("overwriteProposalFile throws EntityNotFoundException when company does not exist")
    void overwriteProposalFile_companyNotFound_throwsEntityNotFound() {
        byte[] validExcel;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Sheet1");
            wb.write(baos);
            validExcel = baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () ->
                service.overwriteProposalFile("NonExisting", "v1", validExcel, null));
    }

    @Test
    @DisplayName("deleteProposal deletes files and rmdir version directory")
    void deleteProposal_validParams_deletesFilesAndDirectory() throws Exception {
        String company = "vanroey";
        String version = "v2";

        SftpClient.DirEntry compEntry = createEntry("vanroey", true);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[]{compEntry});

        SftpClient.DirEntry v2Entry = createEntry("v2", true);
        when(template.list("/Proposals/vanroey")).thenReturn(new SftpClient.DirEntry[]{v2Entry});

        SftpClient.DirEntry excelFile = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaFile = createEntry("metadata.json", false);
        SftpClient.DirEntry dotDir = createEntry(".", true);
        when(template.list("/Proposals/vanroey/v2")).thenReturn(new SftpClient.DirEntry[]{excelFile, metaFile, dotDir});

        Session<SftpClient.DirEntry> session = org.mockito.Mockito.mock();
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());

        service.deleteProposal(company, version);

        org.mockito.Mockito.verify(session).remove("/Proposals/vanroey/v2/mappingproposal.xlsx");
        org.mockito.Mockito.verify(session).remove("/Proposals/vanroey/v2/metadata.json");
        org.mockito.Mockito.verify(session).rmdir("/Proposals/vanroey/v2");
    }

    @Test
    @DisplayName("deleteProposal throws EntityNotFoundException when company does not exist")
    void deleteProposal_companyNotFound_throwsEntityNotFound() {
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () ->
                service.deleteProposal("NonExisting", "v1"));
    }

    @Test
    @DisplayName("deleteProposal throws EntityNotFoundException when version does not exist")
    void deleteProposal_versionNotFound_throwsEntityNotFound() {
        SftpClient.DirEntry compEntry = createEntry("vanroey", true);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[]{compEntry});
        when(template.list("/Proposals/vanroey")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () ->
                service.deleteProposal("vanroey", "v99"));
    }

    @Test
    @DisplayName("deleteProposal throws IllegalArgumentException when parameters are blank")
    void deleteProposal_blankParams_throwsIllegalArgument() {
        assertThrows(IllegalArgumentException.class, () -> service.deleteProposal("", "v1"));
        assertThrows(IllegalArgumentException.class, () -> service.deleteProposal("vanroey", ""));
    }

    @Test
    @DisplayName("listProposals with proposalType subdirectory returns proposalType and updated fullPath")
    void listProposals_withProposalTypeSubdirectory_returnsProposalTypeAndPath() {
        String company = "VanRoey";
        String companyPath = "/Proposals/VanRoey";

        when(template.exists(companyPath)).thenReturn(true);
        SftpClient.DirEntry v3 = createEntry("v3", true);
        when(template.list(companyPath)).thenReturn(new SftpClient.DirEntry[]{v3});

        String v3Path = "/Proposals/VanRoey/v3";
        SftpClient.DirEntry inboundDir = createEntry("inbound", true);
        when(template.list(v3Path)).thenReturn(new SftpClient.DirEntry[]{inboundDir});

        String inboundPath = "/Proposals/VanRoey/v3/inbound";
        SftpClient.DirEntry excelFile = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaFile = createEntry("proposal.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelFile, metaFile});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "proposal_type": "inbound",
                  "filename": "mappingproposal.xlsx",
                  "createdDate": "2026-11-10T14:30:00Z",
                  "createdBy": "Jane Doe",
                  "status": "READY_FOR_REVIEW"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/proposal.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> results = service.listProposals(company);

        assertEquals(1, results.size());
        CompanyProposalOverviewDto dto = results.get(0);
        assertEquals("VanRoey", dto.company());
        assertEquals("v3", dto.latestVersion());
        assertEquals("inbound", dto.proposalType());
        assertEquals("mappingproposal.xlsx", dto.filename());
        assertEquals("/Proposals/VanRoey/v3/inbound/mappingproposal.xlsx", dto.fullPath());
        assertEquals("Jane Doe", dto.createdBy());
        assertEquals("READY_FOR_REVIEW", dto.status());
    }

    @Test
    @DisplayName("listProposals filtered by proposalType returns only matching proposal")
    void listProposals_filteredByProposalType() {
        String company = "VanRoey";
        String companyPath = "/Proposals/VanRoey";

        when(template.exists(companyPath)).thenReturn(true);
        SftpClient.DirEntry v3 = createEntry("v3", true);
        when(template.list(companyPath)).thenReturn(new SftpClient.DirEntry[]{v3});

        String v3Path = "/Proposals/VanRoey/v3";
        SftpClient.DirEntry inboundDir = createEntry("inbound", true);
        SftpClient.DirEntry outboundDir = createEntry("outbound", true);
        when(template.list(v3Path)).thenReturn(new SftpClient.DirEntry[]{inboundDir, outboundDir});

        String outboundPath = "/Proposals/VanRoey/v3/outbound";
        SftpClient.DirEntry excelFile = createEntry("outbound.xlsx", false);
        SftpClient.DirEntry metaFile = createEntry("proposal.json", false);
        when(template.list(outboundPath)).thenReturn(new SftpClient.DirEntry[]{excelFile, metaFile});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "proposal_type": "outbound",
                  "filename": "outbound.xlsx",
                  "createdDate": "2026-11-10T14:30:00Z",
                  "createdBy": "Jane Doe",
                  "status": "READY_FOR_REVIEW"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(outboundPath + "/proposal.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> results = service.listProposals(company, "outbound");

        assertEquals(1, results.size());
        assertEquals("outbound", results.get(0).proposalType());
        assertEquals("outbound.xlsx", results.get(0).filename());
        assertEquals("/Proposals/VanRoey/v3/outbound/outbound.xlsx", results.get(0).fullPath());
    }

    @Test
    @DisplayName("getProposalFile with proposalType resolves subdirectory and returns file details")
    void getProposalFile_withProposalType_resolvesSubdirectory() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3/inbound")).thenReturn(true);

        String inboundPath = "/Proposals/VanRoey/v3/inbound";
        SftpClient.DirEntry excel = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry meta = createEntry("proposal.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excel, meta});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "proposal_type": "inbound",
                  "createdDate": "2026-11-10T14:30:00Z",
                  "createdBy": "Jane Doe"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/proposal.json"), any(InputStreamCallback.class));

        byte[] validXlsx;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Mapping");
            wb.write(baos);
            validXlsx = baos.toByteArray();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(validXlsx)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDetailsDto result = service.getProposalFile("VanRoey", "v3", "inbound");

        assertNotNull(result);
        assertEquals("VanRoey", result.company());
        assertEquals("v3", result.version());
        assertEquals("inbound", result.proposalType());
        assertEquals("mappingproposal.xlsx", result.filename());
        assertEquals("/Proposals/VanRoey/v3/inbound/mappingproposal.xlsx", result.fullPath());
        assertEquals("Jane Doe", result.createdBy());
    }

    @Test
    @DisplayName("getProposalFile throws EntityNotFoundException when proposalType directory does not exist")
    void getProposalFile_proposalTypeNotFound_throwsEntityNotFound() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3/nonexisting")).thenReturn(false);
        when(template.list("/Proposals/VanRoey/v3")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () ->
                service.getProposalFile("VanRoey", "v3", "nonexisting"));
    }

    @Test
    @DisplayName("getProposalFileData with proposalType resolves subdirectory and returns rows and proposalType")
    void getProposalFileData_withProposalType_returnsRowsAndProposalType() throws Exception {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3/inbound")).thenReturn(true);

        String inboundPath = "/Proposals/VanRoey/v3/inbound";
        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("proposal.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String metaJson = """
                {
                  "company": "VanRoey Customer",
                  "version": "v3",
                  "proposal_type": "inbound",
                  "createdDate": "2026-11-10T14:30:00Z",
                  "createdBy": "Jane Doe",
                  "status": "READY_FOR_REVIEW"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/proposal.json"), any(InputStreamCallback.class));

        byte[] excelBytes;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("Mapping Proposal");
            org.apache.poi.ss.usermodel.Row r0 = sheet.createRow(0);
            r0.createCell(0).setCellValue("source_field");
            r0.createCell(1).setCellValue("target_field");
            r0.createCell(2).setCellValue("score");
            r0.createCell(3).setCellValue("comment");
            org.apache.poi.ss.usermodel.Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("src_field");
            r1.createCell(1).setCellValue("dst_field");
            r1.createCell(2).setCellValue(99);
            r1.createCell(3).setCellValue("Auto matched");
            wb.write(baos);
            excelBytes = baos.toByteArray();
        }

        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(excelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDataDto result = service.getProposalFileData("VanRoey", "v3", "inbound");

        assertNotNull(result);
        assertEquals("v3", result.version());
        assertEquals("VanRoey Customer", result.companyname());
        assertEquals("inbound", result.proposalType());
        assertEquals("Jane Doe", result.createdBy());
        assertEquals("READY_FOR_REVIEW", result.status());
        assertEquals(1, result.rows().size());
        assertEquals("src_field", result.rows().get(0).sourceField());
        assertEquals("dst_field", result.rows().get(0).targetField());
    }

    @Test
    @DisplayName("overwriteProposalFile with proposalType writes to subdirectory and updates proposal_type metadata")
    void overwriteProposalFile_withProposalType_writesToSubdirAndUpdatesMetadata() throws Exception {
        when(template.exists("/Proposals/vanroey")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v3")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v3/inbound")).thenReturn(true);

        String inboundPath = "/Proposals/vanroey/v3/inbound";
        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("proposal.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String initialJson = """
                {
                  "company": "vanroey",
                  "version": "v3",
                  "proposal_type": "inbound",
                  "status": "AI_GENERATING",
                  "createdDate": "2026-11-01T10:00:00Z"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(initialJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/proposal.json"), any(InputStreamCallback.class));

        Session<SftpClient.DirEntry> session = org.mockito.Mockito.mock();
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());

        byte[] validExcel;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Sheet1");
            wb.write(baos);
            validExcel = baos.toByteArray();
        }

        ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", "inbound", validExcel, "new_name.xlsx");

        assertNotNull(details);
        assertEquals("vanroey", details.company());
        assertEquals("v3", details.version());
        assertEquals("inbound", details.proposalType());
        assertEquals("mappingproposal.xlsx", details.filename());
        assertEquals("/Proposals/vanroey/v3/inbound/mappingproposal.xlsx", details.fullPath());

        // Verify excel written to target path
        org.mockito.Mockito.verify(session).write(any(InputStream.class), eq("/Proposals/vanroey/v3/inbound/mappingproposal.xlsx"));

        // Verify metadata updated
        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        org.mockito.Mockito.verify(session).write(streamCaptor.capture(), eq("/Proposals/vanroey/v3/inbound/proposal.json"));

        List<InputStream> capturedStreams = streamCaptor.getAllValues();
        InputStream metaStream = capturedStreams.get(capturedStreams.size() - 1);
        String savedMeta = new String(metaStream.readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(savedMeta.contains("\"status\" : \"In review\"") || savedMeta.contains("\"status\":\"In review\""));
        assertTrue(savedMeta.contains("\"proposal_type\" : \"inbound\"") || savedMeta.contains("\"proposal_type\":\"inbound\""));
        assertTrue(savedMeta.contains("\"proposalType\" : \"inbound\"") || savedMeta.contains("\"proposalType\":\"inbound\""));
    }

    @Test
    @DisplayName("deleteProposal with proposalType deletes subdirectory and cleans up empty parent directories")
    void deleteProposal_withProposalType_deletesSubdirAndCleansUp() throws Exception {
        String company = "vanroey";
        String version = "v2";
        String proposalType = "inbound";

        when(template.exists("/Proposals/vanroey")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v2")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v2/inbound")).thenReturn(true);

        String inboundPath = "/Proposals/vanroey/v2/inbound";
        SftpClient.DirEntry excelFile = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaFile = createEntry("proposal.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelFile, metaFile});

        Session<SftpClient.DirEntry> session = org.mockito.Mockito.mock();
        // Remaining in v2 is empty after inbound removal
        when(session.list("/Proposals/vanroey/v2")).thenReturn(new SftpClient.DirEntry[0]);
        // Remaining in company is empty after v2 removal
        when(session.list("/Proposals/vanroey")).thenReturn(new SftpClient.DirEntry[0]);
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());

        service.deleteProposal(company, version, proposalType);

        org.mockito.Mockito.verify(session).remove("/Proposals/vanroey/v2/inbound/mappingproposal.xlsx");
        org.mockito.Mockito.verify(session).remove("/Proposals/vanroey/v2/inbound/proposal.json");
        org.mockito.Mockito.verify(session).rmdir("/Proposals/vanroey/v2/inbound");
        org.mockito.Mockito.verify(session).rmdir("/Proposals/vanroey/v2");
        org.mockito.Mockito.verify(session).rmdir("/Proposals/vanroey");
    }

    @Test
    @DisplayName("deleteProposal throws EntityNotFoundException when proposalType directory does not exist")
    void deleteProposal_proposalTypeNotFound_throwsEntityNotFound() {
        when(template.exists("/Proposals/vanroey")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v2")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v2/nonexisting")).thenReturn(false);
        when(template.list("/Proposals/vanroey/v2")).thenReturn(new SftpClient.DirEntry[0]);

        assertThrows(EntityNotFoundException.class, () ->
                service.deleteProposal("vanroey", "v2", "nonexisting"));
    }

    @Test
    @DisplayName("listProposals throws IllegalArgumentException when company exceeds 20 characters")
    void listProposals_companyExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.listProposals("123456789012345678901", "inbound"));
        assertEquals("Company parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("listProposals throws IllegalArgumentException when proposalType exceeds 20 characters")
    void listProposals_proposalTypeExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.listProposals("vanroey", "123456789012345678901"));
        assertEquals("Proposal type parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("getProposalFile throws IllegalArgumentException when company exceeds 20 characters")
    void getProposalFile_companyExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.getProposalFile("123456789012345678901", "v1", "inbound"));
        assertEquals("Company parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("getProposalFile throws IllegalArgumentException when proposalType exceeds 20 characters")
    void getProposalFile_proposalTypeExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.getProposalFile("vanroey", "v1", "123456789012345678901"));
        assertEquals("Proposal type parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("getProposalFileData throws IllegalArgumentException when company exceeds 20 characters")
    void getProposalFileData_companyExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.getProposalFileData("123456789012345678901", "v1", "inbound"));
        assertEquals("Company parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("getProposalFileData throws IllegalArgumentException when proposalType exceeds 20 characters")
    void getProposalFileData_proposalTypeExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.getProposalFileData("vanroey", "v1", "123456789012345678901"));
        assertEquals("Proposal type parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("overwriteProposalFile throws IllegalArgumentException when company exceeds 20 characters")
    void overwriteProposalFile_companyExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.overwriteProposalFile("123456789012345678901", "v1", "inbound", new byte[]{1, 2}, "test.xlsx"));
        assertEquals("Company parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("overwriteProposalFile throws IllegalArgumentException when proposalType exceeds 20 characters")
    void overwriteProposalFile_proposalTypeExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.overwriteProposalFile("vanroey", "v1", "123456789012345678901", new byte[]{1, 2}, "test.xlsx"));
        assertEquals("Proposal type parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("deleteProposal throws IllegalArgumentException when company exceeds 20 characters")
    void deleteProposal_companyExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.deleteProposal("123456789012345678901", "v1", "inbound"));
        assertEquals("Company parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("deleteProposal throws IllegalArgumentException when proposalType exceeds 20 characters")
    void deleteProposal_proposalTypeExceeds20Chars_throwsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                service.deleteProposal("vanroey", "v1", "123456789012345678901"));
        assertEquals("Proposal type parameter must not exceed 20 characters", ex.getMessage());
    }

    @Test
    @DisplayName("getProposalFile with uppercase proposalType matches case-insensitively and returns lowercase")
    void getProposalFile_uppercaseProposalType_returnsLowercase() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3/inbound")).thenReturn(true);

        String inboundPath = "/Proposals/VanRoey/v3/inbound";
        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("metadata.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "proposal_type": "INBOUND",
                  "filename": "mappingproposal.xlsx"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/metadata.json"), any(InputStreamCallback.class));

        byte[] fakeExcelBytes = "FAKE_EXCEL".getBytes(StandardCharsets.UTF_8);
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(fakeExcelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDetailsDto result = service.getProposalFile("VanRoey", "v3", "INBOUND");

        assertNotNull(result);
        assertEquals("inbound", result.proposalType());
    }

    @Test
    @DisplayName("getProposalFile resolves mixed-case SFTP directory case-insensitively and returns lowercase")
    void getProposalFile_mixedCaseServerDirectory_returnsLowercase() {
        when(template.exists("/Proposals/VanRoey")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3")).thenReturn(true);
        when(template.exists("/Proposals/VanRoey/v3/inbound")).thenReturn(false);

        SftpClient.DirEntry mixedCaseDir = createEntry("Inbound", true);
        when(template.list("/Proposals/VanRoey/v3")).thenReturn(new SftpClient.DirEntry[]{mixedCaseDir});

        String inboundPath = "/Proposals/VanRoey/v3/Inbound";
        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("metadata.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String metaJson = """
                {
                  "company": "VanRoey",
                  "version": "v3",
                  "proposal_type": "Inbound",
                  "filename": "mappingproposal.xlsx"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(metaJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/metadata.json"), any(InputStreamCallback.class));

        byte[] fakeExcelBytes = "FAKE_EXCEL".getBytes(StandardCharsets.UTF_8);
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(fakeExcelBytes)) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/mappingproposal.xlsx"), any(InputStreamCallback.class));

        ProposalFileDetailsDto result = service.getProposalFile("VanRoey", "v3", "inbound");

        assertNotNull(result);
        assertEquals("inbound", result.proposalType());
    }

    @Test
    @DisplayName("overwriteProposalFile with uppercase proposalType stores lowercase in metadata")
    void overwriteProposalFile_uppercaseProposalType_storesLowercaseInMetadata() throws Exception {
        when(template.exists("/Proposals/vanroey")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v3")).thenReturn(true);
        when(template.exists("/Proposals/vanroey/v3/inbound")).thenReturn(true);

        String inboundPath = "/Proposals/vanroey/v3/inbound";
        SftpClient.DirEntry excelEntry = createEntry("mappingproposal.xlsx", false);
        SftpClient.DirEntry metaEntry = createEntry("proposal.json", false);
        when(template.list(inboundPath)).thenReturn(new SftpClient.DirEntry[]{excelEntry, metaEntry});

        String initialJson = """
                {
                  "company": "vanroey",
                  "version": "v3",
                  "proposal_type": "INBOUND",
                  "status": "AI_GENERATING"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(initialJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(inboundPath + "/proposal.json"), any(InputStreamCallback.class));

        Session<SftpClient.DirEntry> session = org.mockito.Mockito.mock();
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());

        byte[] validExcel;
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            wb.createSheet("Sheet1");
            wb.write(baos);
            validExcel = baos.toByteArray();
        }

        ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", "INBOUND", validExcel, "new_name.xlsx");

        assertNotNull(details);
        assertEquals("inbound", details.proposalType());

        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        org.mockito.Mockito.verify(session).write(streamCaptor.capture(), eq(inboundPath + "/proposal.json"));

        List<InputStream> capturedStreams = streamCaptor.getAllValues();
        InputStream metaStream = capturedStreams.get(capturedStreams.size() - 1);
        String savedMeta = new String(metaStream.readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(savedMeta.contains("\"proposal_type\" : \"inbound\"") || savedMeta.contains("\"proposal_type\":\"inbound\""));
        assertTrue(savedMeta.contains("\"proposalType\" : \"inbound\"") || savedMeta.contains("\"proposalType\":\"inbound\""));
    }

    @Test
    @DisplayName("TC-188-01 listProposals returns latest version per proposalType across different versions for same company")
    void listProposals_returnsLatestVersionPerTypeAcrossDifferentVersions() throws Exception {
        when(template.exists("/Proposals")).thenReturn(true);
        when(template.list("/Proposals")).thenReturn(new SftpClient.DirEntry[]{createEntry("kelmont", true)});
        when(template.list("/Proposals/kelmont")).thenReturn(new SftpClient.DirEntry[]{
                createEntry("v1", true),
                createEntry("v2", true)
        });
        when(template.list("/Proposals/kelmont/v2")).thenReturn(new SftpClient.DirEntry[]{createEntry("outbound", true)});
        when(template.list("/Proposals/kelmont/v1")).thenReturn(new SftpClient.DirEntry[]{createEntry("inbound", true)});
        when(template.list("/Proposals/kelmont/v2/outbound")).thenReturn(new SftpClient.DirEntry[]{createEntry("proposal.json", false)});
        when(template.list("/Proposals/kelmont/v1/inbound")).thenReturn(new SftpClient.DirEntry[]{createEntry("proposal.json", false)});

        String outboundJson = """
                {
                  "customer": "Kelmont",
                  "company": "Kelmont",
                  "version": "v2",
                  "proposal_type": "outbound",
                  "uploaded_at": "2026-12-03T10:00:00+01:00",
                  "status": "READY_FOR_REVIEW"
                }
                """;
        String inboundJson = """
                {
                  "customer": "Kelmont",
                  "company": "Kelmont",
                  "version": "v1",
                  "proposal_type": "inbound",
                  "uploaded_at": "2026-12-03T11:00:00+01:00",
                  "status": "AI_GENERATING",
                  "ai_status": "RUNNING"
                }
                """;
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(outboundJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/kelmont/v2/outbound/proposal.json"), any(InputStreamCallback.class));
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(inboundJson.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq("/Proposals/kelmont/v1/inbound/proposal.json"), any(InputStreamCallback.class));

        List<CompanyProposalOverviewDto> result = service.listProposals(null);

        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(p -> "inbound".equals(p.proposalType()) && "v1".equals(p.latestVersion())));
        assertTrue(result.stream().anyMatch(p -> "outbound".equals(p.proposalType()) && "v2".equals(p.latestVersion())));
    }
}
