package be.pxl.services.runtime.poller;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.config.RuntimeSftpConfig;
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
 * Adaptive SFTP drain-loop poller with bounded parallel worker execution and backpressure.
 *
 * <p>Implements {@link SmartLifecycle} at {@link Integer#MAX_VALUE} so polling starts last
 * and stops first — before the SFTP session pool and worker executor are torn down.
 */
@Component
@ConditionalOnProperty(prefix = "runtime.poller", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InterfacePoller implements SmartLifecycle {

    private static final Logger LOGGER = LoggerFactory.getLogger(InterfacePoller.class);
    static final long BUSY_RETRY_DELAY_MS = 500L;

    enum DrainOutcome {
        IDLE,
        DRAINED,
        WORKERS_BUSY
    }

    private final RuntimeInterfaceStorage storage;
    private final InterfaceProcessor processor;
    private final RuntimePollerProperties properties;
    private final RuntimeMetrics metrics;
    private final TaskScheduler taskScheduler;
    private final ExecutorService workerExecutor;
    private final Clock clock;
    private final Semaphore workerSlots;

    private final Object lifecycleLock = new Object();
    private final ReentrantLock drainLock = new ReentrantLock();
    private final ReentrantLock recoveryLock = new ReentrantLock();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final AtomicReference<ScheduledFuture<?>> pollFuture = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> recoveryFuture = new AtomicReference<>();

    // Guarded strictly by lifecycleLock to eliminate wakeup/reschedule races.
    private boolean pollInFlight;
    private boolean wakeupRequested;
    private boolean waitingForWorkerSlot;
    private volatile Instant lastBacklogScanAt = Instant.EPOCH;

    // Local bounded candidate queue guarded strictly by drainLock to avoid O(N^2) SFTP re-scans.
    private final Deque<IncomingInterface> pendingCandidates = new ArrayDeque<>();
    private Instant pendingCandidatesFetchedAt = Instant.EPOCH;
    private int lastFetchedBatchSize;
    private int estimatedOverflowBacklog;

    @Autowired
    public InterfacePoller(
            RuntimeInterfaceStorage storage,
            InterfaceProcessor processor,
            RuntimePollerProperties properties,
            RuntimeMetrics metrics,
            @Qualifier(RuntimeSftpConfig.RUNTIME_POLLER_SCHEDULER) TaskScheduler taskScheduler,
            @Qualifier(RuntimeSftpConfig.RUNTIME_WORKER_EXECUTOR) ExecutorService workerExecutor,
            Clock clock
    ) {
        this.storage = storage;
        this.processor = processor;
        this.properties = properties;
        this.metrics = metrics;
        this.taskScheduler = taskScheduler;
        this.workerExecutor = workerExecutor;
        this.clock = clock;
        this.workerSlots = new Semaphore(properties.workerConcurrency());
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            stopping.set(false);
            pollInFlight = false;
            wakeupRequested = false;
            waitingForWorkerSlot = false;
            long initialDelayMs = nextRandomDelay(properties.baseIntervalMs());
            LOGGER.info("event=poller_started instanceId={} concurrency={} baseIntervalMs={} maxJitterMs={}",
                    properties.instanceId(), properties.workerConcurrency(),
                    properties.baseIntervalMs(), properties.maxJitterMs());
            scheduleNextPollLocked(initialDelayMs);
            scheduleNextRecoveryLocked(properties.staleRecoveryIntervalMs() + nextJitterMs());
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            stopping.set(true);
            running.set(false);
            wakeupRequested = false;
            waitingForWorkerSlot = false;
            cancelFuture(pollFuture.getAndSet(null));
            cancelFuture(recoveryFuture.getAndSet(null));
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(properties.shutdownAwaitSeconds());
        awaitLockRelease(drainLock, deadlineNanos, "in-flight SFTP drain cycle");
        awaitLockRelease(recoveryLock, deadlineNanos, "in-flight stale-claim recovery");
        awaitActiveWorkers(deadlineNanos);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    DrainOutcome drainOnce() {
        drainLock.lock();
        try {
            return drainUnderLock();
        } finally {
            drainLock.unlock();
        }
    }

    int recoverStaleOnce() {
        recoveryLock.lock();
        try {
            if (stopping.get()) {
                return 0;
            }
            int recovered = storage.recoverStaleClaims(Duration.ofMillis(properties.staleClaimTimeoutMs()));
            if (recovered > 0) {
                LOGGER.info("event=stale_claims_recovered count={}", recovered);
            }
            return recovered;
        } finally {
            recoveryLock.unlock();
        }
    }

    long computeIdleDelayMs() {
        return properties.baseIntervalMs() + nextJitterMs();
    }

    long nextDelayMs(DrainOutcome outcome) {
        return switch (outcome) {
            case DRAINED -> 0L;
            case WORKERS_BUSY -> BUSY_RETRY_DELAY_MS;
            case IDLE -> computeIdleDelayMs();
        };
    }

    void pollAndReschedule() {
        synchronized (lifecycleLock) {
            if (!running.get()) {
                return;
            }
            pollInFlight = true;
            wakeupRequested = false;
            waitingForWorkerSlot = false;
        }

        DrainOutcome outcome = DrainOutcome.IDLE;
        long nextDelay;
        try {
            outcome = drainOnce();
            nextDelay = nextDelayMs(outcome);
        } catch (Exception ex) {
            metrics.recordPollError();
            // The cause says what really failed on SFTP (the message only says which scan failed)
            LOGGER.warn("event=poll_cycle_failed reason=\"{}\" cause=\"{}\"",
                    FailureReasons.sanitizeLogValue(ex.getMessage()),
                    FailureReasons.sanitizeLogValue(deepestCause(ex)));
            nextDelay = computeIdleDelayMs();
        }

        synchronized (lifecycleLock) {
            pollInFlight = false;
            if (!running.get()) {
                return;
            }
            if (wakeupRequested || (outcome == DrainOutcome.WORKERS_BUSY && workerSlots.availablePermits() > 0)) {
                wakeupRequested = false;
                waitingForWorkerSlot = false;
                scheduleNextPollLocked(0L);
            } else {
                waitingForWorkerSlot = (outcome == DrainOutcome.WORKERS_BUSY);
                scheduleNextPollLocked(nextDelay);
            }
        }
    }

    void recoverStaleAndReschedule() {
        if (!running.get()) {
            return;
        }
        try {
            recoverStaleOnce();
        } catch (Exception ex) {
            metrics.recordPollError();
            LOGGER.warn("event=stale_recovery_failed reason=\"{}\"", FailureReasons.sanitizeLogValue(ex.getMessage()));
        }
        scheduleNextRecovery(properties.staleRecoveryIntervalMs() + nextJitterMs());
    }

    private DrainOutcome drainUnderLock() {
        if (stopping.get()) {
            pendingCandidates.clear();
            return DrainOutcome.IDLE;
        }
        if (workerSlots.availablePermits() == 0) {
            refreshBacklogIfStale();
            return DrainOutcome.WORKERS_BUSY;
        }

        ensureCandidateBufferFresh();
        if (pendingCandidates.isEmpty()) {
            metrics.setBacklogCount(0);
            return DrainOutcome.IDLE;
        }

        DrainBatchResult batch = dispatchBufferedCandidates();
        metrics.setBacklogCount(pendingCandidates.size() + estimatedOverflowBacklog);
        return resolveDrainOutcome(batch);
    }

    private void ensureCandidateBufferFresh() {
        Instant now = clock.instant();
        if (pendingCandidates.isEmpty() || isCandidateBufferExpired(now)) {
            refillCandidateBuffer(now);
        }
    }

    private DrainBatchResult dispatchBufferedCandidates() {
        int handledCount = 0;
        while (!pendingCandidates.isEmpty() && !stopping.get()) {
            if (!workerSlots.tryAcquire()) {
                return new DrainBatchResult(true, handledCount);
            }
            if (submitToWorker(pendingCandidates.pollFirst())) {
                handledCount++;
            }
        }
        return new DrainBatchResult(false, handledCount);
    }

    private DrainOutcome resolveDrainOutcome(DrainBatchResult batch) {
        if (batch.workersBusy()) {
            return DrainOutcome.WORKERS_BUSY;
        }
        if (stopping.get()) {
            pendingCandidates.clear();
            estimatedOverflowBacklog = 0;
            return DrainOutcome.IDLE;
        }
        if (workerSlots.availablePermits() == 0) {
            return DrainOutcome.WORKERS_BUSY;
        }
        if (!pendingCandidates.isEmpty()) {
            return DrainOutcome.DRAINED;
        }
        if (batch.handledCount() == 0) {
            return DrainOutcome.IDLE;
        }
        return (lastFetchedBatchSize >= properties.workerConcurrency() || estimatedOverflowBacklog > 0)
                ? DrainOutcome.DRAINED
                : DrainOutcome.IDLE;
    }

    private record DrainBatchResult(boolean workersBusy, int handledCount) {
    }

    private void refillCandidateBuffer(Instant now) {
        List<IncomingInterface> fetched = storage.listReadyIncoming(Duration.ofMillis(properties.minFileAgeMs()));
        int observedTotal = Math.max(fetched.size(), storage.lastObservedBacklogCount());
        lastBacklogScanAt = now;
        pendingCandidatesFetchedAt = now;
        lastFetchedBatchSize = fetched.size();
        estimatedOverflowBacklog = Math.max(0, observedTotal - fetched.size());
        pendingCandidates.clear();
        if (!fetched.isEmpty()) {
            pendingCandidates.addAll(shuffleWithinWindows(fetched, properties.claimShuffleWindow()));
        }
        metrics.setBacklogCount(pendingCandidates.size() + estimatedOverflowBacklog);
    }

    private boolean isCandidateBufferExpired(Instant now) {
        long ttlMs = properties.candidateBufferTtlMs();
        if (ttlMs <= 0) {
            return true;
        }
        return Duration.between(pendingCandidatesFetchedAt, now).toMillis() >= ttlMs;
    }

    /**
     * Shuffles candidates within bounded FIFO windows so multiple Kubernetes replicas do not
     * race on the exact same first file while still draining older files ahead of newer ones.
     */
    static List<IncomingInterface> shuffleWithinWindows(List<IncomingInterface> candidates, int windowSize) {
        if (windowSize <= 1 || candidates.size() <= 1) {
            return candidates;
        }
        List<IncomingInterface> result = new ArrayList<>(candidates);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int start = 0; start < result.size(); start += windowSize) {
            int end = Math.min(start + windowSize, result.size());
            Collections.shuffle(result.subList(start, end), random);
        }
        return result;
    }

    /**
     * Keeps {@code runtime_sftp_backlog_files} fresh for KEDA/HPA even while all workers
     * remain saturated for longer than {@code baseIntervalMs}, without re-introducing busy scans.
     */
    private void refreshBacklogIfStale() {
        Instant lastScan = lastBacklogScanAt;
        Instant now = clock.instant();
        if (!Instant.EPOCH.equals(lastScan)
                && Duration.between(lastScan, now).toMillis() >= properties.baseIntervalMs()) {
            refillCandidateBuffer(now);
        }
    }

    private boolean submitToWorker(IncomingInterface candidate) {
        try {
            workerExecutor.execute(() -> claimAndProcess(candidate));
            return true;
        } catch (RuntimeException ex) {
            workerSlots.release();
            LOGGER.error("event=interface_dispatch_failed customer={} type={} file={} reason=\"{}\"",
                    candidate.customer(), candidate.messageType(), candidate.filename(),
                    FailureReasons.sanitizeLogValue(ex.getMessage()));
            return false;
        }
    }

    private void claimAndProcess(IncomingInterface candidate) {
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
            workerSlots.release();
            wakePollerIfWaiting();
        }
    }

    private ClaimReadResult claimAndReadCandidate(IncomingInterface candidate) {
        try {
            ClaimReadResult result = storage.tryClaimAndRead(candidate, properties.instanceId());
            return result != null ? result : ClaimReadResult.alreadyClaimed();
        } catch (Exception ex) {
            LOGGER.warn("event=interface_claim_failed customer={} type={} file={} reason=\"{}\"",
                    candidate.customer(), candidate.messageType(), candidate.filename(),
                    FailureReasons.sanitizeLogValue(ex.getMessage()));
            return ClaimReadResult.alreadyClaimed();
        }
    }

    private void processClaimedPayload(ClaimedInterface claimed, byte[] xmlContent, long startNanos) {
        try {
            processor.process(claimed, xmlContent);
            if (processor.handlesProcessedFinalization() || finalizeProcessed(claimed, startNanos)) {
                metrics.recordProcessed();
                LOGGER.info("event=interface_processed customer={} type={} file={} durationMs={} destination=processed",
                        claimed.customer(), claimed.messageType(), claimed.filename(), elapsedMillis(startNanos));
            }
        } catch (SharedStorageException | RuntimeStorageException storageEx) {
            // Transient SFTP failure (sftp-shared or downstream storage): leave in processing/ for stale-claim recovery instead of error/.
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
        LOGGER.warn("event=interface_deferred customer={} type={} file={} stage={} code=TRANSIENT_STORAGE_ERROR "
                        + "durationMs={} destination=processing reason=\"{}\"",
                claimed.customer(), claimed.messageType(), claimed.filename(), stage,
                elapsedMillis(startNanos), FailureReasons.sanitizeLogValue(storageEx.getMessage()));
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

    private boolean finalizeProcessed(ClaimedInterface claimed, long startNanos) {
        try {
            storage.moveToProcessed(claimed);
            return true;
        } catch (RuntimeStorageException storageEx) {
            // Processing already succeeded; record storage error without moving to error/.
            handleTransientStorageFailure(claimed, "finalize", storageEx, startNanos);
            return false;
        }
    }

    private void moveToErrorSafely(ClaimedInterface claimed, String reason) {
        try {
            storage.moveToError(claimed, reason);
        } catch (Exception storageEx) {
            LOGGER.error("event=interface_move_to_error_failed customer={} type={} file={} reason=\"{}\"",
                    claimed.customer(), claimed.messageType(), claimed.filename(),
                    FailureReasons.sanitizeLogValue(storageEx.getMessage()));
            LOGGER.debug("Stack trace for moveToError failure on {}", claimed.claimedPath(), storageEx);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
    }

    private void wakePollerIfWaiting() {
        synchronized (lifecycleLock) {
            if (!running.get()) {
                return;
            }
            if (pollInFlight) {
                wakeupRequested = true;
                return;
            }
            if (waitingForWorkerSlot) {
                waitingForWorkerSlot = false;
                scheduleNextPollLocked(0L);
            }
        }
    }

    private void scheduleNextPollLocked(long delayMs) {
        if (!running.get()) {
            return;
        }
        ScheduledFuture<?> next = taskScheduler.schedule(this::pollAndReschedule, clock.instant().plusMillis(delayMs));
        ScheduledFuture<?> previous = pollFuture.getAndSet(next);
        if (previous != null && previous != next) {
            previous.cancel(false);
        }
    }

    private void scheduleNextRecovery(long delayMs) {
        synchronized (lifecycleLock) {
            scheduleNextRecoveryLocked(delayMs);
        }
    }

    private void scheduleNextRecoveryLocked(long delayMs) {
        if (!running.get()) {
            return;
        }
        ScheduledFuture<?> next = taskScheduler.schedule(
                this::recoverStaleAndReschedule, clock.instant().plusMillis(delayMs));
        ScheduledFuture<?> previous = recoveryFuture.getAndSet(next);
        if (previous != null && previous != next) {
            previous.cancel(false);
        }
    }

    private void awaitLockRelease(ReentrantLock lock, long deadlineNanos, String description) {
        long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
        try {
            if (lock.tryLock(remainingNanos, TimeUnit.NANOSECONDS)) {
                lock.unlock();
            } else {
                LOGGER.warn("Timed out waiting for {} during shutdown", description);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void awaitActiveWorkers(long deadlineNanos) {
        int permits = properties.workerConcurrency();
        long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
        try {
            boolean drained = workerSlots.tryAcquire(permits, remainingNanos, TimeUnit.NANOSECONDS);
            if (drained) {
                workerSlots.release(permits);
            } else {
                LOGGER.warn("Timed out waiting for active workers to complete during shutdown");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private long nextJitterMs() {
        return nextRandomDelay(properties.maxJitterMs());
    }

    private static long nextRandomDelay(long maxInclusiveMs) {
        if (maxInclusiveMs <= 0) {
            return 0L;
        }
        long bound = maxInclusiveMs == Long.MAX_VALUE ? Long.MAX_VALUE : maxInclusiveMs + 1;
        return ThreadLocalRandom.current().nextLong(bound);
    }

    private static void cancelFuture(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    // "SftpException: Failure" for the innermost cause of a failure
    private static String deepestCause(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current.getCause() != null && depth < 10; depth++) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName() + ": " + current.getMessage();
    }
}
