package be.pxl.services.runtime.poller;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.RuntimeStorageException;
import be.pxl.services.runtime.exception.SharedStorageException;
import be.pxl.services.runtime.metrics.RuntimeMetrics;
import be.pxl.services.runtime.processor.InterfaceProcessor;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;

/**
 * Executes a single claim-and-process lifecycle for an {@link IncomingInterface},
 * emitting structured key=value operational logs and updating {@link RuntimeMetrics}.
 */
final class InterfaceWorker {

    private static final Logger LOGGER = LoggerFactory.getLogger(InterfaceWorker.class);

    private final RuntimeInterfaceStorage storage;
    private final InterfaceProcessor processor;
    private final RuntimeMetrics metrics;

    InterfaceWorker(RuntimeInterfaceStorage storage, InterfaceProcessor processor, RuntimeMetrics metrics) {
        this.storage = storage;
        this.processor = processor;
        this.metrics = metrics;
    }

    void process(IncomingInterface candidate) {
        long startNanos = System.nanoTime();
        metrics.workerStarted();
        boolean claimed = false;
        try {
            ClaimReadResult claimResult = claimAndReadCandidate(candidate);
            switch (claimResult) {
                case ClaimReadResult.AlreadyClaimed ignored -> {
                    // Claimed by another pod or worker; release slot without skewing latency metrics.
                }
                case ClaimReadResult.PayloadTooLarge(
                        ClaimedInterface claimedInterface,
                        InterfacePayloadTooLargeException tooLargeEx
                ) -> {
                    claimed = true;
                    handleProcessingFailure(claimedInterface, tooLargeEx, startNanos);
                }
                case ClaimReadResult.TransientReadFailure(
                        ClaimedInterface claimedInterface,
                        RuntimeStorageException storageEx
                ) -> {
                    claimed = true;
                    handleTransientStorageFailure(claimedInterface, "read", storageEx, startNanos);
                }
                case ClaimReadResult.Ready(ClaimedInterface claimedInterface, byte[] xmlContent) -> {
                    claimed = true;
                    processClaimedPayload(claimedInterface, xmlContent, startNanos);
                }
            }
        } finally {
            if (claimed) {
                metrics.recordProcessingDuration(System.nanoTime() - startNanos);
            }
            metrics.workerFinished();
        }
    }

    private ClaimReadResult claimAndReadCandidate(IncomingInterface candidate) {
        try {
            ClaimReadResult result = storage.tryClaimAndRead(candidate);
            return result != null ? result : ClaimReadResult.alreadyClaimed();
        } catch (Exception ex) {
            if (LOGGER.isWarnEnabled()) {
                LOGGER.warn("event=interface_claim_failed customer={} type={} file={} reason=\"{}\"",
                        candidate.customer(), candidate.messageType(), candidate.filename(),
                        FailureReasons.sanitizeLogValue(ex.getMessage()));
            }
            return ClaimReadResult.alreadyClaimed();
        }
    }

    private void processClaimedPayload(ClaimedInterface claimed, byte[] xmlContent, long startNanos) {
        try {
            processor.process(claimed, xmlContent);
            metrics.recordProcessed();
            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("event=interface_processed customer={} type={} file={} durationMs={} destination=processed",
                        claimed.customer(), claimed.messageType(), claimed.filename(), elapsedMillis(startNanos));
            }
        } catch (SharedStorageException | RuntimeStorageException storageEx) {
            // Transient SFTP failure: leave in processing/ for stale-claim recovery instead of error/.
            handleTransientStorageFailure(claimed, "process", storageEx, startNanos);
        } catch (Exception ex) {
            handleProcessingFailure(claimed, ex, startNanos);
        }
    }

    private void handleTransientStorageFailure(
            ClaimedInterface claimed,
            String stage,
            Exception storageEx,
            long startNanos
    ) {
        metrics.recordStorageError();
        if (LOGGER.isWarnEnabled()) {
            LOGGER.warn("event=interface_deferred customer={} type={} file={} stage={} code=TRANSIENT_STORAGE_ERROR "
                            + "durationMs={} destination=processing reason=\"{}\"",
                    claimed.customer(), claimed.messageType(), claimed.filename(), stage,
                    elapsedMillis(startNanos), FailureReasons.sanitizeLogValue(storageEx.getMessage()));
        }
        LOGGER.debug("Stack trace for transient storage error on {}", claimed.claimedPath(), storageEx);
    }

    private void handleProcessingFailure(ClaimedInterface claimed, Exception ex, long startNanos) {
        FailureReasons.FailureClassification classification = FailureReasons.classify(ex);
        long durationMs = elapsedMillis(startNanos);
        String safeReason = FailureReasons.sanitizeLogValue(classification.reason());
        if (classification.expectedBusinessFailure()) {
            LOGGER.warn("event=interface_rejected customer={} type={} file={} code={} durationMs={} "
                            + "destination=error reason=\"{}\"",
                    claimed.customer(), claimed.messageType(), claimed.filename(),
                    classification.code(), durationMs, safeReason);
            LOGGER.debug("Stack trace for expected rejection of {}", claimed.filename(), ex);
        } else {
            LOGGER.error("event=interface_error customer={} type={} file={} code={} exception={} durationMs={} "
                            + "destination=error reason=\"{}\"",
                    claimed.customer(), claimed.messageType(), claimed.filename(),
                    classification.code(), ex.getClass().getSimpleName(), durationMs, safeReason, ex);
        }
        moveToErrorSafely(claimed, classification.reason());
        metrics.recordFailed();
    }

    private void moveToErrorSafely(ClaimedInterface claimed, String reason) {
        try {
            storage.moveToError(claimed, reason);
        } catch (Exception storageEx) {
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("event=interface_move_to_error_failed customer={} type={} file={} reason=\"{}\"",
                        claimed.customer(), claimed.messageType(), claimed.filename(),
                        FailureReasons.sanitizeLogValue(storageEx.getMessage()));
            }
            LOGGER.debug("Stack trace for moveToError failure on {}", claimed.claimedPath(), storageEx);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
    }
}
