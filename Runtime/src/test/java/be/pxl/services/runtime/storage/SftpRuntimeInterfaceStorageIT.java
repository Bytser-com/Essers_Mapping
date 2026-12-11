package be.pxl.services.runtime.storage;

import be.pxl.services.runtime.TimestampedFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.server.SftpFileSystemAccessor;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.apache.sshd.sftp.server.SftpSubsystemProxy;
import app.getxray.xray.junit.customjunitxml.annotations.XrayTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.integration.file.remote.session.CachingSessionFactory;
import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

import be.pxl.services.runtime.config.RuntimeSftpProperties.ProcessedMode;
import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real end-to-end SFTP integration test against an embedded Apache MINA SSHD server.
 * Proves real POSIX SFTP rename atomicity, no-overwrite safety on collisions, claim-timestamp
 * stale recovery (immune to POSIX mtime preservation), upfront stat() size limits, and clean teardown.
 */
class SftpRuntimeInterfaceStorageIT {

    private static final String SFTP_USER = "runtime-it-user";
    private static final long MAX_FILE_BYTES = 512L;

    @TempDir
    Path tempDir;

    private Path sftpHome;
    private Path hostKeyPath;
    private String ephemeralPass;
    private SshServer sshServer;
    private DefaultSftpSessionFactory delegateFactory;
    private CachingSessionFactory<SftpClient.DirEntry> cachingFactory;
    private MutableClock testClock;
    private SftpRuntimeInterfaceStorage storage;

