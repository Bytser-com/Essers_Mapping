package be.pxl.services.runtime.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import org.springframework.stereotype.Service;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.config.RuntimeSftpConfig;
import be.pxl.services.runtime.config.RuntimeSftpProperties;
import be.pxl.services.runtime.config.RuntimeSftpProperties.ProcessedMode;
import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.RuntimeStorageException;

import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.ERROR_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.ERROR_NOTE_SUFFIX;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.PROCESSED_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.PROCESSING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.stageDir;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.withLocalTime;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.deliveryName;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildClaimedFilename;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildConvertedTempFilename;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildErrorNote;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isSafeSegment;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.normalizeRoot;

/**
 * SFTP-backed implementation of {@link RuntimeInterfaceStorage} using atomic SFTP rename
 * claims for multi-instance safety across Kubernetes replicas.
 *
 * <p>Layout under {@code sftp.runtime.remote-dir} (default {@code /}), one top-level folder per stage
 * so SFTP permissions can differ per stage:
 * {@code /{incoming,processing,processed,error}/<customer>/<messageType>/}.
 * A failed file gets its own folder in error/ together with its reason, named after the file and the
 * Belgian time of the failure: {@code /error/<customer>/<messageType>/<name>_<yyyy-MM-dd_HH-mm-ss>/}.
 * Converted files in processed/ are named after the upload: {@code <name>_<upload time>_<content hash>.xml},
 * so delivering the same upload twice (after a crash) gives the same name and is skipped.
 */
