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
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isEligibleXmlFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;

/**
 * Bounded streaming scanner for ready customer XML files in {@code incoming/} directories
 * with fair round-robin customer rotation and uncapped backlog observation for KEDA/alerts.
 */
final class SftpIncomingScanner {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpIncomingScanner.class);
    static final int MAX_BACKLOG_OBSERVATION_COUNT = 10_000;
    private static final Comparator<IncomingInterface> OLDEST_FIRST = Comparator
            .comparing(IncomingInterface::lastModified)
            .thenComparing(IncomingInterface::remotePath);

    private final SftpDirectoryOperations directoryOps;
    private final String clientsRoot;
    private final int maxScanEntries;
    private final AtomicInteger customerCursor = new AtomicInteger(0);
    private final AtomicInteger observedBacklogCount = new AtomicInteger(0);

    SftpIncomingScanner(SftpDirectoryOperations directoryOps, String clientsRoot, int maxScanEntries) {
        this.directoryOps = directoryOps;
        this.clientsRoot = clientsRoot;
        this.maxScanEntries = maxScanEntries;
    }

    int lastObservedBacklogCount() {
        return observedBacklogCount.get();
    }

    List<IncomingInterface> scanIncoming(Session<SftpClient.DirEntry> session, Instant cutoff) throws IOException {
        Optional<List<String>> customersOpt = directoryOps.listRootCustomers(session);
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
            List<String> messageTypes = directoryOps.listSafeSubdirectories(session, customerDir);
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
            for (SftpClient.DirEntry entry : directoryOps.listDirectoryEntries(session, incomingDir)) {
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
}