    @BeforeEach
    void setUp() throws Exception {
        sftpHome = Files.createDirectories(tempDir.resolve("sftp-home"));
        hostKeyPath = tempDir.resolve("hostkey.ser");
        ephemeralPass = UUID.randomUUID().toString();

        sshServer = startSshServer(0);

        delegateFactory = new DefaultSftpSessionFactory(false);
        delegateFactory.setHost("127.0.0.1");
        delegateFactory.setPort(sshServer.getPort());
        delegateFactory.setUser(SFTP_USER);
        delegateFactory.setPassword(ephemeralPass);
        delegateFactory.setTimeout(5_000);
        delegateFactory.setAllowUnknownKeys(true);

        cachingFactory = new CachingSessionFactory<>(delegateFactory, 4);
        cachingFactory.setTestSession(false);

        testClock = new MutableClock(Instant.now());
        storage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, testClock);
    }

    private SshServer startSshServer(int port) throws Exception {
        SshServer server = SshServer.setUpDefaultServer();
        server.setPort(port);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(hostKeyPath));
        server.setPasswordAuthenticator((username, password, session) ->
                SFTP_USER.equals(username) && ephemeralPass.equals(password));
        SftpSubsystemFactory sftpFactory = new SftpSubsystemFactory.Builder()
                .withFileSystemAccessor(atomicNoOverwriteFileSystemAccessor())
                .build();
        server.setSubsystemFactories(List.of(sftpFactory));
        server.setFileSystemFactory(new VirtualFileSystemFactory(sftpHome));
        server.start();
        return server;
    }

    /**
     * Enforces atomic no-overwrite rename semantics on the embedded Apache MINA SSHD server,
     * matching OpenSSH {@code sftp-server} (which uses atomic POSIX {@code link(2)+unlink(2)}).
     * MINA's default implementation checks {@code Files.exists} and then calls {@code Files.move}
     * without synchronization, which can silently overwrite under concurrent Linux renames.
     */
    private static SftpFileSystemAccessor atomicNoOverwriteFileSystemAccessor() {
        ReentrantLock renameLock = new ReentrantLock();
        return new SftpFileSystemAccessor() {
            @Override
            public void renameFile(
                    SftpSubsystemProxy subsystem,
                    Path oldPath,
                    Path newPath,
                    Collection<CopyOption> opts
            ) throws IOException {
                renameLock.lock();
                try {
                    if (!opts.contains(StandardCopyOption.REPLACE_EXISTING)
                            && Files.exists(newPath, LinkOption.NOFOLLOW_LINKS)) {
                        throw new FileAlreadyExistsException(newPath.toString());
                    }
                    SftpFileSystemAccessor.super.renameFile(subsystem, oldPath, newPath, opts);
                } finally {
                    renameLock.unlock();
                }
            }
        };
    }

    @AfterEach
    void tearDown() throws Exception {
        if (cachingFactory != null) {
            cachingFactory.destroy();
        }
        if (delegateFactory != null) {
            delegateFactory.destroy();
        }
        if (sshServer != null) {
            sshServer.stop(true);
        }
    }

    @Test
    @DisplayName("Real POSIX SFTP rename keeps old upload mtime, yet claim-timestamp prevents premature stale recovery")
    void realPosixRenameDoesNotCausePrematureStaleRecovery() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Path backlogFile = incomingDir.resolve("backlog_order.xml");
        byte[] payload = "<DELVRY03><IDOC>backlog</IDOC></DELVRY03>".getBytes(StandardCharsets.UTF_8);
        Files.write(backlogFile, payload);
        Files.setLastModifiedTime(backlogFile, FileTime.from(testClock.instant().minus(Duration.ofMinutes(10))));

        Path hiddenFile = incomingDir.resolve(".uploading.xml");
        Files.writeString(hiddenFile, "<tmp/>");
        Files.setLastModifiedTime(hiddenFile, FileTime.from(testClock.instant().minus(Duration.ofMinutes(10))));

        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));
        assertEquals(1, ready.size());
        assertEquals("backlog_order.xml", ready.get(0).filename());

        Optional<ClaimedInterface> podAClaim = storage.tryClaim(ready.get(0), "pod-a");
        assertTrue(podAClaim.isPresent());
        assertFalse(podAClaim.get().claimedPath().contains("pod-a"),
                "Claimed filename should omit pod name: " + podAClaim.get().claimedPath());
        assertTrue(storage.tryClaim(ready.get(0), "pod-b").isEmpty());
        assertArrayEquals(payload, storage.readBytes(podAClaim.get()));

        // 1s later: old upload mtime must NOT cause stale recovery
        testClock.advance(Duration.ofSeconds(1));
        assertEquals(0, storage.recoverStaleClaims(Duration.ofMinutes(5)));
        assertFalse(Files.exists(backlogFile));

        // Simulate customer uploading a brand-new order with the SAME filename while Pod A is stale!
        String newCustomerOrder = "<DELVRY03><IDOC>brand-new-order</IDOC></DELVRY03>";
        Files.writeString(backlogFile, newCustomerOrder);

        // 6m later: stale recovery must NOT overwrite the new customer upload; it must use a collision-free name!
        testClock.advance(Duration.ofMinutes(6));
        assertEquals(1, storage.recoverStaleClaims(Duration.ofMinutes(5)));
        assertEquals(newCustomerOrder, Files.readString(backlogFile),
                "New customer upload in incoming/ must never be overwritten by stale recovery");
        try (var files = Files.list(incomingDir)) {
            long xmlCount = files.filter(p -> p.getFileName().toString().startsWith("backlog_order")).count();
            assertEquals(2L, xmlCount, "Both new upload and recovered stale claim must exist in incoming/");
        }
    }

    @Test
    @DisplayName("Real SFTP storage enforces maxFileSizeBytes, moves processed without overwrite, and writes error notes")
    void realSftpTransitionsAndSizeLimitWorkEndToEnd() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Path okFile = incomingDir.resolve("order_ok.xml");
        Path bigFile = incomingDir.resolve("order_big.xml");
        Files.writeString(okFile, "<order id=\"1\"/>");
        Files.write(bigFile, new byte[(int) MAX_FILE_BYTES + 16]);
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));
        Files.setLastModifiedTime(okFile, FileTime.from(oldTime));
        Files.setLastModifiedTime(bigFile, FileTime.from(oldTime));

        // Pre-populate processed/order_ok.xml to prove no-overwrite collision handling on real SFTP
        Path processedDir = Files.createDirectories(sftpHome.resolve("processed/nouryon/outbound"));
        // Same name the Runtime gives it (time is fixed by testClock), so the move really collides
        Path existingProcessed = processedDir.resolve(
                SftpInterfacePathSupport.withLocalTime("order_ok.xml", testClock.instant()));
        Files.writeString(existingProcessed, "<previous/>");

        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));
        assertEquals(2, ready.size());

        IncomingInterface okCandidate = ready.stream()
                .filter(f -> f.filename().equals("order_ok.xml")).findFirst().orElseThrow();
        IncomingInterface bigCandidate = ready.stream()
                .filter(f -> f.filename().equals("order_big.xml")).findFirst().orElseThrow();

        ClaimedInterface okClaim = storage.tryClaim(okCandidate, "pod-1").orElseThrow();
        storage.moveToProcessed(okClaim);
        assertEquals("<previous/>", Files.readString(existingProcessed),
                "Previously processed file must never be overwritten");
        try (var processedFiles = Files.list(processedDir)) {
            assertEquals(2L, processedFiles.count(), "Both original and collision-safe file must exist");
        }

        ClaimedInterface bigClaim = storage.tryClaim(bigCandidate, "pod-1").orElseThrow();
        InterfacePayloadTooLargeException sizeEx =
                assertThrows(InterfacePayloadTooLargeException.class, () -> storage.readBytes(bigClaim));
        storage.moveToError(bigClaim, sizeEx.getClass().getSimpleName() + ": " + sizeEx.getMessage());

        Path errorDir = sftpHome.resolve("error/nouryon/outbound");
        assertTrue(Files.exists(TimestampedFiles.failedFile(errorDir, "order_big.xml")));
        Path errorNote = TimestampedFiles.failedFile(errorDir, "order_big.xml.error.txt");
        assertTrue(Files.exists(errorNote));
        String noteContent = Files.readString(errorNote, StandardCharsets.UTF_8);
        assertTrue(noteContent.contains("InterfacePayloadTooLargeException"));
    }

    @Test
    @DisplayName("Real SFTP bounded streaming scan caps heap batch, shares budget fairly across customers, and observes full backlog")
    void realSftpBoundedScanSharesFairlyAndObservesFullBacklog() throws Exception {
        Path bigIncoming = Files.createDirectories(sftpHome.resolve("incoming/big-customer/inbound"));
        Path smallIncoming = Files.createDirectories(sftpHome.resolve("incoming/small-customer/inbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(60));

        for (int i = 1; i <= 50; i++) {
            Path f = bigIncoming.resolve(String.format("big_%03d.xml", i));
            Files.writeString(f, "<order id=\"" + i + "\"/>");
            Files.setLastModifiedTime(f, FileTime.from(oldTime.plusMillis(i)));
        }
        for (int i = 1; i <= 10; i++) {
            Path f = smallIncoming.resolve(String.format("small_%02d.xml", i));
            Files.writeString(f, "<order id=\"" + i + "\"/>");
            Files.setLastModifiedTime(f, FileTime.from(oldTime.plusMillis(100 + i)));
        }

        SftpRuntimeInterfaceStorage cappedStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, 20, ProcessedMode.FLAT, testClock);

        List<IncomingInterface> batch = cappedStorage.listReadyIncoming(Duration.ofSeconds(3));

        assertEquals(20, batch.size(), "Returned batch must be capped at maxScanEntries=20");
        assertEquals(60, cappedStorage.lastObservedBacklogCount(),
                "Observed backlog must count all 60 eligible files for KEDA and Prometheus alerts");
        long bigCount = batch.stream().filter(f -> f.customer().equals("big-customer")).count();
        long smallCount = batch.stream().filter(f -> f.customer().equals("small-customer")).count();
        assertEquals(10L, bigCount, "Big customer must get fair half of the 20-entry scan cap");
        assertEquals(10L, smallCount, "Small customer must not be starved by big customer burst");
    }

    @Test
    @DisplayName("Real SFTP DATE_PARTITIONED mode archives into processed/YYYY-MM-DD and self-heals if processed/ is deleted")
    void realSftpDatePartitionedModeArchivesAndSelfHealsWhenParentDeleted() throws Exception {
        SftpRuntimeInterfaceStorage partitionedStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, 50,
                ProcessedMode.DATE_PARTITIONED, testClock);

        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));
        String today = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(testClock.instant());

        for (String name : List.of("a.xml", "b.xml")) {
            Path f = incomingDir.resolve(name);
            Files.writeString(f, "<order name=\"" + name + "\"/>");
            Files.setLastModifiedTime(f, FileTime.from(oldTime));
        }

        List<IncomingInterface> ready = partitionedStorage.listReadyIncoming(Duration.ofSeconds(3));
        ClaimedInterface claimA = partitionedStorage.tryClaim(ready.get(0), "pod-1").orElseThrow();
        partitionedStorage.moveToProcessed(claimA);

        Path dateDir = sftpHome.resolve("processed/nouryon/outbound/" + today);
        String processedA = SftpInterfacePathSupport.withLocalTime(claimA.filename(), testClock.instant());
        assertTrue(Files.exists(dateDir.resolve(processedA)));

        // Delete the entire processed/ parent externally while verifiedDirectories cache is warm
        Files.delete(dateDir.resolve(processedA));
        Files.delete(dateDir);
        Files.delete(dateDir.getParent());

        ClaimedInterface claimB = partitionedStorage.tryClaim(ready.get(1), "pod-1").orElseThrow();
        partitionedStorage.moveToProcessed(claimB);
        assertTrue(Files.exists(dateDir.resolve(
                        SftpInterfacePathSupport.withLocalTime(claimB.filename(), testClock.instant()))),
                "Parent processed/ and YYYY-MM-DD/ must both be recreated automatically on cache miss");
    }

    @Test
    @DisplayName("Real SFTP bounded stale-claim recovery streams processing/ in capped chunks across customers")
    @XrayTest(key = "IT2627T06-354")
    void realSftpBoundedStaleRecoveryRecoversAllInCappedBatches() throws Exception {
        long staleEpoch = testClock.instant().minus(Duration.ofMinutes(10)).toEpochMilli();
        Path procA = Files.createDirectories(sftpHome.resolve("processing/alpha/inbound"));
        Path procB = Files.createDirectories(sftpHome.resolve("processing/beta/inbound"));

        for (int i = 1; i <= 3; i++) {
            Files.writeString(procA.resolve("a" + i + ".xml." + staleEpoch + ".11111" + i + ".processing"), "<a/>");
        }
        for (int i = 1; i <= 2; i++) {
            Files.writeString(procB.resolve("b" + i + ".xml." + staleEpoch + ".22222" + i + ".processing"), "<b/>");
        }

        SftpRuntimeInterfaceStorage cappedStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, 2, ProcessedMode.FLAT, testClock);

        assertEquals(2, cappedStorage.recoverStaleClaims(Duration.ofMinutes(5)));
        assertEquals(2, cappedStorage.recoverStaleClaims(Duration.ofMinutes(5)));
        assertEquals(1, cappedStorage.recoverStaleClaims(Duration.ofMinutes(5)));
        assertEquals(0, cappedStorage.recoverStaleClaims(Duration.ofMinutes(5)));

        try (var aRecovered = Files.list(sftpHome.resolve("incoming/alpha/inbound"));
             var bRecovered = Files.list(sftpHome.resolve("incoming/beta/inbound"))) {
            assertEquals(3L, aRecovered.count());
            assertEquals(2L, bRecovered.count());
        }
    }

    @Test
    @DisplayName("Real SFTP DELETE mode removes claimed file without creating processed/")
    void realSftpDeleteModeRemovesClaimedFileDirectly() throws Exception {
        SftpRuntimeInterfaceStorage deleteStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, 50,
                ProcessedMode.DELETE, testClock);

        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/inbound"));
        Path file = incomingDir.resolve("ephemeral.xml");
        Files.writeString(file, "<order/>");
        Files.setLastModifiedTime(file, FileTime.from(testClock.instant().minus(Duration.ofSeconds(30))));

        IncomingInterface candidate = deleteStorage.listReadyIncoming(Duration.ofSeconds(3)).get(0);
        ClaimedInterface claimed = deleteStorage.tryClaim(candidate, "pod-1").orElseThrow();
        deleteStorage.moveToProcessed(claimed);

        assertFalse(Files.exists(sftpHome.resolve("processed/nouryon/inbound")));
        assertFalse(Files.exists(sftpHome.resolve("processing/nouryon")),
                "Empty processing/<customer>/<type>/ and processing/<customer>/ folders are removed");
    }

    @Test
    @DisplayName("Real SFTP server restart evicts broken pooled session (testSession=false) and retries seamlessly")
    @XrayTest(key = "IT2627T06-353")
    void realSftpServerRestartRecoversPooledSessionAutomatically() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/inbound"));
        Path file = incomingDir.resolve("after_restart.xml");
        Files.writeString(file, "<order id=\"restart\"/>");
        Files.setLastModifiedTime(file, FileTime.from(testClock.instant().minus(Duration.ofSeconds(30))));

        // Warm up the session pool (testSession=false)
        assertEquals(1, storage.listReadyIncoming(Duration.ofSeconds(3)).size());

        // Bounce the embedded SSH server on the exact same port, breaking all pooled SSH connections
        int port = sshServer.getPort();
        sshServer.stop(true);
        sshServer = startSshServer(port);

        // Next call hits the dead pooled session -> SftpSessionRetrySupport evicts it and retries cleanly!
        List<IncomingInterface> afterRestart = storage.listReadyIncoming(Duration.ofSeconds(3));
        assertEquals(1, afterRestart.size());
        assertEquals("after_restart.xml", afterRestart.get(0).filename());
    }

    @Test
    @DisplayName("Real SFTP deliverConvertedToProcessed writes converted XML atomically, avoids overwrites, and removes source claim")
    @XrayTest(key = "IT2627T06-354")
    void realSftpDeliverConvertedToProcessedWritesCollisionFreeAndCleansProcessing() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/inbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));

        // First delivery
        Path first = incomingDir.resolve("order_dup.xml");
        Files.writeString(first, "<RAW>first</RAW>");
        Files.setLastModifiedTime(first, FileTime.from(oldTime));

        ClaimedInterface claim1 = storage.tryClaim(storage.listReadyIncoming(Duration.ofSeconds(3)).get(0), "pod-1")
                .orElseThrow();
        String delivered1 = storage.deliverConvertedToProcessed(
                claim1, "<CONVERTED>first</CONVERTED>".getBytes(StandardCharsets.UTF_8));
        String firstName = SftpInterfacePathSupport.deliveryName("order_dup.xml", claim1.uploadedAt(),
                "<CONVERTED>first</CONVERTED>".getBytes(StandardCharsets.UTF_8));
        assertEquals("/processed/nouryon/inbound/" + firstName, delivered1);

        // Second delivery with exact same filename -> must NOT overwrite first file
        Path second = incomingDir.resolve("order_dup.xml");
        Files.writeString(second, "<RAW>second</RAW>");
        Files.setLastModifiedTime(second, FileTime.from(oldTime));

        ClaimedInterface claim2 = storage.tryClaim(storage.listReadyIncoming(Duration.ofSeconds(3)).get(0), "pod-1")
                .orElseThrow();
        String delivered2 = storage.deliverConvertedToProcessed(
                claim2, "<CONVERTED>second</CONVERTED>".getBytes(StandardCharsets.UTF_8));
        assertTrue(delivered2.startsWith("/processed/nouryon/inbound/order_dup_"));
        assertTrue(delivered2.endsWith(".xml"));
        assertNotEquals(delivered1, delivered2, "Another upload with the same name must get its own file");

        // Delivering the first upload again (as after a crash before the claim was removed) is skipped
        String redelivered = storage.deliverConvertedToProcessed(
                claim1, "<CONVERTED>first</CONVERTED>".getBytes(StandardCharsets.UTF_8));
        assertEquals(delivered1, redelivered);

        Path processedDir = sftpHome.resolve("processed/nouryon/inbound");
        assertEquals("<CONVERTED>first</CONVERTED>",
                Files.readString(processedDir.resolve(firstName), StandardCharsets.UTF_8));
        assertEquals("<CONVERTED>second</CONVERTED>",
                Files.readString(sftpHome.resolve(delivered2.substring(1)), StandardCharsets.UTF_8));
        try (var files = Files.list(processedDir)) {
            assertEquals(2, files.count(), "Two uploads give exactly two results, also after a re-delivery");
        }
        assertFalse(Files.exists(sftpHome.resolve("processing/nouryon/inbound")),
                "Claims and temp files are removed, and then the empty processing folder itself");
    }

    @Test
    @DisplayName("Real SFTP deliverConvertedToProcessed supports DATE_PARTITIONED and recovers orphaned stale .converted.tmp")
    void realSftpDeliverConvertedDatePartitionedAndCleansStaleConvertedTemp() throws Exception {
        SftpRuntimeInterfaceStorage partitionedStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, 50,
                ProcessedMode.DATE_PARTITIONED, testClock);

        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Path file = incomingDir.resolve("dated.xml");
        Files.writeString(file, "<RAW/>");
        Files.setLastModifiedTime(file, FileTime.from(testClock.instant().minus(Duration.ofSeconds(30))));

        ClaimedInterface claimed = partitionedStorage.tryClaim(
                partitionedStorage.listReadyIncoming(Duration.ofSeconds(3)).get(0), "pod-1").orElseThrow();
        String delivered = partitionedStorage.deliverConvertedToProcessed(
                claimed, "<SHP_DATED/>".getBytes(StandardCharsets.UTF_8));

        String uploadDate = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(claimed.uploadedAt());
        String datedName = SftpInterfacePathSupport.deliveryName(
                "dated.xml", claimed.uploadedAt(), "<SHP_DATED/>".getBytes(StandardCharsets.UTF_8));
        assertEquals("/processed/nouryon/outbound/" + uploadDate + "/" + datedName, delivered);
        assertEquals("<SHP_DATED/>", Files.readString(
                sftpHome.resolve("processed/nouryon/outbound/" + uploadDate + "/" + datedName), StandardCharsets.UTF_8));

        // Seed stale and fresh .converted.tmp files in processing/ and verify stale recovery cleans only stale temp
        // The delivery above removed the then empty processing/ folder, so create it again for the seed files
        Path processingDir = Files.createDirectories(sftpHome.resolve("processing/nouryon/outbound"));
        long staleEpoch = testClock.instant().minus(Duration.ofMinutes(10)).toEpochMilli();
        long freshEpoch = testClock.instant().minus(Duration.ofSeconds(10)).toEpochMilli();
        Path staleTemp = processingDir.resolve("crashed.xml." + staleEpoch + ".aaaaaa.converted.tmp");
        Path freshTemp = processingDir.resolve("active.xml." + freshEpoch + ".bbbbbb.converted.tmp");
        Files.writeString(staleTemp, "<PARTIAL/>");
        Files.writeString(freshTemp, "<INFLIGHT/>");

        assertEquals(0, partitionedStorage.recoverStaleClaims(Duration.ofMinutes(5)));
        assertFalse(Files.exists(staleTemp), "Stale orphaned .converted.tmp must be deleted");
        assertTrue(Files.exists(freshTemp), "Fresh in-flight .converted.tmp must not be touched");
    }

    @Test
    @DisplayName("Real SFTP tryClaim self-heals immediately when processing/ is deleted externally while cached")
    void realSftpTryClaimSelfHealsWhenProcessingDirDeletedExternally() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));

        Path first = incomingDir.resolve("first.xml");
        Files.writeString(first, "<order id=\"1\"/>");
        Files.setLastModifiedTime(first, FileTime.from(oldTime));

        // Claim the first file so processing/ is warmed in verifiedDirectories cache
        IncomingInterface c1 = storage.listReadyIncoming(Duration.ofSeconds(3)).get(0);
        ClaimedInterface claimed1 = storage.tryClaim(c1, "pod-1").orElseThrow();

        // Externally delete processing/ (with that claim) while verifiedDirectories cache is still warm
        Path processingDir = sftpHome.resolve("processing/nouryon/outbound");
        Files.delete(sftpHome.resolve(claimed1.claimedPath().substring(1)));
        Files.delete(processingDir);
        assertFalse(Files.exists(processingDir));

        // Second file arrives: tryClaim must detect missing processing/, recreate it, and claim immediately!
        Path second = incomingDir.resolve("second.xml");
        Files.writeString(second, "<order id=\"2\"/>");
        Files.setLastModifiedTime(second, FileTime.from(oldTime));

        IncomingInterface c2 = storage.listReadyIncoming(Duration.ofSeconds(3)).get(0);
        Optional<ClaimedInterface> claimed2 = storage.tryClaim(c2, "pod-1");
        assertTrue(claimed2.isPresent(), "tryClaim must recreate externally deleted processing/ and claim immediately");
        assertTrue(Files.exists(processingDir));
    }

    @Test
    @DisplayName("Real SFTP concurrent deliverConvertedToProcessed with identical filename preserves all outputs without overwrite")
    @XrayTest(key = "IT2627T06-355")
    void realSftpConcurrentDeliverConvertedWithIdenticalFilenamePreservesAllOutputs() throws Exception {
        Path processingDir = Files.createDirectories(sftpHome.resolve("processing/nouryon/inbound"));
        int workers = 4;
        long claimEpoch = testClock.instant().toEpochMilli();
        List<ClaimedInterface> claims = new ArrayList<>(workers);
        Set<String> expectedPayloads = new HashSet<>();

        for (int i = 0; i < workers; i++) {
            String claimName = "order_race.xml." + claimEpoch + ".00000" + i + ".processing";
            Files.writeString(processingDir.resolve(claimName), "<RAW id=\"" + i + "\"/>", StandardCharsets.UTF_8);
            claims.add(new ClaimedInterface(
                    "nouryon", "inbound", "order_race.xml", "/processing/nouryon/inbound/" + claimName));
            expectedPayloads.add("<CONVERTED id=\"" + i + "\"/>");
        }

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> futures = new ArrayList<>(workers);
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                final ClaimedInterface claim = claims.get(idx);
                final byte[] payload = ("<CONVERTED id=\"" + idx + "\"/>").getBytes(StandardCharsets.UTF_8);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return storage.deliverConvertedToProcessed(claim, payload);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            Set<String> deliveredPaths = new HashSet<>();
            for (Future<String> future : futures) {
                deliveredPaths.add(future.get(15, TimeUnit.SECONDS));
            }
            assertEquals(workers, deliveredPaths.size(),
                    "Every concurrent delivery with identical filename must receive a distinct processed path");
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }

        Path processedDir = sftpHome.resolve("processed/nouryon/inbound");
        Set<String> actualPayloads = new HashSet<>();
        try (var processedFiles = Files.list(processedDir)) {
            for (Path file : processedFiles.toList()) {
                actualPayloads.add(Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        assertEquals(expectedPayloads, actualPayloads,
                "All concurrent converted XML payloads must be preserved without overwriting");
        assertFalse(Files.exists(processingDir),
                "All original claims and temp files are cleaned up, and then the empty processing folder itself");
    }

    @Test
    @DisplayName("Real SFTP deliverConvertedToProcessed self-heals when processing/ is deleted externally while cached")
    void realSftpDeliverConvertedSelfHealsWhenProcessingDirDeletedExternally() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/inbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));

        Path first = incomingDir.resolve("warm.xml");
        Files.writeString(first, "<RAW>warm</RAW>", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(first, FileTime.from(oldTime));

        // Claiming warms processing/ in the verifiedDirectories cache
        ClaimedInterface claim1 = storage.tryClaim(storage.listReadyIncoming(Duration.ofSeconds(3)).get(0), "pod-1")
                .orElseThrow();

        // Externally remove processing/ (with that claim) while verifiedDirectories cache is warm
        Path processingDir = sftpHome.resolve("processing/nouryon/inbound");
        Files.delete(sftpHome.resolve(claim1.claimedPath().substring(1)));
        Files.delete(processingDir);
        assertFalse(Files.exists(processingDir));

        ClaimedInterface claim2 = new ClaimedInterface(
                "nouryon", "inbound", "healed.xml", "/processing/nouryon/inbound/healed.xml." + testClock.instant().toEpochMilli() + ".abcdef.processing");
        String delivered = storage.deliverConvertedToProcessed(
                claim2, "<CONVERTED>healed</CONVERTED>".getBytes(StandardCharsets.UTF_8));

        // No upload time on this claim, so the current (test) time is used
        String healedName = SftpInterfacePathSupport.deliveryName(
                "healed.xml", testClock.instant(), "<CONVERTED>healed</CONVERTED>".getBytes(StandardCharsets.UTF_8));
        assertEquals("/processed/nouryon/inbound/" + healedName, delivered);
        assertFalse(Files.exists(processingDir), "processing/ is recreated for the delivery and removed again once empty");
        assertEquals("<CONVERTED>healed</CONVERTED>", Files.readString(
                sftpHome.resolve("processed/nouryon/inbound/" + healedName), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("Real SFTP tryClaimAndRead atomically claims and reads in one session and handles size limits")
    void realSftpTryClaimAndReadWorksEndToEnd() throws Exception {
        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));

        byte[] okPayload = "<DELVRY03><IDOC>single-session</IDOC></DELVRY03>".getBytes(StandardCharsets.UTF_8);
        Path okFile = incomingDir.resolve("single_ok.xml");
        Files.write(okFile, okPayload);
        Files.setLastModifiedTime(okFile, FileTime.from(oldTime));

        Path bigFile = incomingDir.resolve("single_big.xml");
        Files.write(bigFile, new byte[(int) MAX_FILE_BYTES + 32]);
        Files.setLastModifiedTime(bigFile, FileTime.from(oldTime));

        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));
        assertEquals(2, ready.size());
        IncomingInterface okCandidate = ready.stream()
                .filter(f -> f.filename().equals("single_ok.xml")).findFirst().orElseThrow();
        IncomingInterface bigCandidate = ready.stream()
                .filter(f -> f.filename().equals("single_big.xml")).findFirst().orElseThrow();

        ClaimReadResult firstAttempt = storage.tryClaimAndRead(okCandidate, "pod-1");
        ClaimReadResult.Ready claimedOk = assertInstanceOf(ClaimReadResult.Ready.class, firstAttempt);
        assertArrayEquals(okPayload, claimedOk.payload());
        assertFalse(Files.exists(okFile));

        // Second pod racing on the same incoming file observes AlreadyClaimed
        assertInstanceOf(ClaimReadResult.AlreadyClaimed.class, storage.tryClaimAndRead(okCandidate, "pod-2"));

        // Oversized file returns PayloadTooLarge with ClaimedInterface handle for quarantine
        ClaimReadResult bigAttempt = storage.tryClaimAndRead(bigCandidate, "pod-1");
        ClaimReadResult.PayloadTooLarge tooLarge = assertInstanceOf(ClaimReadResult.PayloadTooLarge.class, bigAttempt);
        storage.moveToError(tooLarge.claimed(), tooLarge.failure().getMessage());
        assertTrue(Files.exists(TimestampedFiles.failedFile(sftpHome.resolve("error/nouryon/outbound"), "single_big.xml")));
    }

    @Test
    @DisplayName("Real SFTP tryClaimAndRead self-heals when another pod removed empty /processing/<customer> while parent was cached")
    void realSftpMultiPodRecoversWhenAnotherPodRemovesEmptyProcessingCustomerFolder() throws Exception {
        SftpRuntimeInterfaceStorage pod2 = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, testClock);

        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Instant oldTime = testClock.instant().minus(Duration.ofSeconds(30));

        Path f1 = incomingDir.resolve("f1.xml");
        Path f2 = incomingDir.resolve("f2.xml");
        Files.writeString(f1, "<o id=\"1\"/>");
        Files.writeString(f2, "<o id=\"2\"/>");
        Files.setLastModifiedTime(f1, FileTime.from(oldTime));
        Files.setLastModifiedTime(f2, FileTime.from(oldTime));

        // Pod 1 warms its verifiedDirectories cache for /processing, /processing/nouryon, /processing/nouryon/outbound
        List<IncomingInterface> ready = storage.listReadyIncoming(Duration.ofSeconds(3));
        ClaimReadResult.Ready r1 = assertInstanceOf(ClaimReadResult.Ready.class,
                storage.tryClaimAndRead(ready.get(0), "pod-1"));
        ClaimReadResult.Ready r2 = assertInstanceOf(ClaimReadResult.Ready.class,
                pod2.tryClaimAndRead(ready.get(1), "pod-2"));

        // Pod 1 finishes while f2 is still active; Pod 2 finishes last and removes /processing/nouryon/outbound and /processing/nouryon
        storage.deliverConvertedToProcessed(r1.claimed(), "<c id=\"1\"/>".getBytes(StandardCharsets.UTF_8));
        pod2.deliverConvertedToProcessed(r2.claimed(), "<c id=\"2\"/>".getBytes(StandardCharsets.UTF_8));
        assertFalse(Files.exists(sftpHome.resolve("processing/nouryon")));

        // A new file arrives within the cache TTL; Pod 1 must evict its stale parent cache and recreate /processing/nouryon/outbound
        Path f3 = incomingDir.resolve("f3.xml");
        Files.writeString(f3, "<o id=\"3\"/>");
        Files.setLastModifiedTime(f3, FileTime.from(oldTime));
        List<IncomingInterface> nextReady = storage.listReadyIncoming(Duration.ofSeconds(3));
        ClaimReadResult.Ready r3 = assertInstanceOf(ClaimReadResult.Ready.class,
                storage.tryClaimAndRead(nextReady.get(0), "pod-1"));
        assertEquals("f3.xml", r3.claimed().filename());
        assertArrayEquals("<o id=\"3\"/>".getBytes(StandardCharsets.UTF_8), r3.payload());
    }

    @Test
    @DisplayName("Real SFTP DATE_PARTITIONED delivery deduplicates retries across UTC midnight using upload date")
    void realSftpDeliverConvertedDeduplicatesAcrossUtcMidnightInDatePartitionedMode() throws Exception {
        Instant beforeMidnight = Instant.parse("2026-12-10T23:59:55Z");
        Instant afterMidnight = Instant.parse("2026-12-11T00:05:00Z");
        MutableClock midnightClock = new MutableClock(beforeMidnight);

        SftpRuntimeInterfaceStorage partitionedStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(cachingFactory), "/", MAX_FILE_BYTES, 50,
                ProcessedMode.DATE_PARTITIONED, midnightClock);

        Path incomingDir = Files.createDirectories(sftpHome.resolve("incoming/nouryon/outbound"));
        Path xml = incomingDir.resolve("midnight.xml");
        Files.writeString(xml, "<RAW/>");
        Files.setLastModifiedTime(xml, FileTime.from(beforeMidnight.minusSeconds(10)));

        ClaimedInterface firstClaim = partitionedStorage.tryClaim(
                partitionedStorage.listReadyIncoming(Duration.ofSeconds(3)).get(0), "pod-1").orElseThrow();
        byte[] converted = "<SHP_MIDNIGHT/>".getBytes(StandardCharsets.UTF_8);
        String firstDelivered = partitionedStorage.deliverConvertedToProcessed(firstClaim, converted);
        assertTrue(firstDelivered.startsWith("/processed/nouryon/outbound/2026-12-10/"));

        // Simulate crash before claim removal and stale-claim recovery after UTC midnight
        midnightClock.advance(Duration.between(beforeMidnight, afterMidnight));
        ClaimedInterface recoveredClaim = new ClaimedInterface(
                firstClaim.customer(), firstClaim.messageType(), firstClaim.filename(),
                "/processing/nouryon/outbound/midnight.xml." + afterMidnight.toEpochMilli() + ".abcdef.processing",
                firstClaim.uploadedAt());
        String secondDelivered = partitionedStorage.deliverConvertedToProcessed(recoveredClaim, converted);

        assertEquals(firstDelivered, secondDelivered);
        assertFalse(Files.exists(sftpHome.resolve("processed/nouryon/outbound/2026-12-11")),
                "Re-delivery across UTC midnight must hit the upload date partition and skip creating a duplicate");
    }

    private static final class MutableClock extends Clock {

        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