@Service
public class SftpRuntimeInterfaceStorage implements RuntimeInterfaceStorage {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpRuntimeInterfaceStorage.class);
    private static final String CLAIMED_REQUIRED_MESSAGE = "claimed must not be null";
    static final int MAX_BACKLOG_OBSERVATION_COUNT = SftpIncomingScanner.MAX_BACKLOG_OBSERVATION_COUNT;
    private static final DateTimeFormatter UTC_DATE_PARTITION =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    private final SftpRemoteFileTemplate sftpTemplate;
    private final String rootDir;
    private final long maxFileSizeBytes;
    private final ProcessedMode processedMode;
    private final Clock clock;
    private final AtomicBoolean warnedDeleteModeDelivery = new AtomicBoolean(false);
    private final SftpDirectoryOperations directoryOps;
    private final SftpIncomingScanner incomingScanner;
    private final SftpStaleClaimRecovery staleRecovery;

    @Autowired
    public SftpRuntimeInterfaceStorage(
            @Qualifier(RuntimeSftpConfig.RUNTIME_SFTP_TEMPLATE) SftpRemoteFileTemplate sftpTemplate,
            RuntimeSftpProperties sftpProperties,
            RuntimePollerProperties pollerProperties,
            Clock clock
    ) {
        this(sftpTemplate, sftpProperties.remoteDir(), sftpProperties.maxFileSizeBytes(),
                pollerProperties.maxScanEntries(), sftpProperties.processedMode(), clock);
    }

    public SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            RuntimeSftpProperties sftpProperties,
            Clock clock
    ) {
        this(sftpTemplate, sftpProperties.remoteDir(), sftpProperties.maxFileSizeBytes(),
                RuntimePollerProperties.DEFAULT_MAX_SCAN_ENTRIES, sftpProperties.processedMode(), clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String rootDir,
            long maxFileSizeBytes,
            Clock clock
    ) {
        this(sftpTemplate, rootDir, maxFileSizeBytes,
                RuntimePollerProperties.DEFAULT_MAX_SCAN_ENTRIES, ProcessedMode.FLAT, clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String rootDir,
            long maxFileSizeBytes,
            int maxScanEntries,
            Clock clock
    ) {
        this(sftpTemplate, rootDir, maxFileSizeBytes, maxScanEntries, ProcessedMode.FLAT, clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String rootDir,
            long maxFileSizeBytes,
            int maxScanEntries,
            boolean partitionProcessedByDate,
            Clock clock
    ) {
        this(sftpTemplate, rootDir, maxFileSizeBytes, maxScanEntries,
                partitionProcessedByDate ? ProcessedMode.DATE_PARTITIONED : ProcessedMode.FLAT, clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String rootDir,
            long maxFileSizeBytes,
            int maxScanEntries,
            ProcessedMode processedMode,
            Clock clock
    ) {
        this.sftpTemplate = sftpTemplate;
        this.rootDir = normalizeRoot(rootDir);
        this.maxFileSizeBytes = maxFileSizeBytes > 0
                ? maxFileSizeBytes
                : RuntimeSftpProperties.DEFAULT_MAX_FILE_SIZE_BYTES;
        int effectiveMaxScanEntries = maxScanEntries > 0
                ? maxScanEntries
                : RuntimePollerProperties.DEFAULT_MAX_SCAN_ENTRIES;
        this.processedMode = processedMode != null ? processedMode : ProcessedMode.FLAT;
        this.clock = clock;
        this.directoryOps = new SftpDirectoryOperations(this.rootDir, clock);
        this.incomingScanner = new SftpIncomingScanner(this.directoryOps, this.rootDir, effectiveMaxScanEntries);
        this.staleRecovery = new SftpStaleClaimRecovery(this.directoryOps, this.rootDir, effectiveMaxScanEntries);
    }

    @Override
    public int lastObservedBacklogCount() {
        return incomingScanner.lastObservedBacklogCount();
    }

    @Override
    public List<IncomingInterface> listReadyIncoming(Duration minFileAge) {
        Duration effectiveAge = (minFileAge == null || minFileAge.isNegative()) ? Duration.ZERO : minFileAge;
        Instant cutoff = clock.instant().minus(effectiveAge);
        try {
            List<IncomingInterface> result = SftpSessionRetrySupport.executeWithRetry(
                    sftpTemplate, session -> incomingScanner.scanIncoming(session, cutoff));
            return result != null ? result : List.of();
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to list incoming interfaces under " + rootDir, ex);
        }
    }

    @Override
    public Optional<ClaimedInterface> tryClaim(IncomingInterface candidate, String instanceId) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        String processingDir = stageDir(rootDir, PROCESSING_DIR, candidate.customer(), candidate.messageType());
        String claimedPath = joinPath(
                processingDir, buildClaimedFilename(candidate.filename(), clock.instant()));
        try {
            boolean claimed = Boolean.TRUE.equals(
                    SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                        return directoryOps.renameClaimIntoEnsuredDirectory(
                                session, candidate.remotePath(), processingDir, claimedPath);
                    }));
            return claimed
                    ? Optional.of(new ClaimedInterface(
                            candidate.customer(), candidate.messageType(), candidate.filename(), claimedPath,
                            candidate.lastModified()))
                    : Optional.empty();
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to claim incoming interface " + candidate.remotePath(), ex);
        }
    }

    @Override
    public ClaimReadResult tryClaimAndRead(IncomingInterface candidate, String instanceId) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        String processingDir = stageDir(rootDir, PROCESSING_DIR, candidate.customer(), candidate.messageType());
        String claimedPath = joinPath(
                processingDir, buildClaimedFilename(candidate.filename(), clock.instant()));
        AtomicReference<ClaimedInterface> claimedRef = new AtomicReference<>();
        try {
            ClaimReadResult result = SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                ClaimedInterface claimed = claimedRef.get();
                if (claimed == null) {
                    boolean renamed = directoryOps.renameClaimIntoEnsuredDirectory(
                            session, candidate.remotePath(), processingDir, claimedPath);
                    if (!renamed) {
                        return ClaimReadResult.alreadyClaimed();
                    }
                    claimed = new ClaimedInterface(
                            candidate.customer(), candidate.messageType(), candidate.filename(), claimedPath,
                            candidate.lastModified());
                    claimedRef.set(claimed);
                }
                byte[] bytes = readClaimedInSession(session, claimed);
                return ClaimReadResult.ready(claimed, bytes);
            });
            return result != null ? result : ClaimReadResult.alreadyClaimed();
        } catch (Exception ex) {
            ClaimedInterface claimed = claimedRef.get();
            InterfacePayloadTooLargeException tooLarge = findPayloadTooLarge(ex);
            if (tooLarge != null && claimed != null) {
                return ClaimReadResult.payloadTooLarge(claimed, tooLarge);
            }
            if (claimed != null) {
                RuntimeStorageException storageEx = new RuntimeStorageException(
                        "Failed to read claimed interface " + claimed.claimedPath(), ex);
                return ClaimReadResult.transientReadFailure(claimed, storageEx);
            }
            throw new RuntimeStorageException("Failed to claim incoming interface " + candidate.remotePath(), ex);
        }
    }

    @Override
    public byte[] readBytes(ClaimedInterface claimed) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        try {
            byte[] bytes = SftpSessionRetrySupport.executeWithRetry(
                    sftpTemplate, session -> readClaimedInSession(session, claimed));
            return bytes != null ? bytes : new byte[0];
        } catch (Exception ex) {
            InterfacePayloadTooLargeException tooLarge = findPayloadTooLarge(ex);
            if (tooLarge != null) {
                throw tooLarge;
            }
            throw new RuntimeStorageException("Failed to read claimed interface " + claimed.claimedPath(), ex);
        }
    }

    private byte[] readClaimedInSession(Session<SftpClient.DirEntry> session, ClaimedInterface claimed)
            throws IOException {
        int initialCapacity = verifyRemoteSizeWithinLimit(session, claimed);
        BoundedByteArrayOutputStream output =
                new BoundedByteArrayOutputStream(initialCapacity, maxFileSizeBytes, claimed.filename());
        session.read(claimed.claimedPath(), output);
        return output.toExactByteArray();
    }

    @Override
    public void moveToProcessed(ClaimedInterface claimed) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        if (processedMode == ProcessedMode.DELETE) {
            deleteClaimed(claimed);
            return;
        }
        String processedRoot = stageDir(rootDir, PROCESSED_DIR, claimed.customer(), claimed.messageType());
        boolean partitioned = (processedMode == ProcessedMode.DATE_PARTITIONED);
        String targetDir = resolveProcessedTargetDir(processedRoot, partitioned);
        String processedName = withLocalTime(claimed.filename(), clock.instant());
        try {
            SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                directoryOps.renameIntoEnsuredDirectory(
                        session, claimed.claimedPath(), partitioned ? processedRoot : null,
                        targetDir, processedName);
                removeEmptyProcessingFolders(session, claimed);
                return null;
            });
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to move " + claimed.claimedPath() + " to processed/", ex);
        }
    }

    @Override
    public String deliverConvertedToProcessed(ClaimedInterface claimed, byte[] convertedXml) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        if (convertedXml == null || convertedXml.length == 0) {
            throw new IllegalArgumentException(
                    "Converted XML payload must not be empty for file: " + claimed.filename());
        }
        if (!isSafeSegment(claimed.filename())) {
            throw new IllegalArgumentException(
                    "Unsafe filename for converted delivery: " + claimed.filename());
        }
        if (processedMode == ProcessedMode.DELETE && warnedDeleteModeDelivery.compareAndSet(false, true)) {
            LOGGER.warn("SFTP_RUNTIME_PROCESSED_MODE=DELETE is ignored for converted XML delivery; "
                    + "writing converted files to flat processed/ so output is never discarded");
        }

        String processedRoot = stageDir(rootDir, PROCESSED_DIR, claimed.customer(), claimed.messageType());
        boolean partitioned = (processedMode == ProcessedMode.DATE_PARTITIONED);
        Instant uploadedAt = uploadTime(claimed);
        String targetDir = resolveProcessedTargetDir(processedRoot, partitioned, uploadedAt);
        String processingDir = stageDir(rootDir, PROCESSING_DIR, claimed.customer(), claimed.messageType());
        // Same upload -> same date folder and name, so a second delivery after a crash (even across UTC midnight) is skipped
        String processedName = deliveryName(claimed.filename(), uploadedAt, convertedXml);
        String target = joinPath(targetDir, processedName);

        AtomicBoolean retryClaimRemoval = new AtomicBoolean(false);
        String deliveredPath;
        try {
            deliveredPath = SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                retryClaimRemoval.set(false);
                boolean alreadyDelivered = session.exists(target)
                        || !writeAndRenameToProcessed(session, claimed, convertedXml, processingDir,
                                partitioned ? processedRoot : null, targetDir, processedName);
                if (alreadyDelivered) {
                    LOGGER.info("event=interface_already_delivered customer={} type={} file={} destination={}",
                            claimed.customer(), claimed.messageType(), claimed.filename(), target);
                }
                boolean needsFreshSessionRetry = directoryOps.removeClaimedBestEffort(
                        session, claimed.claimedPath(), target);
                retryClaimRemoval.set(needsFreshSessionRetry);
                if (!needsFreshSessionRetry) {
                    // The claim is gone, so the folder may be empty now (if the claim stays, it is not)
                    removeEmptyProcessingFolders(session, claimed);
                }
                return target;
            });
        } catch (Exception ex) {
            throw new RuntimeStorageException(
                    "Failed to deliver converted XML for " + claimed.claimedPath() + " to processed/", ex);
        }

        if (retryClaimRemoval.get()) {
            removeClaimedOnFreshSessionBestEffort(claimed, deliveredPath);
        }
        return deliveredPath;
    }

    @Override
    public void moveToError(ClaimedInterface claimed, String reason) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        String errorDir = stageDir(rootDir, ERROR_DIR, claimed.customer(), claimed.messageType());
        // One folder per failed file keeps the XML and its .error.txt together; created once, also across retries
        AtomicReference<String> failureDirRef = new AtomicReference<>();
        try {
            SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                if (failureDirRef.get() == null) {
                    directoryOps.ensureDirectoryExists(session, errorDir);
                    failureDirRef.set(directoryOps.createUniqueDirectory(
                            session, errorDir, failureFolderName(claimed.filename(), clock.instant())));
                }
                Optional<String> destination = directoryOps.renameIntoEnsuredDirectory(
                        session, claimed.claimedPath(), null, failureDirRef.get(), claimed.filename());
                destination.ifPresent(dest -> writeErrorNoteBestEffort(session, claimed, reason, dest));
                removeEmptyProcessingFolders(session, claimed);
                return null;
            });
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to move " + claimed.claimedPath() + " to error/", ex);
        }
    }

    @Override
    public int recoverStaleClaims(Duration maxAge) {
        if (maxAge == null || maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("maxAge must be positive");
        }
        Instant staleCutoff = clock.instant().minus(maxAge);
        try {
            Integer recovered = SftpSessionRetrySupport.executeWithRetry(
                    sftpTemplate, session -> staleRecovery.scanAndRecoverStale(session, staleCutoff));
            return recovered != null ? recovered : 0;
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to recover stale claims under " + rootDir, ex);
        }
    }

    private String resolveProcessedTargetDir(String processedRoot, boolean partitioned) {
        return resolveProcessedTargetDir(processedRoot, partitioned, clock.instant());
    }

    private String resolveProcessedTargetDir(String processedRoot, boolean partitioned, Instant partitionTime) {
        return partitioned
                ? joinPath(processedRoot, UTC_DATE_PARTITION.format(partitionTime))
                : processedRoot;
    }

    private void deleteClaimed(ClaimedInterface claimed) {
        try {
            SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                try {
                    session.remove(claimed.claimedPath());
                } catch (IOException ex) {
                    if (!isMissingFileError(ex)) {
                        throw ex;
                    }
                    LOGGER.debug("Claimed file {} was already removed", claimed.claimedPath());
                }
                removeEmptyProcessingFolders(session, claimed);
                return null;
            });
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to delete processed interface " + claimed.claimedPath(), ex);
        }
    }

    private int verifyRemoteSizeWithinLimit(Session<SftpClient.DirEntry> session, ClaimedInterface claimed)
            throws IOException {
        if (session.getClientInstance() instanceof SftpClient sftpClient) {
            SftpClient.Attributes attrs = sftpClient.stat(claimed.claimedPath());
            if (attrs != null) {
                long size = attrs.getSize();
                if (size > maxFileSizeBytes) {
                    throw payloadTooLarge(claimed.filename(), maxFileSizeBytes);
                }
                if (size >= 0 && size <= Integer.MAX_VALUE) {
                    return (int) size;
                }
            }
        }
        return 8_192;
    }

    /**
     * Writes the converted XML to a temp file next to the claim and renames it to its final name in
     * processed/, so readers never see a half-written file. Returns false when a file with that exact name
     * appeared in the meantime (another pod delivered the same upload); the temp file is then removed.
     */
    private boolean writeAndRenameToProcessed(
            Session<SftpClient.DirEntry> session,
            ClaimedInterface claimed,
            byte[] convertedXml,
            String processingDir,
            String parentDir,
            String targetDir,
            String processedName
    ) throws IOException {
        String tempPath = joinPath(processingDir, buildConvertedTempFilename(claimed.filename(), clock.instant()));
        SftpDirectoryOperations.ExactRename outcome;
        try {
            directoryOps.writeIntoEnsuredDirectory(session, processingDir, tempPath, convertedXml);
            outcome = directoryOps.renameToExactName(session, tempPath, parentDir, targetDir, processedName);
        } catch (IOException | RuntimeException ex) {
            directoryOps.removeBestEffort(session, tempPath, ex);
            throw ex;
        }
        if (outcome == SftpDirectoryOperations.ExactRename.SOURCE_MISSING) {
            throw new IOException("Converted temp file disappeared before rename into " + targetDir);
        }
        if (outcome == SftpDirectoryOperations.ExactRename.TARGET_EXISTS) {
            directoryOps.removeBestEffort(session, tempPath, null);
            return false;
        }
        return true;
    }

    // The upload time of the claim; the current time when it is unknown (e.g. no mtime from the server)
    private Instant uploadTime(ClaimedInterface claimed) {
        Instant uploadedAt = claimed.uploadedAt();
        return uploadedAt == null || Instant.EPOCH.equals(uploadedAt) ? clock.instant() : uploadedAt;
    }

    // Removes /processing/<customer>/<type>/ (and the customer folder) once nothing is left in it
    private void removeEmptyProcessingFolders(Session<SftpClient.DirEntry> session, ClaimedInterface claimed) {
        directoryOps.removeEmptyFoldersBestEffort(session,
                stageDir(rootDir, PROCESSING_DIR, claimed.customer(), claimed.messageType()),
                joinPath(rootDir, PROCESSING_DIR));
    }

    private void removeClaimedOnFreshSessionBestEffort(ClaimedInterface claimed, String deliveredPath) {
        String claimedPath = claimed.claimedPath();
        try {
            sftpTemplate.execute(session -> {
                try {
                    session.remove(claimedPath);
                    removeEmptyProcessingFolders(session, claimed);
                } catch (IOException | RuntimeException ex) {
                    if (isMissingFileError(ex)) {
                        removeEmptyProcessingFolders(session, claimed);
                        return null;
                    }
                    if (SftpSessionRetrySupport.isRecoverableTransportError(ex)) {
                        session.dirty();
                    }
                    LOGGER.warn("Delivered converted XML to {} but failed to remove original claim {} on retry: {}",
                            deliveredPath, claimedPath, ex.getMessage());
                }
                return null;
            });
        } catch (RuntimeException ex) {
            LOGGER.warn("Delivered converted XML to {} but failed to obtain fresh SFTP session to remove original claim {}: {}",
                    deliveredPath, claimedPath, ex.getMessage());
        }
    }

    // "order_1.xml" failed at 15:51:03 -> "order_1_2026-12-10_15-51-03": the folder for the file and its .error.txt
    static String failureFolderName(String filename, Instant failedAt) {
        String dated = withLocalTime(filename, failedAt);
        int dot = dated.lastIndexOf('.');
        return dot > 0 ? dated.substring(0, dot) : dated;
    }

    private void writeErrorNoteBestEffort(
            Session<SftpClient.DirEntry> session,
            ClaimedInterface claimed,
            String reason,
            String destination
    ) {
        try {
            byte[] noteBytes = buildErrorNote(claimed, reason, clock.instant()).getBytes(StandardCharsets.UTF_8);
            session.write(new ByteArrayInputStream(noteBytes), destination + ERROR_NOTE_SUFFIX);
        } catch (IOException | RuntimeException noteEx) {
            if (SftpSessionRetrySupport.isRecoverableTransportError(noteEx)) {
                session.dirty();
            }
            LOGGER.warn("Moved {} to {} in error/, but failed to write companion error note: {}",
                    claimed.claimedPath(), destination, noteEx.getMessage());
        }
    }

    private static InterfacePayloadTooLargeException payloadTooLarge(String filename, long maxBytes) {
        return new InterfacePayloadTooLargeException(
                "Interface file '" + filename + "' exceeds maximum allowed size of " + maxBytes + " bytes");
    }

    private static InterfacePayloadTooLargeException findPayloadTooLarge(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof InterfacePayloadTooLargeException tooLarge) {
                return tooLarge;
            }
            current = current.getCause();
        }
        return null;
    }

    /**
     * In-memory stream that enforces {@code maxBytes} before buffering to prevent OOM crash loops
     * and avoids a second full array allocation when pre-sized from SFTP {@code stat()}.
     */
    private static final class BoundedByteArrayOutputStream extends ByteArrayOutputStream {

        private final long maxBytes;
        private final String filename;
        private long written;

        BoundedByteArrayOutputStream(int initialCapacity, long maxBytes, String filename) {
            super(Math.max(0, initialCapacity));
            this.maxBytes = maxBytes;
            this.filename = filename;
        }

        @Override
        public synchronized void write(int b) {
            checkLimit(1);
            super.write(b);
            written++;
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            checkLimit(len);
            super.write(b, off, len);
            written += len;
        }

        synchronized byte[] toExactByteArray() {
            if (count == buf.length) {
                return buf;
            }
            return super.toByteArray();
        }

        private void checkLimit(int incomingBytes) {
            if (incomingBytes > maxBytes - written) {
                throw payloadTooLarge(filename, maxBytes);
            }
        }
    }
}
