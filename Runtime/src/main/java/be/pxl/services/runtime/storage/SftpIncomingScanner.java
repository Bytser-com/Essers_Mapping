package be.pxl.services.runtime.storage;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.file.remote.session.Session;

import be.pxl.services.runtime.domain.IncomingInterface;

import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.INCOMING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.extractModifyTime;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isEligibleIncomingFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;

/**
 * Bounded streaming scanner for ready customer interface files in {@code incoming/} directories
 * with fair round-robin customer rotation and uncapped backlog observation for KEDA/alerts.
 */
final class SftpIncomingScanner {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpIncomingScanner.class);
    static final int MAX_BACKLOG_OBSERVATION_COUNT = 10_000;
    private static final Comparator<IncomingInterface> OLDEST_FIRST = Comparator
            .comparing(IncomingInterface::lastModified)
            .thenComparing(IncomingInterface::remotePath);

    private final SftpDirectoryOperations directoryOps;
    private final String rootDir;
    private final int maxScanEntries;
    private final List<String> allowedExtensions;
    private final AtomicInteger customerCursor = new AtomicInteger(0);
    private final AtomicInteger observedBacklogCount = new AtomicInteger(0);

    SftpIncomingScanner(
            SftpDirectoryOperations directoryOps,
            String rootDir,
            int maxScanEntries,
            List<String> allowedExtensions
    ) {
        this.directoryOps = directoryOps;
        this.rootDir = rootDir;
        this.maxScanEntries = maxScanEntries;
        this.allowedExtensions = List.copyOf(allowedExtensions);
    }

    int lastObservedBacklogCount() {
        return observedBacklogCount.get();
    }

    List<IncomingInterface> scanIncoming(Session<SftpClient.DirEntry> session, Instant cutoff) throws IOException {
        Optional<List<String>> customersOpt = directoryOps.listStageCustomers(session, INCOMING_DIR);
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

        ScanState state = new ScanState(cutoff, Math.max(maxScanEntries, MAX_BACKLOG_OBSERVATION_COUNT), maxScanEntries);
        for (int i = 0; i < customerCount && !state.reachedObservationCap(); i++) {
            String customer = customers.get((startOffset + i) % customerCount);
            int remaining = Math.max(0, maxScanEntries - state.readyCount());
            int customerLimit = Math.min(remaining, perCustomerBudget);
            scanCustomerIncoming(session, customer, customerLimit, state);
        }
        observedBacklogCount.set(state.observedTotal);
        state.ready.sort(OLDEST_FIRST);
        return state.ready;
    }

    private void scanCustomerIncoming(
            Session<SftpClient.DirEntry> session,
            String customer,
            int maxForCustomer,
            ScanState state
    ) {
        String customerDir = joinPath(joinPath(rootDir, INCOMING_DIR), customer);
        int targetSize = state.readyCount() + maxForCustomer;
        try {
            List<String> messageTypes = directoryOps.listSafeSubdirectories(session, customerDir);
            if (messageTypes.isEmpty()) {
                return;
            }
            int perTypeBudget = messageTypes.size() > 1
                    ? Math.max(1, (maxForCustomer + messageTypes.size() - 1) / messageTypes.size())
                    : maxForCustomer;
            for (String messageType : messageTypes) {
                if (state.reachedObservationCap()) {
                    break;
                }
                int remaining = Math.max(0, targetSize - state.readyCount());
                int typeLimit = Math.min(remaining, perTypeBudget);
                IncomingLocation location = new IncomingLocation(
                        customer, messageType, joinPath(customerDir, messageType));
                collectIncomingFilesSafely(session, location, typeLimit, state);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping customer directory {} due to SFTP read error: {}", customerDir, ex.getMessage());
        }
    }

    private void collectIncomingFilesSafely(
            Session<SftpClient.DirEntry> session,
            IncomingLocation location,
            int maxEntries,
            ScanState state
    ) {
        int targetSize = state.readyCount() + maxEntries;
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                collectIncomingViaStreamingReadDir(sftpClient, location, targetSize, state);
                return;
            }
            for (SftpClient.DirEntry entry : directoryOps.listDirectoryEntries(session, location.incomingDir())) {
                if (state.reachedLimits(targetSize)) {
                    break;
                }
                collectOrCountEligible(entry, location, targetSize, state);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping incoming directory {} due to SFTP read error: {}",
                    location.incomingDir(), ex.getMessage());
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
            IncomingLocation location,
            int targetSize,
            ScanState state
    ) throws IOException {
        try (SftpClient.CloseableHandle handle = sftpClient.openDir(location.incomingDir())) {
            for (SftpClient.DirEntry entry : sftpClient.listDir(handle)) {
                if (state.reachedLimits(targetSize)) {
                    break;
                }
                collectOrCountEligible(entry, location, targetSize, state);
            }
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                return;
            }
            throw ex;
        }
    }

    private void collectOrCountEligible(
            SftpClient.DirEntry entry,
            IncomingLocation location,
            int targetSize,
            ScanState state
    ) {
        if (!isEligibleIncomingFile(entry, state.cutoff, allowedExtensions)) {
            return;
        }
        state.recordEligible();
        if (state.readyCount() < targetSize) {
            String filename = entry.getFilename();
            Instant modifiedAt = extractModifyTime(entry).orElse(Instant.EPOCH);
            state.ready.add(new IncomingInterface(
                    location.customer(),
                    location.messageType(),
                    filename,
                    joinPath(location.incomingDir(), filename),
                    modifiedAt));
        }
    }

    private record IncomingLocation(String customer, String messageType, String incomingDir) {
    }

    private static final class ScanState {

        private final Instant cutoff;
        private final int observationCap;
        private final List<IncomingInterface> ready;
        private int observedTotal;

        private ScanState(Instant cutoff, int observationCap, int maxScanEntries) {
            this.cutoff = cutoff;
            this.observationCap = observationCap;
            this.ready = new ArrayList<>(Math.min(maxScanEntries, 64));
        }

        private int readyCount() {
            return ready.size();
        }

        private boolean reachedObservationCap() {
            return observedTotal >= observationCap;
        }

        private boolean reachedLimits(int targetSize) {
            return ready.size() >= targetSize && reachedObservationCap();
        }

        private void recordEligible() {
            if (observedTotal < observationCap) {
                observedTotal++;
            }
        }
    }
}
