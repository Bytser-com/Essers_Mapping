package be.pxl.services.runtime.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.apache.sshd.common.SshException;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.RuntimeStorageException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SftpRuntimeInterfaceStorageTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-11-27T12:00:00Z");
    // Failure folder of order_1.xml at FIXED_NOW (12:00 UTC = 13:00 in Brussels)
    private static final String FAILURE_DIR = "/error/nouryon/outbound/order_1_2026-11-27_13-00-00";
    private static final long MAX_FILE_BYTES = 1_024L;

    private SftpRemoteFileTemplate template;
    private Session<SftpClient.DirEntry> session;
    private SftpRuntimeInterfaceStorage storage;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        template = mock(SftpRemoteFileTemplate.class);
        session = mock(Session.class);
        when(template.execute(any())).thenAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> callback = invocation.getArgument(0);
            try {
                return callback.doInSession(session);
            } catch (RuntimeException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException("Wrapped SFTP template error", ex);
            }
        });
        storage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("listReadyIncoming filters hidden, padded, symlinks, control chars, young files and sorts oldest first")
    void listReadyIncomingFiltersAndSortsFiles() throws Exception {
        when(session.list("/incoming")).thenReturn(new SftpClient.DirEntry[] {
                dirEntry("."), dirEntry(".."), dirEntry("../escape"), dirEntry(".hidden"),
                dirEntry("nouryon "), dirEntry("nouryon")
        });
        when(session.list("/incoming/nouryon")).thenReturn(new SftpClient.DirEntry[] {
                dirEntry("outbound")
        });
        when(session.list("/incoming/nouryon/outbound")).thenReturn(new SftpClient.DirEntry[] {
                fileEntry("order_new.xml", FIXED_NOW.minusSeconds(1)),
                fileEntry("order_2.xml", FIXED_NOW.minusSeconds(10)),
                fileEntry("order..1.XML", FIXED_NOW.minusSeconds(30)),
                fileEntry(" padded.xml", FIXED_NOW.minusSeconds(60)),
                fileEntry(".temp_upload.xml", FIXED_NOW.minusSeconds(60)),
                fileEntry("bad\nname.xml", FIXED_NOW.minusSeconds(60)),
                symlinkEntry("link.xml", FIXED_NOW.minusSeconds(60)),
                fileEntryWithoutMtime("nomtime.xml"),
                fileEntry("upload.xml.tmp", FIXED_NOW.minusSeconds(60)),
                fileEntry("already.xml.processing", FIXED_NOW.minusSeconds(60)),
                dirEntry("subdir")
        });

        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));

        assertEquals(2, ready.size());
        assertEquals("order..1.XML", ready.get(0).filename());
        assertEquals("nouryon", ready.get(0).customer());
        assertEquals("outbound", ready.get(0).messageType());
        assertEquals("/incoming/nouryon/outbound/order..1.XML", ready.get(0).remotePath());
        assertEquals("order_2.xml", ready.get(1).filename());
    }

    @Test
    @DisplayName("listReadyIncoming returns empty list when the incoming folder does not exist")
    void listReadyIncomingHandlesMissingRoot() throws Exception {
        when(session.list("/incoming")).thenThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file"));

        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));

        assertTrue(ready.isEmpty());
    }

    @Test
    @DisplayName("listReadyIncoming isolates one broken customer folder so other customers are still scanned")
    void listReadyIncomingIsolatesCustomerErrors() throws Exception {
        when(session.list("/incoming")).thenReturn(new SftpClient.DirEntry[] {
                dirEntry("broken-client"), dirEntry("nouryon")
        });
        when(session.list("/incoming/broken-client"))
                .thenThrow(new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Permission denied"));
        when(session.list("/incoming/nouryon")).thenReturn(new SftpClient.DirEntry[] { dirEntry("outbound") });
        when(session.list("/incoming/nouryon/outbound")).thenReturn(new SftpClient.DirEntry[] {
                fileEntry("order_1.xml", FIXED_NOW.minusSeconds(30))
        });

        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));

        assertEquals(1, ready.size());
        assertEquals("nouryon", ready.get(0).customer());
    }

    @Test
    @DisplayName("tryClaim embeds claim epochMillis and 6-char token without pod name and tolerates mkdir race")
    void tryClaimRenamesFileWithClaimTimestampAndToleratesMkdirRace() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(false, true);
        doThrow(new IOException("Directory already exists"))
                .when(session).mkdir("/processing/nouryon/outbound");

        Optional<ClaimedInterface> claimed = storage.tryClaim(candidate, "runtime-pod.1");

        assertTrue(claimed.isPresent());
        verify(session).mkdir("/processing/nouryon/outbound");
        ArgumentCaptor<String> targetCaptor = ArgumentCaptor.forClass(String.class);
        verify(session).rename(eq(candidate.remotePath()), targetCaptor.capture());
        String claimedPath = targetCaptor.getValue();
        String expectedPrefix = "/processing/nouryon/outbound/order_1.xml."
                + FIXED_NOW.toEpochMilli() + ".";
        assertTrue(claimedPath.startsWith(expectedPrefix), "Unexpected claimedPath: " + claimedPath);
        assertTrue(claimedPath.endsWith(".processing"));
        assertFalse(claimedPath.contains("runtime-pod"), "Pod name must not be embedded in claimedPath: " + claimedPath);
        String token = claimedPath.substring(expectedPrefix.length(), claimedPath.length() - ".processing".length());
        assertTrue(token.matches("[0-9a-f]{6}"), "Expected 6-char hex token, got: " + token);
        assertEquals(claimedPath, claimed.get().claimedPath());
    }

    @Test
    @DisplayName("tryClaim returns empty Optional when another pod already claimed the file (NO_SUCH_FILE)")
    void tryClaimReturnsEmptyWhenAlreadyClaimed() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file"))
                .when(session).rename(eq(candidate.remotePath()), anyString());

        Optional<ClaimedInterface> claimed = storage.tryClaim(candidate, "runtime-pod-2");

        assertTrue(claimed.isEmpty());
    }

    @Test
    @DisplayName("tryClaim throws RuntimeStorageException when parent directory is missing during mkdir")
    void tryClaimThrowsWhenParentDirectoryMissingDuringMkdir() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(false);
        doThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "Parent missing"))
                .when(session).mkdir("/processing/nouryon/outbound");

        assertThrows(RuntimeStorageException.class, () -> storage.tryClaim(candidate, "runtime-pod-1"));
    }

    @Test
    @DisplayName("tryClaim throws RuntimeStorageException on non-race SFTP errors")
    void tryClaimThrowsOnStorageFailure() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Permission denied"))
                .when(session).rename(eq(candidate.remotePath()), anyString());

        assertThrows(RuntimeStorageException.class, () -> storage.tryClaim(candidate, "runtime-pod-1"));
    }

    @Test
    @DisplayName("readBytes reads claimed XML payload completely in memory within size limit")
    void readBytesStreamsXmlInMemory() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] expected = "<DELVRY03><IDOC/></DELVRY03>".getBytes(StandardCharsets.UTF_8);
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(1);
            out.write(expected);
            return null;
        }).when(session).read(eq(claimed.claimedPath()), any(OutputStream.class));

        byte[] actual = storage.readBytes(claimed);

        assertArrayEquals(expected, actual);
    }

    @Test
    @DisplayName("readBytes rejects oversized payload upfront via SftpClient.stat() in zero downloaded bytes")
    void readBytesRejectsOversizedPayloadViaStat() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        SftpClient sftpClient = mock(SftpClient.class);
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setSize(MAX_FILE_BYTES + 100);
        when(session.getClientInstance()).thenReturn(sftpClient);
        when(sftpClient.stat(claimed.claimedPath())).thenReturn(attrs);

        assertThrows(InterfacePayloadTooLargeException.class, () -> storage.readBytes(claimed));
        verify(session, never()).read(anyString(), any(OutputStream.class));
    }

    @Test
    @DisplayName("readBytes throws InterfacePayloadTooLargeException when stream exceeds maxFileSizeBytes")
    void readBytesRejectsOversizedPayloadInStream() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] oversized = new byte[(int) MAX_FILE_BYTES + 1];
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(1);
            out.write(oversized);
            return null;
        }).when(session).read(eq(claimed.claimedPath()), any(OutputStream.class));

        assertThrows(InterfacePayloadTooLargeException.class, () -> storage.readBytes(claimed));
    }

    @Test
    @DisplayName("moveToProcessed adds the Belgian time and numbers the name instead of overwriting an existing file")
    void moveToProcessedHandlesCollisions() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/order_1_2026-11-27_13-00-00.xml")).thenReturn(true);

        storage.moveToProcessed(claimed);

        verify(session).rename(claimed.claimedPath(), "/processed/nouryon/outbound/order_1_2026-11-27_13-00-00_2.xml");
        verify(session, never()).rename(claimed.claimedPath(), "/processed/nouryon/outbound/order_1_2026-11-27_13-00-00.xml");
    }

    @Test
    @DisplayName("deliverConvertedToProcessed skips a second delivery of the same upload (e.g. after a crash) and only removes the claim")
    void deliverSkipsUploadThatWasAlreadyDelivered() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        String target = "/processed/nouryon/outbound/" + delivered("order_1.xml", converted);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists(target)).thenReturn(true);

        String delivered = storage.deliverConvertedToProcessed(claimed, converted);

        assertEquals(target, delivered);
        verify(session, never()).write(any(InputStream.class), anyString());
        verify(session, never()).rename(anyString(), anyString());
        verify(session).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliverConvertedToProcessed treats a refused rename onto its own name as already delivered and removes its temp file")
    void deliverTreatsRefusedRenameAsAlreadyDelivered() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        String target = "/processed/nouryon/outbound/" + delivered("order_1.xml", converted);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists(target)).thenReturn(false);
        doThrow(new SftpException(SftpConstants.SSH_FX_FILE_ALREADY_EXISTS, "File already exists"))
                .when(session).rename(anyString(), eq(target));

        String delivered = storage.deliverConvertedToProcessed(claimed, converted);

        assertEquals(target, delivered);
        verify(session).remove(org.mockito.ArgumentMatchers.argThat(path -> path.endsWith(".converted.tmp")));
        verify(session).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliveryName depends only on the upload: same file and content give the same name, other content another")
    void deliveryNameIdentifiesTheUpload() {
        byte[] first = "<SHP id=\"1\"/>".getBytes(StandardCharsets.UTF_8);
        byte[] second = "<SHP id=\"2\"/>".getBytes(StandardCharsets.UTF_8);

        String name = SftpInterfacePathSupport.deliveryName("interface.xml", FIXED_NOW, first);

        assertTrue(name.matches("interface_2026-11-27_13-00-00_[0-9a-f]{6}\\.xml"), name);
        assertEquals(name, SftpInterfacePathSupport.deliveryName("interface.xml", FIXED_NOW, first.clone()));
        assertFalse(name.equals(SftpInterfacePathSupport.deliveryName("interface.xml", FIXED_NOW, second)));
    }

    @Test
    @DisplayName("moveToError moves claimed file into its own dated error/ folder with the sanitized reason next to it")
    void moveToErrorMovesFileAndWritesSanitizedReason() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        when(session.exists("/error/nouryon/outbound")).thenReturn(false);
        when(session.exists(FAILURE_DIR)).thenReturn(false);

        ByteArrayOutputStream capturedNote = new ByteArrayOutputStream();
        doAnswer(invocation -> {
            InputStream in = invocation.getArgument(0);
            in.transferTo(capturedNote);
            return null;
        }).when(session).write(any(InputStream.class), eq(FAILURE_DIR + "/order_1.xml.error.txt"));

        storage.moveToError(claimed, "Invalid XML payload\nline2\r\nline3");

        verify(session).mkdir("/error/nouryon/outbound");
        verify(session).mkdir(FAILURE_DIR);
        verify(session).rename(claimed.claimedPath(), FAILURE_DIR + "/order_1.xml");
        String note = capturedNote.toString(StandardCharsets.UTF_8);
        assertTrue(note.contains("customer=nouryon\n"));
        assertTrue(note.contains("reason=Invalid XML payload line2  line3\n"));
    }

    @Test
    @DisplayName("moveToError numbers the folder when the same file failed in the same second")
    void moveToErrorNumbersFolderWhenNameIsTaken() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        when(session.exists("/error/nouryon/outbound")).thenReturn(true);
        when(session.exists(FAILURE_DIR)).thenReturn(true);

        storage.moveToError(claimed, "Invalid XML");

        verify(session, never()).mkdir(FAILURE_DIR);
        verify(session).mkdir(FAILURE_DIR + "_2");
        verify(session).rename(claimed.claimedPath(), FAILURE_DIR + "_2/order_1.xml");
    }

    @Test
    @DisplayName("moveToError succeeds even when writing companion .error.txt fails after rename")
    void moveToErrorToleratesCompanionNoteWriteFailure() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        when(session.exists("/error/nouryon/outbound")).thenReturn(true);
        when(session.exists(FAILURE_DIR)).thenReturn(false);
        doThrow(new IOException("Quota exceeded"))
                .when(session).write(any(InputStream.class), eq(FAILURE_DIR + "/order_1.xml.error.txt"));

        storage.moveToError(claimed, "Invalid XML");

        verify(session).rename(claimed.claimedPath(), FAILURE_DIR + "/order_1.xml");
    }

    @Test
    @DisplayName("failureFolderName is the file name without extension plus the Belgian time, without ':'")
    void failureFolderNameUsesNameAndBelgianTime() {
        // 12:00 UTC is 13:00 in Brussels in winter, 14:00 in summer
        assertEquals("order_1_2026-11-27_13-00-00",
                SftpRuntimeInterfaceStorage.failureFolderName("order_1.xml", FIXED_NOW));
        assertEquals("order..1_2026-07-01_14-00-00",
                SftpRuntimeInterfaceStorage.failureFolderName("order..1.XML", Instant.parse("2026-07-01T12:00:00Z")));
        assertEquals("noext_2026-11-27_13-00-00",
                SftpRuntimeInterfaceStorage.failureFolderName("noext", FIXED_NOW));
    }

    @Test
    @DisplayName("Verified directories are cached across claims/moves and recreated automatically if removed externally")
    void verifiedDirectoryCacheSkipsRedundantExistsAndRecoversWhenDeleted() throws Exception {
        IncomingInterface f1 = sampleIncoming();
        IncomingInterface f2 = new IncomingInterface(
                "nouryon", "outbound", "order_2.xml", "/incoming/nouryon/outbound/order_2.xml", FIXED_NOW.minusSeconds(30)
        );
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/order_1_2026-11-27_13-00-00.xml")).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/order_2_2026-11-27_13-00-00.xml")).thenReturn(false);

        ClaimedInterface c1 = storage.tryClaim(f1, "pod-1").orElseThrow();
        ClaimedInterface c2 = storage.tryClaim(f2, "pod-1").orElseThrow();
        storage.moveToProcessed(c1);
        storage.moveToProcessed(c2);

        verify(session, times(1)).exists("/processing/nouryon/outbound");
        verify(session, times(1)).exists("/processed/nouryon/outbound");

        // Simulate processed/ being removed externally while still cached: rename returns NO_SUCH_FILE once, then succeeds
        ClaimedInterface c3 = new ClaimedInterface(
                "nouryon", "outbound", "order_3.xml", "/processing/nouryon/outbound/order_3.xml.claim.processing"
        );
        when(session.exists("/processed/nouryon/outbound")).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/order_3_2026-11-27_13-00-00.xml")).thenReturn(false);
        doThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file"))
                .doNothing()
                .when(session).rename(c3.claimedPath(), "/processed/nouryon/outbound/order_3_2026-11-27_13-00-00.xml");

        storage.moveToProcessed(c3);

        verify(session).mkdir("/processed/nouryon/outbound");
        verify(session, times(2)).rename(c3.claimedPath(), "/processed/nouryon/outbound/order_3_2026-11-27_13-00-00.xml");
    }

    @Test
    @DisplayName("recoverStaleClaims uses embedded claim timestamp and skips unsafe extracted filenames")
    void recoverStaleClaimsUsesClaimTimestampAndSkipsUnsafeNames() throws Exception {
        long staleClaimMs = FIXED_NOW.minus(Duration.ofMinutes(10)).toEpochMilli();
        long freshClaimMs = FIXED_NOW.minus(Duration.ofMinutes(1)).toEpochMilli();

        when(session.list("/processing")).thenReturn(new SftpClient.DirEntry[] { dirEntry("nouryon") });
        when(session.list("/processing/nouryon")).thenReturn(new SftpClient.DirEntry[] { dirEntry("outbound") });
        when(session.list("/processing/nouryon/outbound")).thenReturn(new SftpClient.DirEntry[] {
                // Current short format: stale claim timestamp (10m ago), even with fresh mtime -> MUST recover
                fileEntry("order_1.xml." + staleClaimMs + ".a1b2c3.processing", FIXED_NOW),
                // Current short format: fresh claim timestamp (1m ago), even with OLD upload mtime (30m ago) -> MUST NOT recover!
                fileEntry("order_2.xml." + freshClaimMs + ".e5f6a7.processing",
                        FIXED_NOW.minus(Duration.ofMinutes(30))),
                // Legacy format (with pod name): stale claim timestamp -> MUST also recover during rolling updates
                fileEntry("order_legacy.xml." + staleClaimMs + ".pod-dead.a1b2c3d4.processing", FIXED_NOW),
                // Extracted original filename has trailing space ("bad.xml ") -> MUST be skipped safely
                fileEntry("bad.xml ." + staleClaimMs + ".deadbe.processing", FIXED_NOW)
        });
        when(session.exists("/incoming/nouryon/outbound")).thenReturn(true);
        when(session.exists("/incoming/nouryon/outbound/order_1.xml")).thenReturn(false);
        when(session.exists("/incoming/nouryon/outbound/order_legacy.xml")).thenReturn(false);

        int recovered = storage.recoverStaleClaims(Duration.ofMinutes(5));

        assertEquals(2, recovered);
        verify(session).rename(
                "/processing/nouryon/outbound/order_1.xml." + staleClaimMs + ".a1b2c3.processing",
                "/incoming/nouryon/outbound/order_1.xml"
        );
        verify(session).rename(
                "/processing/nouryon/outbound/order_legacy.xml." + staleClaimMs + ".pod-dead.a1b2c3d4.processing",
                "/incoming/nouryon/outbound/order_legacy.xml"
        );
    }

    @Test
    @DisplayName("extractOriginalFilename ignores small numeric segments and parses short + legacy formats cleanly")
    void extractOriginalFilenameParsesFormatsSafely() {
        // Current short format: <filename>.<epochMs>.<6-char-token>.processing
        assertEquals(
                "order_1.xml",
                SftpInterfacePathSupport.extractOriginalFilename(
                        "order_1.xml.1764244800000.12ab34.processing")
        );
        assertEquals(
                "order..1.xml",
                SftpInterfacePathSupport.extractOriginalFilename(
                        "order..1.xml.1764244800000.12ab34.processing")
        );
        // Legacy format with pod name (rolling-upgrade compatibility)
        assertEquals(
                "order_1.xml",
                SftpInterfacePathSupport.extractOriginalFilename(
                        "order_1.xml.1764244800000.pod-xml-1.12ab34cd.processing")
        );
        // Small numbers like 2026 are NOT treated as 1970 epochMillis!
        assertEquals(
                "order.2026",
                SftpInterfacePathSupport.extractOriginalFilename("order.2026.pod-a.12345678.processing")
        );
        assertEquals(
                "ORDER.XML",
                SftpInterfacePathSupport.extractOriginalFilename("ORDER.XML.pod-b.99ff00aa.processing")
        );
        assertFalse(SftpInterfacePathSupport.isSafeSegment(".hidden.xml"));
        assertFalse(SftpInterfacePathSupport.isSafeSegment(" order.xml"));
        assertFalse(SftpInterfacePathSupport.isSafeSegment("order.xml "));
        assertTrue(SftpInterfacePathSupport.isSafeSegment("order..1.xml"));
    }

    @Test
    @DisplayName("listReadyIncoming streams via SftpClient.openDir/listDir, caps at maxScanEntries, and closes handle")
    void listReadyIncomingStreamsWithCapAndClosesHandle() throws Exception {
        SftpRuntimeInterfaceStorage cappedStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 2, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        SftpClient sftpClient = mock(SftpClient.class);
        SftpClient.CloseableHandle handle = mock(SftpClient.CloseableHandle.class);
        when(session.getClientInstance()).thenReturn(sftpClient);
        when(session.list("/incoming")).thenReturn(new SftpClient.DirEntry[] { dirEntry("nouryon") });
        when(session.list("/incoming/nouryon")).thenReturn(new SftpClient.DirEntry[] { dirEntry("inbound") });
        when(sftpClient.openDir("/incoming/nouryon/inbound")).thenReturn(handle);
        when(sftpClient.listDir(handle)).thenReturn(List.of(
                fileEntry("order_1.xml", FIXED_NOW.minusSeconds(30)),
                fileEntry("order_2.xml", FIXED_NOW.minusSeconds(25)),
                fileEntry("order_3.xml", FIXED_NOW.minusSeconds(20)),
                fileEntry("order_4.xml", FIXED_NOW.minusSeconds(15))
        ));

        List<IncomingInterface> ready = cappedStorage.listReadyIncoming(Duration.ofSeconds(3));

        assertEquals(2, ready.size());
        assertEquals(4, cappedStorage.lastObservedBacklogCount(),
                "Observed backlog count must include eligible files beyond maxScanEntries for KEDA/alerts");
        verify(handle).close();
    }

    @Test
    @DisplayName("listReadyIncoming distributes scan budget fairly across customers in round-robin order")
    void listReadyIncomingFairlySharesBudgetAcrossCustomers() throws Exception {
        SftpRuntimeInterfaceStorage cappedStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 4, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        when(session.list("/incoming")).thenReturn(new SftpClient.DirEntry[] {
                dirEntry("alpha"), dirEntry("beta")
        });
        when(session.list("/incoming/alpha")).thenReturn(new SftpClient.DirEntry[] { dirEntry("inbound") });
        when(session.list("/incoming/beta")).thenReturn(new SftpClient.DirEntry[] { dirEntry("inbound") });
        when(session.list("/incoming/alpha/inbound")).thenReturn(new SftpClient.DirEntry[] {
                fileEntry("a1.xml", FIXED_NOW.minusSeconds(60)),
                fileEntry("a2.xml", FIXED_NOW.minusSeconds(55)),
                fileEntry("a3.xml", FIXED_NOW.minusSeconds(50)),
                fileEntry("a4.xml", FIXED_NOW.minusSeconds(45))
        });
        when(session.list("/incoming/beta/inbound")).thenReturn(new SftpClient.DirEntry[] {
                fileEntry("b1.xml", FIXED_NOW.minusSeconds(40)),
                fileEntry("b2.xml", FIXED_NOW.minusSeconds(35))
        });

        List<IncomingInterface> ready = cappedStorage.listReadyIncoming(Duration.ofSeconds(3));

        assertEquals(4, ready.size());
        long alphaCount = ready.stream().filter(f -> f.customer().equals("alpha")).count();
        long betaCount = ready.stream().filter(f -> f.customer().equals("beta")).count();
        assertEquals(2L, alphaCount);
        assertEquals(2L, betaCount);
    }

    @Test
    @DisplayName("moveToProcessed partitions files into processed/YYYY-MM-DD when partitionProcessedByDate is enabled")
    void moveToProcessedPartitionsByUtcDateWhenEnabled() throws Exception {
        SftpRuntimeInterfaceStorage partitionedStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 500, true, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        ClaimedInterface claimed = sampleClaimed();
        when(session.exists("/processed/nouryon/outbound")).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/2026-11-27")).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/2026-11-27/order_1_2026-11-27_13-00-00.xml")).thenReturn(false);

        partitionedStorage.moveToProcessed(claimed);

        verify(session).mkdir("/processed/nouryon/outbound");
        verify(session).mkdir("/processed/nouryon/outbound/2026-11-27");
        verify(session).rename(claimed.claimedPath(), "/processed/nouryon/outbound/2026-11-27/order_1_2026-11-27_13-00-00.xml");
    }

    @Test
    @DisplayName("moveToProcessed deletes claimed file directly when ProcessedMode.DELETE is configured")
    void moveToProcessedDeletesClaimedFileInDeleteMode() throws Exception {
        SftpRuntimeInterfaceStorage deleteStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 500,
                be.pxl.services.runtime.config.RuntimeSftpProperties.ProcessedMode.DELETE,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        ClaimedInterface claimed = sampleClaimed();

        deleteStorage.moveToProcessed(claimed);

        verify(session).remove(claimed.claimedPath());
        verify(session, never()).rename(anyString(), anyString());
    }

    @Test
    @DisplayName("recoverStaleClaims streams processing/ via SftpClient.openDir/listDir with cap and closes handle")
    void recoverStaleClaimsStreamsWithCapAndClosesHandle() throws Exception {
        SftpRuntimeInterfaceStorage cappedStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 1, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        SftpClient sftpClient = mock(SftpClient.class);
        SftpClient.CloseableHandle handle = mock(SftpClient.CloseableHandle.class);
        long staleEpoch = FIXED_NOW.minusSeconds(600).toEpochMilli();
        when(session.getClientInstance()).thenReturn(sftpClient);
        when(session.list("/processing")).thenReturn(new SftpClient.DirEntry[] { dirEntry("nouryon") });
        when(session.list("/processing/nouryon")).thenReturn(new SftpClient.DirEntry[] { dirEntry("outbound") });
        when(session.exists("/incoming/nouryon/outbound")).thenReturn(true);
        when(sftpClient.openDir("/processing/nouryon/outbound")).thenReturn(handle);
        when(sftpClient.listDir(handle)).thenReturn(List.of(
                fileEntry("stale_1.xml." + staleEpoch + ".111111.processing", FIXED_NOW.minusSeconds(600)),
                fileEntry("stale_2.xml." + staleEpoch + ".222222.processing", FIXED_NOW.minusSeconds(600))
        ));

        int recovered = cappedStorage.recoverStaleClaims(Duration.ofMinutes(5));

        assertEquals(1, recovered);
        verify(handle).close();
    }

    @Test
    @DisplayName("deliverConvertedToProcessed writes temp file, atomically renames to processed/, and removes original claim")
    void deliverConvertedToProcessedWritesAtomicallyAndCleansUpClaimInFlatMode() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP_OBDLV_SAVE_REPLICA05/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);

        String delivered = storage.deliverConvertedToProcessed(claimed, converted);

        assertEquals("/processed/nouryon/outbound/" + delivered("order_1.xml", converted), delivered);
        verify(session).write(any(), org.mockito.ArgumentMatchers.argThat(
                path -> path.startsWith("/processing/nouryon/outbound/order_1.xml.")
                        && path.endsWith(".converted.tmp")));
        verify(session).rename(
                org.mockito.ArgumentMatchers.argThat(path -> path.endsWith(".converted.tmp")),
                eq("/processed/nouryon/outbound/" + delivered("order_1.xml", converted)));
        verify(session).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliverConvertedToProcessed respects DATE_PARTITIONED mode and falls back to flat processed/ in DELETE mode")
    void deliverConvertedToProcessedRespectsDatePartitionedAndProtectsDeleteMode() throws Exception {
        SftpRuntimeInterfaceStorage partitionedStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 500, true, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/2026-11-27")).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/2026-11-27/" + delivered("order_1.xml", converted))).thenReturn(false);

        String partitionedPath = partitionedStorage.deliverConvertedToProcessed(claimed, converted);

        assertEquals("/processed/nouryon/outbound/2026-11-27/" + delivered("order_1.xml", converted), partitionedPath);
        verify(session).mkdir("/processed/nouryon/outbound/2026-11-27");
        verify(session).remove(claimed.claimedPath());

        SftpRuntimeInterfaceStorage deleteStorage = new SftpRuntimeInterfaceStorage(
                template, "/", MAX_FILE_BYTES, 500,
                be.pxl.services.runtime.config.RuntimeSftpProperties.ProcessedMode.DELETE,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);

        String fallbackPath = deleteStorage.deliverConvertedToProcessed(claimed, converted);

        assertEquals("/processed/nouryon/outbound/" + delivered("order_1.xml", converted), fallbackPath);
    }

    @Test
    @DisplayName("deliverConvertedToProcessed validates inputs and cleans up temp file when atomic rename fails")
    void deliverConvertedToProcessedValidatesInputsAndCleansTempOnRenameFailure() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);

        assertThrows(NullPointerException.class, () -> storage.deliverConvertedToProcessed(null, converted));
        assertThrows(IllegalArgumentException.class, () -> storage.deliverConvertedToProcessed(claimed, null));
        assertThrows(IllegalArgumentException.class, () -> storage.deliverConvertedToProcessed(claimed, new byte[0]));
        ClaimedInterface unsafeClaim = new ClaimedInterface(
                "nouryon", "outbound", "../evil.xml", "/processing/nouryon/outbound/evil.xml.processing");
        assertThrows(IllegalArgumentException.class, () -> storage.deliverConvertedToProcessed(unsafeClaim, converted));

        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);
        doThrow(new IOException("rename failed")).when(session).rename(anyString(), anyString());

        assertThrows(RuntimeStorageException.class, () -> storage.deliverConvertedToProcessed(claimed, converted));
        verify(session).remove(org.mockito.ArgumentMatchers.argThat(path -> path.endsWith(".converted.tmp")));
        verify(session, never()).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliverConvertedToProcessed cleans up partial temp file immediately when write fails")
    void deliverConvertedToProcessedCleansPartialTempFileOnWriteFailure() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new IOException("Disk quota exceeded"))
                .when(session).write(any(InputStream.class), anyString());

        assertThrows(RuntimeStorageException.class, () -> storage.deliverConvertedToProcessed(claimed, converted));

        verify(session).remove(org.mockito.ArgumentMatchers.argThat(path -> path.endsWith(".converted.tmp")));
        verify(session, never()).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliverConvertedToProcessed preserves primary transport error when temp cleanup throws RuntimeException")
    void deliverConvertedToProcessedPreservesPrimaryTransportErrorWhenCleanupThrowsRuntimeException() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);

        // First attempt: rename fails with recoverable transport error and cleanup throws RuntimeException.
        // Second attempt (on fresh session): succeeds cleanly.
        doThrow(new SshException("SSH channel died mid-rename"))
                .doNothing()
                .when(session).rename(anyString(), eq("/processed/nouryon/outbound/" + delivered("order_1.xml", converted)));
        doThrow(new IllegalStateException("Session already closed"))
                .when(session).remove(org.mockito.ArgumentMatchers.argThat(path -> path.endsWith(".converted.tmp")));

        String delivered = storage.deliverConvertedToProcessed(claimed, converted);

        assertEquals("/processed/nouryon/outbound/" + delivered("order_1.xml", converted), delivered);
        verify(session, times(1)).dirty();
        verify(session, times(2)).rename(anyString(), eq("/processed/nouryon/outbound/" + delivered("order_1.xml", converted)));
        verify(session).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliverConvertedToProcessed succeeds without duplicate write when post-rename claim removal fails non-transitionally")
    void deliverConvertedToProcessedToleratesClaimRemovalFailureWithoutDuplicateWrite() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);
        doThrow(new IllegalStateException("Unexpected removal wrapper"))
                .when(session).remove(claimed.claimedPath());

        String delivered = storage.deliverConvertedToProcessed(claimed, converted);

        assertEquals("/processed/nouryon/outbound/" + delivered("order_1.xml", converted), delivered);
        verify(session, times(1)).write(any(InputStream.class), anyString());
        verify(session, times(1)).rename(anyString(), eq("/processed/nouryon/outbound/" + delivered("order_1.xml", converted)));
        verify(session, never()).dirty();
    }

    @Test
    @DisplayName("deliverConvertedToProcessed marks session dirty and retries claim removal on fresh session without duplicating write")
    void deliverConvertedToProcessedRetriesClaimRemovalOnTransportErrorWithoutDuplicateWrite() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);
        when(session.remove(claimed.claimedPath()))
                .thenThrow(new SshException("Connection reset after rename"))
                .thenReturn(true);

        String delivered = storage.deliverConvertedToProcessed(claimed, converted);

        assertEquals("/processed/nouryon/outbound/" + delivered("order_1.xml", converted), delivered);
        verify(session, times(1)).write(any(InputStream.class), anyString());
        verify(session, times(1)).rename(anyString(), eq("/processed/nouryon/outbound/" + delivered("order_1.xml", converted)));
        verify(session, times(1)).dirty();
        verify(session, times(2)).remove(claimed.claimedPath());
    }

    @Test
    @DisplayName("deliverConvertedToProcessed evicts stale processing/ cache and recreates directory on missing-file write error")
    void deliverConvertedToProcessedEvictsStaleProcessingDirCacheOnWrite() throws Exception {
        ClaimedInterface claimed1 = sampleClaimed();
        ClaimedInterface claimed2 = new ClaimedInterface(
                "nouryon", "outbound", "order_2.xml", "/processing/nouryon/outbound/order_2.xml." + FIXED_NOW.toEpochMilli() + ".654321.processing");
        byte[] converted = "<SHP/>".getBytes(StandardCharsets.UTF_8);

        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound")).thenReturn(true);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_1.xml", converted))).thenReturn(false);
        when(session.exists("/processed/nouryon/outbound/" + delivered("order_2.xml", converted))).thenReturn(false);

        // First delivery warms processing/ in verifiedDirectories cache
        storage.deliverConvertedToProcessed(claimed1, converted);

        // Second delivery: processing/ was removed externally -> write fails once with NO_SUCH_FILE, then succeeds
        when(session.exists("/processing/nouryon/outbound")).thenReturn(false);
        doThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file"))
                .doNothing()
                .when(session).write(any(InputStream.class),
                        org.mockito.ArgumentMatchers.argThat(path -> path.contains("order_2.xml.")));

        String delivered = storage.deliverConvertedToProcessed(claimed2, converted);

        assertEquals("/processed/nouryon/outbound/" + delivered("order_2.xml", converted), delivered);
        verify(session).mkdir("/processing/nouryon/outbound");
        verify(session, times(2)).write(any(InputStream.class),
                org.mockito.ArgumentMatchers.argThat(path -> path.contains("order_2.xml.")));
    }

    @Test
    @DisplayName("recoverStaleClaims removes stale orphaned .converted.tmp files while keeping fresh temp files")
    void recoverStaleClaimsRemovesStaleConvertedTempFiles() throws Exception {
        long staleEpoch = FIXED_NOW.minusSeconds(600).toEpochMilli();
        long freshEpoch = FIXED_NOW.minusSeconds(30).toEpochMilli();
        String staleTemp = "order_1.xml." + staleEpoch + ".111111.converted.tmp";
        String freshTemp = "order_2.xml." + freshEpoch + ".222222.converted.tmp";

        when(session.list("/processing")).thenReturn(new SftpClient.DirEntry[] { dirEntry("nouryon") });
        when(session.list("/processing/nouryon")).thenReturn(new SftpClient.DirEntry[] { dirEntry("outbound") });
        when(session.list("/processing/nouryon/outbound")).thenReturn(new SftpClient.DirEntry[] {
                fileEntry(staleTemp, FIXED_NOW.minusSeconds(600)),
                fileEntry(freshTemp, FIXED_NOW.minusSeconds(30))
        });

        int recovered = storage.recoverStaleClaims(Duration.ofMinutes(5));

        assertEquals(0, recovered);
        verify(session).remove("/processing/nouryon/outbound/" + staleTemp);
        verify(session, never()).remove("/processing/nouryon/outbound/" + freshTemp);
    }

    @Test
    @DisplayName("tryClaimAndRead renames and reads payload within a single SFTP session")
    void tryClaimAndReadExecutesRenameAndReadInSingleSession() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        byte[] expected = "<DELVRY03><IDOC/></DELVRY03>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(1);
            out.write(expected);
            return null;
        }).when(session).read(anyString(), any(OutputStream.class));

        ClaimReadResult result = storage.tryClaimAndRead(candidate, "runtime-pod-1");

        ClaimReadResult.Ready ready = assertInstanceOf(ClaimReadResult.Ready.class, result);
        assertArrayEquals(expected, ready.payload());
        assertTrue(ready.claimed().claimedPath().startsWith("/processing/nouryon/outbound/order_1.xml."));
        verify(template, times(1)).execute(any());
        verify(session).rename(eq(candidate.remotePath()), eq(ready.claimed().claimedPath()));
        verify(session).read(eq(ready.claimed().claimedPath()), any(OutputStream.class));
    }

    @Test
    @DisplayName("tryClaimAndRead returns AlreadyClaimed without reading when another pod won the rename")
    void tryClaimAndReadReturnsAlreadyClaimedOnRenameRace() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file"))
                .when(session).rename(eq(candidate.remotePath()), anyString());

        ClaimReadResult result = storage.tryClaimAndRead(candidate, "runtime-pod-2");

        assertInstanceOf(ClaimReadResult.AlreadyClaimed.class, result);
        verify(session, never()).read(anyString(), any(OutputStream.class));
    }

    @Test
    @DisplayName("tryClaimAndRead returns PayloadTooLarge with ClaimedInterface so poller can quarantine it")
    void tryClaimAndReadReturnsPayloadTooLargeWithClaimedHandle() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        SftpClient sftpClient = mock(SftpClient.class);
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setSize(MAX_FILE_BYTES + 100);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        when(session.getClientInstance()).thenReturn(sftpClient);
        when(sftpClient.stat(anyString())).thenReturn(attrs);

        ClaimReadResult result = storage.tryClaimAndRead(candidate, "runtime-pod-1");

        ClaimReadResult.PayloadTooLarge tooLarge = assertInstanceOf(ClaimReadResult.PayloadTooLarge.class, result);
        assertEquals("order_1.xml", tooLarge.claimed().filename());
        verify(session, never()).read(anyString(), any(OutputStream.class));
    }

    @Test
    @DisplayName("tryClaimAndRead retries read on a fresh session after transport drop without re-renaming")
    void tryClaimAndReadRetriesReadAfterTransportDropWithoutReRenaming() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        byte[] expected = "<order id=\"retry\"/>".getBytes(StandardCharsets.UTF_8);
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new SshException("Connection reset"))
                .doAnswer(invocation -> {
                    OutputStream out = invocation.getArgument(1);
                    out.write(expected);
                    return null;
                })
                .when(session).read(anyString(), any(OutputStream.class));

        ClaimReadResult result = storage.tryClaimAndRead(candidate, "runtime-pod-1");

        ClaimReadResult.Ready ready = assertInstanceOf(ClaimReadResult.Ready.class, result);
        assertArrayEquals(expected, ready.payload());
        verify(session, times(1)).rename(eq(candidate.remotePath()), eq(ready.claimed().claimedPath()));
        verify(session, times(2)).read(eq(ready.claimed().claimedPath()), any(OutputStream.class));
        verify(session, times(1)).dirty();
    }

    @Test
    @DisplayName("tryClaimAndRead returns TransientReadFailure when read fails after rename succeeded")
    void tryClaimAndReadReturnsTransientReadFailureAfterRename() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new SftpException(SftpConstants.SSH_FX_FAILURE, "Transient NFS error"))
                .when(session).read(anyString(), any(OutputStream.class));

        ClaimReadResult result = storage.tryClaimAndRead(candidate, "runtime-pod-1");

        ClaimReadResult.TransientReadFailure failure =
                assertInstanceOf(ClaimReadResult.TransientReadFailure.class, result);
        assertEquals("order_1.xml", failure.claimed().filename());
        assertTrue(failure.failure().getMessage().contains("Failed to read claimed interface"));
    }

    @Test
    @DisplayName("tryClaimAndRead throws RuntimeStorageException when rename fails before claim")
    void tryClaimAndReadThrowsWhenRenameFailsBeforeClaim() throws Exception {
        IncomingInterface candidate = sampleIncoming();
        when(session.exists("/processing/nouryon/outbound")).thenReturn(true);
        doThrow(new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Permission denied"))
                .when(session).rename(eq(candidate.remotePath()), anyString());

        assertThrows(RuntimeStorageException.class, () -> storage.tryClaimAndRead(candidate, "runtime-pod-1"));
    }

    private IncomingInterface sampleIncoming() {
        return new IncomingInterface(
                "nouryon",
                "outbound",
                "order_1.xml",
                "/incoming/nouryon/outbound/order_1.xml",
                FIXED_NOW.minusSeconds(30)
        );
    }

    // Name in processed/ of a converted delivery of a claim without upload time (the fixed clock is used)
    private static String delivered(String filename, byte[] content) {
        return SftpInterfacePathSupport.deliveryName(filename, FIXED_NOW, content);
    }

    private ClaimedInterface sampleClaimed() {
        return new ClaimedInterface(
                "nouryon",
                "outbound",
                "order_1.xml",
                "/processing/nouryon/outbound/order_1.xml."
                        + FIXED_NOW.toEpochMilli() + ".123456.processing"
        );
    }

    private SftpClient.DirEntry dirEntry(String name) {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
        attrs.setModifyTime(FileTime.from(FIXED_NOW));
        return new SftpClient.DirEntry(name, name, attrs);
    }

    private SftpClient.DirEntry fileEntry(String name, Instant modifiedAt) {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        attrs.setModifyTime(FileTime.from(modifiedAt));
        return new SftpClient.DirEntry(name, name, attrs);
    }

    private SftpClient.DirEntry fileEntryWithoutMtime(String name) {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        return new SftpClient.DirEntry(name, name, attrs);
    }

    private SftpClient.DirEntry symlinkEntry(String name, Instant modifiedAt) {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_SYMLINK);
        attrs.setPermissions(SftpConstants.S_IFLNK | 0777);
        attrs.setModifyTime(FileTime.from(modifiedAt));
        return new SftpClient.DirEntry(name, name, attrs);
    }
}
