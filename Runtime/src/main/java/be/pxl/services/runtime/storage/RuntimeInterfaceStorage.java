package be.pxl.services.runtime.storage;

import java.time.Duration;
import java.util.List;

import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;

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
     * Atomically claim an incoming file into {@code processing/} and read its XML payload
     * within a single SFTP session so multi-replica SFTP servers behind shared NFS storage
     * always observe their own rename immediately.
     */
    ClaimReadResult tryClaimAndRead(IncomingInterface candidate);

    /**
     * Atomically write a converted XML payload into {@code processed/} (respecting the
     * configured processed directory layout and collision-free naming) and remove the
     * original claimed source file from {@code processing/} within a single SFTP session.
     *
     * @return the final remote path written under {@code processed/}
     */
    String deliverConvertedToProcessed(ClaimedInterface claimed, byte[] convertedXml);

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
