package be.pxl.services.runtime.storage;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.file.remote.session.Session;

import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.INCOMING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.PROCESSING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.stageDir;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.extractOriginalFilename;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isSafeSegment;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isStaleConvertedTempFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isStaleProcessingFile;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;

/**
 * Bounded stale-claim recovery and orphaned {@code .converted.tmp} cleanup across
 * customer {@code processing/} directories using streaming SFTP reads.
 */
final class SftpStaleClaimRecovery {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpStaleClaimRecovery.class);

    private final SftpDirectoryOperations directoryOps;
    private final String rootDir;
    private final int maxScanEntries;
    private final AtomicInteger staleCustomerCursor = new AtomicInteger(0);

    SftpStaleClaimRecovery(SftpDirectoryOperations directoryOps, String rootDir, int maxScanEntries) {
        this.directoryOps = directoryOps;
        this.rootDir = rootDir;
        this.maxScanEntries = maxScanEntries;
    }

    int scanAndRecoverStale(Session<SftpClient.DirEntry> session, Instant staleCutoff) throws IOException {
        Optional<List<String>> customersOpt = directoryOps.listStageCustomers(session, PROCESSING_DIR);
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
        String customerDir = joinPath(joinPath(rootDir, PROCESSING_DIR), customer);
        int recovered = 0;
        try {
            for (String messageType : directoryOps.listSafeSubdirectories(session, customerDir)) {
                if (recovered >= remainingBudget) {
                    break;
                }
                recovered += recoverStaleClaimsSafely(
                        session, joinPath(customerDir, messageType),
                        stageDir(rootDir, INCOMING_DIR, customer, messageType),
                        staleCutoff, remainingBudget - recovered);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping stale-claim scan for {} due to SFTP error: {}", customerDir, ex.getMessage());
        }
        return recovered;
    }

    private int recoverStaleClaimsSafely(
            Session<SftpClient.DirEntry> session,
            String processingDir,
            String incomingDir,
            Instant staleCutoff,
            int maxRecoveries
    ) {
        int recovered;
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                recovered = recoverStaleViaStreamingReadDir(
                        session, sftpClient, processingDir, incomingDir, staleCutoff, maxRecoveries);
            } else {
                recovered = recoverStaleFromEntries(
                        session, directoryOps.listDirectoryEntries(session, processingDir),
                        processingDir, incomingDir, staleCutoff, maxRecoveries);
            }
        } catch (IOException ex) {
            LOGGER.warn("Skipping stale-claim scan for {} due to SFTP error: {}", processingDir, ex.getMessage());
            return 0;
        }
        // Also clears empty folders left behind by a crash
        directoryOps.removeEmptyFoldersBestEffort(session, processingDir, joinPath(rootDir, PROCESSING_DIR));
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
        try (SftpClient.CloseableHandle handle = sftpClient.openDir(processingDir)) {
            return recoverStaleFromIterable(
                    session, sftpClient.listDir(handle), processingDir, incomingDir, staleCutoff, maxRecoveries);
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                return 0;
            }
            throw ex;
        }
    }

    private int recoverStaleFromEntries(
            Session<SftpClient.DirEntry> session,
            SftpClient.DirEntry[] entries,
            String processingDir,
            String incomingDir,
            Instant staleCutoff,
            int maxRecoveries
    ) throws IOException {
        return recoverStaleFromIterable(
                session, List.of(entries), processingDir, incomingDir, staleCutoff, maxRecoveries);
    }

    private int recoverStaleFromIterable(
            Session<SftpClient.DirEntry> session,
            Iterable<SftpClient.DirEntry> entries,
            String processingDir,
            String incomingDir,
            Instant staleCutoff,
            int maxRecoveries
    ) throws IOException {
        int recovered = 0;
        int tempCleaned = 0;
        for (SftpClient.DirEntry entry : entries) {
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
        return recovered;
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
        Optional<String> recoveredPath = directoryOps.renameIntoEnsuredDirectory(
                session, sourcePath, null, incomingDir, originalFilename);
        if (recoveredPath.isPresent()) {
            LOGGER.warn("event=stale_claim_recovered source={} destination={}", sourcePath, recoveredPath.get());
            return true;
        }
        return false;
    }

    private boolean removeOrphanedTempFile(
            Session<SftpClient.DirEntry> session,
            String processingDir,
            SftpClient.DirEntry entry
    ) {
        String tempPath = joinPath(processingDir, entry.getFilename());
        try {
            session.remove(tempPath);
            LOGGER.warn("event=stale_temp_removed path={}", tempPath);
            return true;
        } catch (IOException ex) {
            if (!isMissingFileError(ex)) {
                LOGGER.warn("Failed to remove stale converted temp file {}: {}", tempPath, ex.getMessage());
            }
            return false;
        }
    }
}
