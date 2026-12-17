package be.pxl.services.runtime.storage;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.RuntimeStorageException;

/**
 * Storage contract for discovering, atomically claiming, reading, and finalizing
 * customer XML interfaces on {@code sftp-runtime}.
 */
public interface RuntimeInterfaceStorage {

    /**
     * List ready customer XML files in {@code incoming/} that have remained unmodified
     * for at least {@code minFileAge} (bounded per scan to keep heap usage predictable).
     */
    List<IncomingInterface> listReadyIncoming(Duration minFileAge);

    /**
     * Total number of ready incoming XML files observed during the most recent
     * {@link #listReadyIncoming(Duration)} scan (which may exceed the bounded batch size
     * returned for in-memory buffering so KEDA and Prometheus alerts see true backlog depth).
     */
    default int lastObservedBacklogCount() {
        return 0;
    }

    /**
     * Atomically claim an incoming file for {@code instanceId} by renaming it into {@code processing/}.
     * Returns {@link Optional#empty()} when another pod or worker claimed it first.
     */
    Optional<ClaimedInterface> tryClaim(IncomingInterface candidate, String instanceId);

    /**
     * Read the full XML payload of a claimed interface in memory.
     */
    byte[] readBytes(ClaimedInterface claimed);

    /**
     * Atomically claim an incoming file into {@code processing/} and read its XML payload
     * within a single SFTP session so multi-replica SFTP servers behind shared NFS storage
     * always observe their own rename immediately.
     */
    default ClaimReadResult tryClaimAndRead(IncomingInterface candidate, String instanceId) {
        Optional<ClaimedInterface> claimedOpt = tryClaim(candidate, instanceId);
        if (claimedOpt.isEmpty()) {
            return ClaimReadResult.alreadyClaimed();
        }
        ClaimedInterface claimed = claimedOpt.get();
        try {
            byte[] payload = readBytes(claimed);
            return ClaimReadResult.ready(claimed, payload);
        } catch (InterfacePayloadTooLargeException ex) {
            return ClaimReadResult.payloadTooLarge(claimed, ex);
        } catch (RuntimeStorageException ex) {
            return ClaimReadResult.transientReadFailure(claimed, ex);
        }
    }

    /**
     * Move a successfully processed interface from {@code processing/} to {@code processed/}.
     */
    void moveToProcessed(ClaimedInterface claimed);

    /**
     * Atomically write a converted XML payload into {@code processed/} (respecting the
     * configured processed directory layout and collision-free naming) and remove the
     * original claimed source file from {@code processing/} within a single SFTP session.
     *
     * @return the final remote path written under {@code processed/}
     */
    default String deliverConvertedToProcessed(ClaimedInterface claimed, byte[] convertedXml) {
        throw new UnsupportedOperationException("deliverConvertedToProcessed is not implemented");
    }

    /**
     * Move a failed interface from {@code processing/} to {@code error/} and record a readable reason.
     */
    void moveToError(ClaimedInterface claimed, String reason);

    /**
     * Return stale files stuck in {@code processing/} longer than {@code maxAge} back to {@code incoming/}.
     *
     * @return number of recovered files
     */
    int recoverStaleClaims(Duration maxAge);
}
