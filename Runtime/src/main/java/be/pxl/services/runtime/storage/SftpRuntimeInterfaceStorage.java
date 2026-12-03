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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.RuntimeStorageException;

import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.ERROR_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.ERROR_NOTE_SUFFIX;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.INCOMING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.PROCESSED_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.PROCESSING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildClaimedFilename;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildCollisionFreeName;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildConvertedTempFilename;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildErrorNote;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.extractModifyTime;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.extractOriginalFilename;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isAlreadyExistsError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isDirectory;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isEligibleXmlFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isSafeSegment;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isStaleConvertedTempFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isStaleProcessingFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.normalizeRoot;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.shortToken;

/**
 * SFTP-backed implementation of {@link RuntimeInterfaceStorage} using atomic SFTP rename
 * claims for multi-instance safety across Kubernetes replicas.
 *
 * <p>Layout under {@code sftp.runtime.remote-dir}:
 * {@code /Clients/<customer>/<messageType>/{incoming,processing,processed,error}/}
 */
@Service
public class SftpRuntimeInterfaceStorage implements RuntimeInterfaceStorage {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpRuntimeInterfaceStorage.class);
    private static final String CLAIMED_REQUIRED_MESSAGE = "claimed must not be null";
    private static final Duration MISSING_ROOT_WARN_INTERVAL = Duration.ofSeconds(60);
    private static final Duration VERIFIED_DIR_TTL = Duration.ofMinutes(5);
    private static final int MAX_VERIFIED_DIRECTORIES = 1_024;
    static final int MAX_BACKLOG_OBSERVATION_COUNT = 10_000;
    private static final DateTimeFormatter UTC_DATE_PARTITION =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final Comparator<IncomingInterface> OLDEST_FIRST = Comparator
            .comparing(IncomingInterface::lastModified)
            .thenComparing(IncomingInterface::remotePath);

    private final SftpRemoteFileTemplate sftpTemplate;
    private final String clientsRoot;
    private final long maxFileSizeBytes;
    private final int maxScanEntries;
    private final ProcessedMode processedMode;
    private final Clock clock;
    private final AtomicInteger customerCursor = new AtomicInteger(0);
    private final AtomicInteger staleCustomerCursor = new AtomicInteger(0);
    private final AtomicInteger observedBacklogCount = new AtomicInteger(0);
    private final AtomicReference<Instant> lastMissingRootWarnAt = new AtomicReference<>();
    private final AtomicBoolean warnedDeleteModeDelivery = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, Instant> verifiedDirectories = new ConcurrentHashMap<>();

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
            String clientsRoot,
            long maxFileSizeBytes,
            Clock clock
    ) {
        this(sftpTemplate, clientsRoot, maxFileSizeBytes,
                RuntimePollerProperties.DEFAULT_MAX_SCAN_ENTRIES, ProcessedMode.FLAT, clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String clientsRoot,
            long maxFileSizeBytes,
            int maxScanEntries,
            Clock clock
    ) {
        this(sftpTemplate, clientsRoot, maxFileSizeBytes, maxScanEntries, ProcessedMode.FLAT, clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String clientsRoot,
            long maxFileSizeBytes,
            int maxScanEntries,
            boolean partitionProcessedByDate,
            Clock clock
    ) {
        this(sftpTemplate, clientsRoot, maxFileSizeBytes, maxScanEntries,
                partitionProcessedByDate ? ProcessedMode.DATE_PARTITIONED : ProcessedMode.FLAT, clock);
    }

    SftpRuntimeInterfaceStorage(
            SftpRemoteFileTemplate sftpTemplate,
            String clientsRoot,
            long maxFileSizeBytes,
            int maxScanEntries,
            ProcessedMode processedMode,
            Clock clock
    ) {
        this.sftpTemplate = sftpTemplate;
        this.clientsRoot = normalizeRoot(clientsRoot);
        this.maxFileSizeBytes = maxFileSizeBytes > 0
                ? maxFileSizeBytes
                : RuntimeSftpProperties.DEFAULT_MAX_FILE_SIZE_BYTES;
        this.maxScanEntries = maxScanEntries > 0
                ? maxScanEntries
                : RuntimePollerProperties.DEFAULT_MAX_SCAN_ENTRIES;
        this.processedMode = processedMode != null ? processedMode : ProcessedMode.FLAT;
        this.clock = clock;
    }

    @Override
    public int lastObservedBacklogCount() {
        return observedBacklogCount.get();
    }

    @Override
    public List<IncomingInterface> listReadyIncoming(Duration minFileAge) {
        Duration effectiveAge = (minFileAge == null || minFileAge.isNegative()) ? Duration.ZERO : minFileAge;
        Instant cutoff = clock.instant().minus(effectiveAge);
        try {
            List<IncomingInterface> result =
                    SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> scanIncoming(session, cutoff));
            return result != null ? result : List.of();
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to list incoming interfaces under " + clientsRoot, ex);
        }
    }

    @Override
    public Optional<ClaimedInterface> tryClaim(IncomingInterface candidate, String instanceId) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        String processingDir = joinPath(candidate.baseDir(), PROCESSING_DIR);
        String claimedPath = joinPath(
                processingDir, buildClaimedFilename(candidate.filename(), clock.instant()));
        try {
            boolean claimed = Boolean.TRUE.equals(
                    SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                        ensureDirectoryExists(session, processingDir);
                        return renameClaimAtomically(session, candidate.remotePath(), claimedPath);
                    }));
            return claimed
                    ? Optional.of(new ClaimedInterface(
                            candidate.customer(), candidate.messageType(), candidate.filename(), candidate.baseDir(), claimedPath))
                    : Optional.empty();
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to claim incoming interface " + candidate.remotePath(), ex);
        }
    }

    @Override
    public byte[] readBytes(ClaimedInterface claimed) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        try {
            byte[] bytes = SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                int initialCapacity = verifyRemoteSizeWithinLimit(session, claimed);
                BoundedByteArrayOutputStream output =
                        new BoundedByteArrayOutputStream(initialCapacity, maxFileSizeBytes, claimed.filename());
                session.read(claimed.claimedPath(), output);
                return output.toExactByteArray();
            });
            return bytes != null ? bytes : new byte[0];
        } catch (Exception ex) {
            InterfacePayloadTooLargeException tooLarge = findPayloadTooLarge(ex);
            if (tooLarge != null) {
                throw tooLarge;
            }
            throw new RuntimeStorageException("Failed to read claimed interface " + claimed.claimedPath(), ex);
        }
    }

    @Override
    public void moveToProcessed(ClaimedInterface claimed) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        if (processedMode == ProcessedMode.DELETE) {
            deleteClaimed(claimed);
            return;
        }
        String processedRoot = joinPath(claimed.baseDir(), PROCESSED_DIR);
        boolean partitioned = (processedMode == ProcessedMode.DATE_PARTITIONED);
        String targetDir = partitioned
                ? joinPath(processedRoot, UTC_DATE_PARTITION.format(clock.instant()))
                : processedRoot;
        try {
            SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                renameIntoEnsuredDirectory(
                        session, claimed.claimedPath(), partitioned ? processedRoot : null, targetDir, claimed.filename());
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

        String processedRoot = joinPath(claimed.baseDir(), PROCESSED_DIR);
        boolean partitioned = (processedMode == ProcessedMode.DATE_PARTITIONED);
        String targetDir = partitioned
                ? joinPath(processedRoot, UTC_DATE_PARTITION.format(clock.instant()))
                : processedRoot;
        String processingDir = joinPath(claimed.baseDir(), PROCESSING_DIR);

        try {
            return SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                String tempPath = joinPath(processingDir, buildConvertedTempFilename(claimed.filename(), clock.instant()));
                ensureDirectoryExists(session, processingDir);
                session.write(new ByteArrayInputStream(convertedXml), tempPath);
                Optional<String> destination;
                try {
                    destination = renameIntoEnsuredDirectory(
                            session, tempPath, partitioned ? processedRoot : null, targetDir, claimed.filename());
                } catch (IOException | RuntimeException ex) {
                    removeBestEffort(session, tempPath);
                    throw ex;
                }
                if (destination.isEmpty()) {
                    removeBestEffort(session, tempPath);
                    throw new IOException("Converted temp file disappeared before rename into " + targetDir);
                }
                removeClaimedBestEffort(session, claimed.claimedPath(), destination.get());
                return destination.get();
            });
        } catch (Exception ex) {
            throw new RuntimeStorageException(
                    "Failed to deliver converted XML for " + claimed.claimedPath() + " to processed/", ex);
        }
    }

    private void removeBestEffort(Session<SftpClient.DirEntry> session, String remotePath) {
        try {
            session.remove(remotePath);
        } catch (IOException ex) {
            if (!isMissingFileError(ex)) {
                LOGGER.debug("Best-effort cleanup failed for {}: {}", remotePath, ex.getMessage());
            }
        }
    }

    private void removeClaimedBestEffort(
            Session<SftpClient.DirEntry> session,
            String claimedPath,
            String deliveredPath
    ) {
        try {
            session.remove(claimedPath);
        } catch (IOException ex) {
            if (!isMissingFileError(ex)) {
                LOGGER.warn("Delivered converted XML to {} but failed to remove original claim {}: {}",
                        deliveredPath, claimedPath, ex.getMessage());
            }
        }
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
                return null;
            });
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to delete processed interface " + claimed.claimedPath(), ex);
        }
    }

    @Override
    public void moveToError(ClaimedInterface claimed, String reason) {
        Objects.requireNonNull(claimed, CLAIMED_REQUIRED_MESSAGE);
        String errorDir = joinPath(claimed.baseDir(), ERROR_DIR);
        try {
            SftpSessionRetrySupport.executeWithRetry(sftpTemplate, session -> {
                Optional<String> destination =
                        renameIntoEnsuredDirectory(session, claimed.claimedPath(), null, errorDir, claimed.filename());
                destination.ifPresent(dest -> writeErrorNoteBestEffort(session, claimed, reason, dest));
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
                    sftpTemplate, session -> scanAndRecoverStale(session, staleCutoff));
            return recovered != null ? recovered : 0;
        } catch (Exception ex) {
            throw new RuntimeStorageException("Failed to recover stale claims under " + clientsRoot, ex);
        }
    }

    private List<IncomingInterface> scanIncoming(Session<SftpClient.DirEntry> session, Instant cutoff)
            throws IOException {
        Optional<List<String>> customersOpt = listRootCustomers(session);
        if (customersOpt.isEmpty() || customersOpt.get().isEmpty()) {
            observedBacklogCount.set(0);
            return List.of();
        }
        List<String> customers = customersOpt.get();
        int customerCount = customers.size();
        int startOffset = Math.floorMod(customerCursor.getAndIncrement(), customerCount);
        int perCustomerBudget = customerCount > 1
                ? Math.max(1, (maxScanEntries + customerCount - 1) / customerCount)
                : maxScanEntries;
        int observationCap = Math.max(maxScanEntries, MAX_BACKLOG_OBSERVATION_COUNT);
        int[] observedTotal = { 0 };

        List<IncomingInterface> ready = new ArrayList<>(Math.min(maxScanEntries, 64));
        for (int i = 0; i < customerCount && observedTotal[0] < observationCap; i++) {
            String customer = customers.get((startOffset + i) % customerCount);
            int remaining = Math.max(0, maxScanEntries - ready.size());
            int customerLimit = Math.min(remaining, perCustomerBudget);
            scanCustomerIncoming(session, customer, cutoff, ready, customerLimit, observedTotal, observationCap);
        }
        observedBacklogCount.set(observedTotal[0]);
        ready.sort(OLDEST_FIRST);
        return ready;
    }

    private void scanCustomerIncoming(
            Session<SftpClient.DirEntry> session,
            String customer,
            Instant cutoff,
            List<IncomingInterface> ready,
            int maxForCustomer,
            int[] observedTotal,
            int observationCap
    ) {
        String customerDir = joinPath(clientsRoot, customer);
        int targetSize = ready.size() + maxForCustomer;
        try {
            List<String> messageTypes = listSafeSubdirectories(session, customerDir);
            if (messageTypes.isEmpty()) {
                return;
            }
            int perTypeBudget = messageTypes.size() > 1
                    ? Math.max(1, (maxForCustomer + messageTypes.size() - 1) / messageTypes.size())
                    : maxForCustomer;
            for (String messageType : messageTypes) {
                if (observedTotal[0] >= observationCap) {
                    break;
                }
                int remaining = Math.max(0, targetSize - ready.size());
                int typeLimit = Math.min(remaining, perTypeBudget);
                collectIncomingFilesSafely(
                        session, customer, messageType, joinPath(customerDir, messageType),
                        cutoff, ready, typeLimit, observedTotal, observationCap);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping customer directory {} due to SFTP read error: {}", customerDir, ex.getMessage());
        }
    }

    private void collectIncomingFilesSafely(
            Session<SftpClient.DirEntry> session,
            String customer,
            String messageType,
            String baseDir,
            Instant cutoff,
            List<IncomingInterface> ready,
            int maxEntries,
            int[] observedTotal,
            int observationCap
    ) {
        String incomingDir = joinPath(baseDir, INCOMING_DIR);
        int targetSize = ready.size() + maxEntries;
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                collectIncomingViaStreamingReadDir(
                        sftpClient, customer, messageType, baseDir, incomingDir,
                        cutoff, ready, targetSize, observedTotal, observationCap);
                return;
            }
            for (SftpClient.DirEntry entry : listDirectoryEntries(session, incomingDir)) {
                if (ready.size() >= targetSize && observedTotal[0] >= observationCap) {
                    break;
                }
                collectOrCountEligible(
                        entry, customer, messageType, baseDir, incomingDir,
                        cutoff, ready, targetSize, observedTotal, observationCap);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping incoming directory {} due to SFTP read error: {}", incomingDir, ex.getMessage());
        }
    }

    /**
     * Streams SFTP directory entries via {@link SftpClient#openDir} + {@link SftpClient#listDir}:
     * caps {@link IncomingInterface} allocations at {@code targetSize} for bounded heap while
     * counting remaining eligible entries up to {@code observationCap} so KEDA and Prometheus
     * alerts observe true backlog depth above the local buffer cap.
     */
    private void collectIncomingViaStreamingReadDir(
            SftpClient sftpClient,
            String customer,
            String messageType,
            String baseDir,
            String incomingDir,
            Instant cutoff,
            List<IncomingInterface> ready,
            int targetSize,
            int[] observedTotal,
            int observationCap
    ) throws IOException {
        try (SftpClient.CloseableHandle handle = sftpClient.openDir(incomingDir)) {
            for (SftpClient.DirEntry entry : sftpClient.listDir(handle)) {
                if (ready.size() >= targetSize && observedTotal[0] >= observationCap) {
                    break;
                }
                collectOrCountEligible(
                        entry, customer, messageType, baseDir, incomingDir,
                        cutoff, ready, targetSize, observedTotal, observationCap);
            }
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                return;
            }
            throw ex;
        }
    }

    private static void collectOrCountEligible(
            SftpClient.DirEntry entry,
            String customer,
            String messageType,
            String baseDir,
            String incomingDir,
            Instant cutoff,
            List<IncomingInterface> ready,
            int targetSize,
            int[] observedTotal,
            int observationCap
    ) {
        if (!isEligibleXmlFile(entry, cutoff)) {
            return;
        }
        if (observedTotal[0] < observationCap) {
            observedTotal[0]++;
        }
        if (ready.size() < targetSize) {
            String filename = entry.getFilename();
            Instant modifiedAt = extractModifyTime(entry).orElse(Instant.EPOCH);
            ready.add(new IncomingInterface(
                    customer, messageType, filename, baseDir, joinPath(incomingDir, filename), modifiedAt));
        }
    }

    private int scanAndRecoverStale(Session<SftpClient.DirEntry> session, Instant staleCutoff) throws IOException {
        Optional<List<String>> customersOpt = listRootCustomers(session);
        if (customersOpt.isEmpty() || customersOpt.get().isEmpty()) {
            return 0;
        }
        List<String> customers = customersOpt.get();
        int customerCount = customers.size();
        int startOffset = Math.floorMod(staleCustomerCursor.getAndIncrement(), customerCount);
        int total = 0;
        for (int i = 0; i < customerCount && total < maxScanEntries; i++) {
            String customer = customers.get((startOffset + i) % customerCount);
            total += recoverCustomerStale(session, customer, staleCutoff, maxScanEntries - total);
        }
        return total;
    }

    private int recoverCustomerStale(
            Session<SftpClient.DirEntry> session,
            String customer,
            Instant staleCutoff,
            int remainingBudget
    ) {
        String customerDir = joinPath(clientsRoot, customer);
        int recovered = 0;
        try {
            for (String messageType : listSafeSubdirectories(session, customerDir)) {
                if (recovered >= remainingBudget) {
                    break;
                }
                recovered += recoverStaleInBaseDirSafely(
                        session, joinPath(customerDir, messageType), staleCutoff, remainingBudget - recovered);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping stale-claim scan for {} due to SFTP error: {}", customerDir, ex.getMessage());
        }
        return recovered;
    }

    private int recoverStaleInBaseDirSafely(
            Session<SftpClient.DirEntry> session,
            String baseDir,
            Instant staleCutoff,
            int maxRecoveries
    ) {
        String processingDir = joinPath(baseDir, PROCESSING_DIR);
        String incomingDir = joinPath(baseDir, INCOMING_DIR);
        int recovered = 0;
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                return recoverStaleViaStreamingReadDir(
                        session, sftpClient, processingDir, incomingDir, staleCutoff, maxRecoveries);
            }
            int tempCleaned = 0;
            for (SftpClient.DirEntry entry : listDirectoryEntries(session, processingDir)) {
                if (recovered >= maxRecoveries) {
                    break;
                }
                if (isStaleProcessingFile(entry, staleCutoff)
                        && recoverSingleClaim(session, processingDir, incomingDir, entry)) {
                    recovered++;
                } else if (tempCleaned < maxRecoveries
                        && isStaleConvertedTempFile(entry, staleCutoff)
                        && removeOrphanedTempFile(session, processingDir, entry)) {
                    tempCleaned++;
                }
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping stale-claim scan for {} due to SFTP error: {}", processingDir, ex.getMessage());
        }
        return recovered;
    }

    private int recoverStaleViaStreamingReadDir(
            Session<SftpClient.DirEntry> session,
            SftpClient sftpClient,
            String processingDir,
            String incomingDir,
            Instant staleCutoff,
            int maxRecoveries
    ) throws IOException {
        int recovered = 0;
        int tempCleaned = 0;
        try (SftpClient.CloseableHandle handle = sftpClient.openDir(processingDir)) {
            for (SftpClient.DirEntry entry : sftpClient.listDir(handle)) {
                if (recovered >= maxRecoveries) {
                    break;
                }
                if (isStaleProcessingFile(entry, staleCutoff)
                        && recoverSingleClaim(session, processingDir, incomingDir, entry)) {
                    recovered++;
                } else if (tempCleaned < maxRecoveries
                        && isStaleConvertedTempFile(entry, staleCutoff)
                        && removeOrphanedTempFile(session, processingDir, entry)) {
                    tempCleaned++;
                }
            }
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                return 0;
            }
            throw ex;
        }
        return recovered;
    }

    private boolean removeOrphanedTempFile(
            Session<SftpClient.DirEntry> session,
            String processingDir,
            SftpClient.DirEntry entry
    ) {
        String tempPath = joinPath(processingDir, entry.getFilename());
        try {
            session.remove(tempPath);
            LOGGER.warn("Removed stale orphaned converted temp file {}", tempPath);
            return true;
        } catch (IOException ex) {
            if (!isMissingFileError(ex)) {
                LOGGER.warn("Failed to remove stale converted temp file {}: {}", tempPath, ex.getMessage());
            }
            return false;
        }
    }

    private boolean recoverSingleClaim(
            Session<SftpClient.DirEntry> session,
            String processingDir,
            String incomingDir,
            SftpClient.DirEntry entry
    ) throws IOException {
        String sourcePath = joinPath(processingDir, entry.getFilename());
        String originalFilename = extractOriginalFilename(entry.getFilename());
        if (!isSafeSegment(originalFilename)) {
            LOGGER.warn("Skipping stale claim {} because extracted original filename '{}' is unsafe",
                    sourcePath, originalFilename);
            return false;
        }
        ensureDirectoryExists(session, incomingDir);
        Optional<String> recoveredPath = renameWithoutOverwrite(session, sourcePath, incomingDir, originalFilename);
        if (recoveredPath.isPresent()) {
            LOGGER.warn("Recovered stale claim {} back to {}", sourcePath, recoveredPath.get());
            return true;
        }
        return false;
    }

    /**
     * Renames {@code sourcePath} into {@code targetDir} without ever overwriting an existing file.
     * Uses direct {@link SftpClient#rename(String, String)} (no {@code CopyMode.Overwrite}) when
     * backed by a real SFTP session, falling back to a collision-free name if the target exists.
     */
    private Optional<String> renameWithoutOverwrite(
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String targetDir,
            String filename
    ) throws IOException {
        String primaryTarget = joinPath(targetDir, filename);
        if (session.getClientInstance() instanceof SftpClient sftpClient) {
            return renameDirectWithoutOverwrite(sftpClient, sourcePath, targetDir, filename, primaryTarget);
        }
        String target = session.exists(primaryTarget)
                ? joinPath(targetDir, buildCollisionFreeName(filename, clock.millis(), shortToken()))
                : primaryTarget;
        return renameClaimAtomically(session, sourcePath, target) ? Optional.of(target) : Optional.empty();
    }

    private Optional<String> renameDirectWithoutOverwrite(
            SftpClient sftpClient,
            String sourcePath,
            String targetDir,
            String filename,
            String primaryTarget
    ) throws IOException {
        try {
            sftpClient.rename(sourcePath, primaryTarget);
            return Optional.of(primaryTarget);
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                return Optional.empty();
            }
            if (!isAlreadyExistsError(ex)) {
                throw ex;
            }
            String collisionFreeTarget = joinPath(targetDir, buildCollisionFreeName(filename, clock.millis(), shortToken()));
            try {
                sftpClient.rename(sourcePath, collisionFreeTarget);
                return Optional.of(collisionFreeTarget);
            } catch (IOException retryEx) {
                if (isMissingFileError(retryEx)) {
                    LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                    return Optional.empty();
                }
                throw retryEx;
            }
        }
    }

    private boolean renameClaimAtomically(Session<SftpClient.DirEntry> session, String sourcePath, String targetPath)
            throws IOException {
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                sftpClient.rename(sourcePath, targetPath);
            } else {
                session.rename(sourcePath, targetPath);
            }
            return true;
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                return false;
            }
            throw ex;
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

    private void writeErrorNoteBestEffort(
            Session<SftpClient.DirEntry> session,
            ClaimedInterface claimed,
            String reason,
            String destination
    ) {
        try {
            byte[] noteBytes = buildErrorNote(claimed, reason, clock.instant()).getBytes(StandardCharsets.UTF_8);
            session.write(new ByteArrayInputStream(noteBytes), destination + ERROR_NOTE_SUFFIX);
        } catch (IOException noteEx) {
            LOGGER.warn("Moved {} to {} in error/, but failed to write companion error note: {}",
                    claimed.claimedPath(), destination, noteEx.getMessage());
        }
    }

    private Optional<List<String>> listRootCustomers(Session<SftpClient.DirEntry> session) throws IOException {
        try {
            return Optional.of(listSafeSubdirectories(session, clientsRoot));
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                warnMissingClientsRootThrottled();
                return Optional.empty();
            }
            throw ex;
        }
    }

    private void warnMissingClientsRootThrottled() {
        Instant now = clock.instant();
        Instant lastWarn = lastMissingRootWarnAt.get();
        if ((lastWarn == null || !now.isBefore(lastWarn.plus(MISSING_ROOT_WARN_INTERVAL)))
                && lastMissingRootWarnAt.compareAndSet(lastWarn, now)) {
            LOGGER.warn("Configured SFTP clients root '{}' does not exist on sftp-runtime; "
                    + "verify SFTP_RUNTIME_REMOTE_DIR", clientsRoot);
        }
    }

    private SftpClient.DirEntry[] listDirectoryEntries(Session<SftpClient.DirEntry> session, String dirPath)
            throws IOException {
        try {
            SftpClient.DirEntry[] entries = session.list(dirPath);
            return entries != null ? entries : new SftpClient.DirEntry[0];
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                return new SftpClient.DirEntry[0];
            }
            throw ex;
        }
    }

    private List<String> listSafeSubdirectories(Session<SftpClient.DirEntry> session, String parentDir)
            throws IOException {
        SftpClient.DirEntry[] entries = session.list(parentDir);
        if (entries == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (SftpClient.DirEntry entry : entries) {
            String name = entry.getFilename();
            if (isDirectory(entry) && isSafeSegment(name)) {
                names.add(name);
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    private Optional<String> renameIntoEnsuredDirectory(
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String parentDir,
            String targetDir,
            String filename
    ) throws IOException {
        boolean usedParentCache = parentDir != null && ensureDirectoryExists(session, parentDir);
        boolean usedCache = ensureDirectoryExists(session, targetDir);
        Optional<String> destination = renameWithoutOverwrite(session, sourcePath, targetDir, filename);
        if (destination.isEmpty() && (usedCache || usedParentCache)) {
            if (parentDir != null) {
                verifiedDirectories.remove(parentDir);
                ensureDirectoryExists(session, parentDir);
            }
            verifiedDirectories.remove(targetDir);
            ensureDirectoryExists(session, targetDir);
            destination = renameWithoutOverwrite(session, sourcePath, targetDir, filename);
        }
        return destination;
    }

    private boolean ensureDirectoryExists(Session<SftpClient.DirEntry> session, String dirPath) throws IOException {
        Instant now = clock.instant();
        Instant expiresAt = verifiedDirectories.get(dirPath);
        if (expiresAt != null && now.isBefore(expiresAt)) {
            return true;
        }
        if (session.exists(dirPath)) {
            rememberVerifiedDirectory(dirPath, now);
            return false;
        }
        try {
            session.mkdir(dirPath);
        } catch (IOException ex) {
            if (!session.exists(dirPath)) {
                throw ex;
            }
        }
        rememberVerifiedDirectory(dirPath, now);
        return false;
    }

    private void rememberVerifiedDirectory(String dirPath, Instant now) {
        if (verifiedDirectories.size() >= MAX_VERIFIED_DIRECTORIES && !verifiedDirectories.containsKey(dirPath)) {
            verifiedDirectories.entrySet().removeIf(entry -> !now.isBefore(entry.getValue()));
            if (verifiedDirectories.size() >= MAX_VERIFIED_DIRECTORIES) {
                verifiedDirectories.clear();
            }
        }
        verifiedDirectories.put(dirPath, now.plus(VERIFIED_DIR_TTL));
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
