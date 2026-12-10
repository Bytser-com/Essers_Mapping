package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.config.SftpProperties;
import be.essers.services.versioncontrol.domain.dto.ProposalFileDetailsDto;
import be.essers.services.versioncontrol.exception.EntityNotFoundException;
import be.essers.services.versioncontrol.exception.StorageException;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.integration.file.remote.InputStreamCallback;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Safety net for the refactor of SftpProposalStorageService (IT2627T06-301): uploading a new Excel,
 * deleting a proposal and reading timestamps, including the paths that were not tested yet.
 * These methods change data on SFTP, so their behaviour is pinned down before the code is split up.
 */
@ExtendWith(MockitoExtension.class)
class SftpProposalStorageServiceWriteTest {

    private static final String COMPANY = "/Proposals/vanroey";
    private static final String VERSION = "/Proposals/vanroey/v3";

    @Mock
    private SftpRemoteFileTemplate template;

    private Session<SftpClient.DirEntry> session;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private SftpProposalStorageService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        SftpProperties properties = new SftpProperties("localhost", 22, "sftpuser", "sftppass", null, null, "/Proposals", true);
        service = new SftpProposalStorageService(template, properties, objectMapper);
        session = mock(Session.class);
    }

    // --- helpers ---------------------------------------------------------------------------

    private static SftpClient.DirEntry file(String name) {
        return entry(name, false);
    }

    private static SftpClient.DirEntry folder(String name) {
        return entry(name, true);
    }

    private static SftpClient.DirEntry entry(String name, boolean isDir) {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(isDir ? SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY : SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        attrs.setModifyTime(FileTime.from(Instant.parse("2026-11-10T12:00:00Z")));
        return new SftpClient.DirEntry(name, name, attrs);
    }

    // The given folders exist on SFTP (exact name, so no case-insensitive lookup is needed)
    private void existing(String... paths) {
        for (String path : paths) {
            when(template.exists(path)).thenReturn(true);
        }
    }

    // The version folder has a metadata.json; lenient because other exists() calls come first
    private void versionHasMetadata() {
        lenient().when(template.exists(VERSION + "/metadata.json")).thenReturn(true);
    }

    private void fileContent(String path, String content) {
        doAnswer(invocation -> {
            InputStreamCallback callback = invocation.getArgument(1);
            try (InputStream in = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8))) {
                callback.doWithInputStream(in);
            }
            return true;
        }).when(template).get(eq(path), any(InputStreamCallback.class));
    }

    // template.execute runs its callback on the mocked SFTP session
    private void runOnSession() {
        doAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> action = invocation.getArgument(0);
            return action.doInSession(session);
        }).when(template).execute(any());
    }

    private static byte[] excel() throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            workbook.createSheet("Mapping Proposal");
            workbook.write(out);
            return out.toByteArray();
        }
    }

    // Content of the last write to the given path on the session
    private JsonNode writtenJson(String path) throws IOException {
        ArgumentCaptor<InputStream> captor = ArgumentCaptor.forClass(InputStream.class);
        verify(session, atLeastOnce()).write(captor.capture(), eq(path));
        return objectMapper.readTree(captor.getValue().readAllBytes());
    }

    // --- uploading an adjusted Excel --------------------------------------------------------

    @Nested
    @DisplayName("overwriteProposalFile")
    class Overwrite {

        @Test
        @DisplayName("rejects empty content before touching SFTP")
        void emptyContent_isRejected() {
            assertThrows(IllegalArgumentException.class,
                    () -> service.overwriteProposalFile("vanroey", "v3", null, "a.xlsx"));
            assertThrows(IllegalArgumentException.class,
                    () -> service.overwriteProposalFile("vanroey", "v3", new byte[0], "a.xlsx"));
            verifyNoInteractions(template);
        }

        @Test
        @DisplayName("throws EntityNotFoundException for an unknown version")
        void unknownVersion_isNotFound() throws IOException {
            byte[] content = excel();
            existing(COMPANY);
            when(template.list(COMPANY)).thenReturn(new SftpClient.DirEntry[]{folder("v3")});

            assertThrows(EntityNotFoundException.class,
                    () -> service.overwriteProposalFile("vanroey", "v9", content, "a.xlsx"));
        }

        @Test
        @DisplayName("throws EntityNotFoundException when the proposal folder is empty")
        void emptyFolder_isNotFound() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[0]);

            EntityNotFoundException error = assertThrows(EntityNotFoundException.class,
                    () -> service.overwriteProposalFile("vanroey", "v3", content, "a.xlsx"));
            assertTrue(error.getMessage().contains("No files found"));
        }

        @Test
        @DisplayName("without an existing Excel the uploaded filename is used")
        void noExistingExcel_usesUploadedFilename() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("metadata.json")});
            fileContent(VERSION + "/metadata.json", "{\"customer\": \"Van Roey\", \"status\": \"READY_FOR_REVIEW\"}");
            runOnSession();

            ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", content, "Nieuw.xlsx");

            assertEquals("Nieuw.xlsx", details.filename());
            verify(session).write(any(InputStream.class), eq(VERSION + "/Nieuw.xlsx"));
            JsonNode meta = writtenJson(VERSION + "/metadata.json");
            assertEquals("Nieuw.xlsx", meta.get("filename").asString());
            assertEquals("Van Roey", meta.get("customer").asString()); // existing fields are kept
        }

        @Test
        @DisplayName("without an existing Excel or filename the default name is used")
        void noExistingExcelOrName_usesDefaultName() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("metadata.json")});
            fileContent(VERSION + "/metadata.json", "{\"status\": \"READY_FOR_REVIEW\"}");
            runOnSession();

            ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", content, "  ");

            assertEquals("mappingproposal.xlsx", details.filename());
        }

        @Test
        @DisplayName("without metadata a new metadata.json is written with company, version and upload time")
        void missingMetadata_createsMetadataJson() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("oud.xlsx")});
            runOnSession();

            ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", content, "nieuw.xlsx");

            assertEquals("oud.xlsx", details.filename()); // the existing Excel is overwritten
            assertNotNull(details.createdDate());
            JsonNode meta = writtenJson(VERSION + "/metadata.json");
            assertEquals("In review", meta.get("status").asString());
            assertEquals("vanroey", meta.get("company").asString());
            assertEquals("vanroey", meta.get("customer").asString());
            assertEquals("v3", meta.get("version").asString());
            assertTrue(meta.has("createdDate"));
            assertTrue(meta.has("uploaded_at"));
        }

        @Test
        @DisplayName("unreadable or non-object metadata is replaced by new metadata")
        void invalidMetadata_isRecreated() throws IOException {
            for (String invalid : List.of("not json", "[1, 2]")) {
                reset(template, session);
                byte[] content = excel();
                existing(COMPANY, VERSION);
                when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx"), file("metadata.json")});
                fileContent(VERSION + "/metadata.json", invalid);
                runOnSession();

                service.overwriteProposalFile("vanroey", "v3", content, null);

                JsonNode meta = writtenJson(VERSION + "/metadata.json");
                assertEquals("In review", meta.get("status").asString(), invalid);
                assertEquals("vanroey", meta.get("company").asString(), invalid);
            }
        }

        @Test
        @DisplayName("existing customer and upload time are kept")
        void existingCustomerAndUploadTime_areKept() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx"), file("metadata.json")});
            fileContent(VERSION + "/metadata.json",
                    "{\"customer\": \"Van Roey\", \"uploaded_at\": \"2026-11-01T10:00:00Z\", \"version\": \"v3\"}");
            runOnSession();

            service.overwriteProposalFile("vanroey", "v3", content, null);

            JsonNode meta = writtenJson(VERSION + "/metadata.json");
            assertEquals("Van Roey", meta.get("customer").asString());
            assertFalse(meta.has("company"));
            assertEquals("2026-11-01T10:00:00Z", meta.get("uploaded_at").asString());
            assertFalse(meta.has("createdDate"));
        }

        @Test
        @DisplayName("without a proposal type the first type folder of the version is used")
        void noProposalType_usesFirstTypeFolder() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{folder("."), folder("inbound")});
            when(template.list(VERSION + "/inbound")).thenReturn(
                    new SftpClient.DirEntry[]{file("x.xlsx"), file("metadata.json")});
            fileContent(VERSION + "/inbound/metadata.json", "{\"status\": \"READY_FOR_REVIEW\"}");
            runOnSession();

            ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", content, null);

            assertEquals(VERSION + "/inbound/x.xlsx", details.fullPath());
            assertEquals("inbound", writtenJson(VERSION + "/inbound/metadata.json").get("proposal_type").asString());
        }

        @Test
        @DisplayName("a proposal type without its own folder uses the version folder when it has metadata")
        void proposalTypeWithoutFolder_usesVersionFolderWithMetadata() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            versionHasMetadata();
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx"), file("metadata.json")});
            fileContent(VERSION + "/metadata.json", "{\"status\": \"READY_FOR_REVIEW\"}");
            runOnSession();

            ProposalFileDetailsDto details = service.overwriteProposalFile("vanroey", "v3", "Outbound", content, null);

            assertEquals(VERSION + "/x.xlsx", details.fullPath());
            assertEquals("outbound", writtenJson(VERSION + "/metadata.json").get("proposalType").asString());
        }

        @Test
        @DisplayName("an unknown proposal type without metadata in the version is not found")
        void unknownProposalType_isNotFound() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[0]);

            assertThrows(EntityNotFoundException.class,
                    () -> service.overwriteProposalFile("vanroey", "v3", "outbound", content, null));
        }

        @Test
        @DisplayName("a failing SFTP write becomes a StorageException")
        void writeFails_throwsStorageException() throws IOException {
            byte[] content = excel();
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx")});
            when(template.execute(any())).thenThrow(new IllegalStateException("SFTP down"));

            StorageException error = assertThrows(StorageException.class,
                    () -> service.overwriteProposalFile("vanroey", "v3", content, null));
            assertTrue(error.getMessage().contains("SFTP down"));
        }
    }

    // --- deleting a proposal ----------------------------------------------------------------

    @Nested
    @DisplayName("deleteProposal")
    class Delete {

        @Test
        @DisplayName("deletes nested folders depth-first and keeps the company when other versions remain")
        void nestedFolders_areDeletedRecursively() throws IOException {
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{
                    folder("."), file("x.xlsx"), folder("archief")});
            when(session.list(VERSION + "/archief")).thenReturn(new SftpClient.DirEntry[]{
                    folder(".."), file("oud.xlsx"), folder("diep")});
            when(session.list(VERSION + "/archief/diep")).thenReturn(new SftpClient.DirEntry[]{file("x.json")});
            when(template.list(COMPANY)).thenReturn(new SftpClient.DirEntry[]{folder("v1")});
            runOnSession();

            service.deleteProposal("vanroey", "v3");

            InOrder order = inOrder(session);
            order.verify(session).remove(VERSION + "/x.xlsx");
            order.verify(session).remove(VERSION + "/archief/oud.xlsx");
            order.verify(session).remove(VERSION + "/archief/diep/x.json");
            order.verify(session).rmdir(VERSION + "/archief/diep");
            order.verify(session).rmdir(VERSION + "/archief");
            order.verify(session).rmdir(VERSION);
            verify(session, never()).rmdir(COMPANY);
        }

        @Test
        @DisplayName("removes the company folder when it is empty afterwards")
        void emptyCompany_isRemoved() throws IOException {
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx")});
            when(template.list(COMPANY)).thenReturn(new SftpClient.DirEntry[]{folder("."), folder("..")});
            runOnSession();

            service.deleteProposal("vanroey", "v3");

            verify(session).rmdir(COMPANY);
        }

        @Test
        @DisplayName("a company folder that cannot be removed does not make the delete fail")
        void companyRemovalFails_deleteStillSucceeds() throws IOException {
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx")});
            when(template.list(COMPANY)).thenReturn(null);
            lenient().doThrow(new IOException("not empty")).when(session).rmdir(COMPANY);
            runOnSession();

            assertDoesNotThrow(() -> service.deleteProposal("vanroey", "v3"));
            verify(session).rmdir(VERSION);
        }

        @Test
        @DisplayName("deleting one type keeps the version when another type remains")
        void typeDelete_keepsVersionWithOtherTypes() throws IOException {
            existing(COMPANY, VERSION, VERSION + "/inbound");
            when(template.list(VERSION + "/inbound")).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx")});
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{folder("."), folder("outbound")});
            when(template.list(COMPANY)).thenReturn(new SftpClient.DirEntry[]{folder("v3")});
            runOnSession();

            service.deleteProposal("vanroey", "v3", "inbound");

            verify(session).remove(VERSION + "/inbound/x.xlsx");
            verify(session).rmdir(VERSION + "/inbound");
            verify(session, never()).rmdir(VERSION);
            verify(session, never()).rmdir(COMPANY);
        }

        @Test
        @DisplayName("deleting the last type removes the empty version, also when that removal fails")
        void typeDelete_removesEmptyVersion() throws IOException {
            existing(COMPANY, VERSION, VERSION + "/inbound");
            when(template.list(VERSION + "/inbound")).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx")});
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{folder(".")});
            lenient().doThrow(new IOException("busy")).when(session).rmdir(VERSION);
            when(template.list(COMPANY)).thenReturn(new SftpClient.DirEntry[0]);
            runOnSession();

            assertDoesNotThrow(() -> service.deleteProposal("vanroey", "v3", "inbound"));

            verify(session).rmdir(VERSION);
            verify(session).rmdir(COMPANY);
        }

        @Test
        @DisplayName("a proposal type without its own folder deletes the version folder when it has metadata")
        void proposalTypeWithoutFolder_deletesVersionWithMetadata() throws IOException {
            existing(COMPANY, VERSION);
            versionHasMetadata();
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx"), file("metadata.json")});
            when(template.list(COMPANY)).thenReturn(new SftpClient.DirEntry[]{folder("v1")});
            runOnSession();

            service.deleteProposal("vanroey", "v3", "inbound");

            verify(session).remove(VERSION + "/x.xlsx");
            verify(session).remove(VERSION + "/metadata.json");
            verify(session).rmdir(VERSION);
        }

        @Test
        @DisplayName("an unknown proposal type without metadata in the version is not found")
        void unknownProposalType_isNotFound() {
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[0]);

            assertThrows(EntityNotFoundException.class, () -> service.deleteProposal("vanroey", "v3", "inbound"));
            verify(template, never()).execute(any());
        }

        @Test
        @DisplayName("a failing SFTP delete becomes a StorageException")
        void deleteFails_throwsStorageException() {
            existing(COMPANY, VERSION);
            when(template.list(VERSION)).thenReturn(new SftpClient.DirEntry[]{file("x.xlsx")});
            when(template.execute(any())).thenThrow(new IllegalStateException("SFTP down"));

            StorageException error = assertThrows(StorageException.class,
                    () -> service.deleteProposal("vanroey", "v3"));
            assertTrue(error.getMessage().contains("SFTP down"));
        }
    }

    // --- timestamps -------------------------------------------------------------------------

    @Nested
    @DisplayName("parseDateAndTime")
    class DateAndTime {

        @Test
        @DisplayName("splits ISO 8601 times with and without timezone")
        void isoTimes() {
            assertArrayEquals(new String[]{"2026-10-22", "14:05:00"},
                    SftpProposalStorageService.parseDateAndTime("2026-10-22T14:05:00+02:00"));
            assertArrayEquals(new String[]{"2026-10-22", "14:05:00"},
                    SftpProposalStorageService.parseDateAndTime(" 2026-10-22T14:05:00 "));
            assertArrayEquals(new String[]{"2026-10-22", "14:05:00"},
                    SftpProposalStorageService.parseDateAndTime("2026-10-22T14:05"));
            assertArrayEquals(new String[]{"2026-10-22", "14:05:07"},
                    SftpProposalStorageService.parseDateAndTime("2026-10-22T14:05:07.123Z"));
        }

        @Test
        @DisplayName("falls back to splitting other text on T or a space")
        void otherText() {
            assertArrayEquals(new String[]{"2026-10-22", "14h05"},
                    SftpProposalStorageService.parseDateAndTime("2026-10-22T14h05+02:00"));
            assertArrayEquals(new String[]{"2026-10-22", "14h05min"},
                    SftpProposalStorageService.parseDateAndTime("2026-10-22T14h05min00sZ"));
            assertArrayEquals(new String[]{"2026-10-22", null},
                    SftpProposalStorageService.parseDateAndTime("2026-10-22T"));
            assertArrayEquals(new String[]{"22/10/2026", "14:05"},
                    SftpProposalStorageService.parseDateAndTime("22/10/2026 14:05"));
            assertArrayEquals(new String[]{"22/10/2026", null},
                    SftpProposalStorageService.parseDateAndTime("22/10/2026"));
        }

        @Test
        @DisplayName("returns two nulls for an empty value")
        void emptyValue() {
            assertArrayEquals(new String[]{null, null}, SftpProposalStorageService.parseDateAndTime(null));
            assertArrayEquals(new String[]{null, null}, SftpProposalStorageService.parseDateAndTime("  "));
        }
    }
}
