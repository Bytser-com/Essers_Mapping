package be.pxl.services.runtime.poller;

import java.time.Clock;
import java.time.Duration;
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
import be.pxl.services.runtime.domain.IncomingInterface;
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
    private final RuntimePollerProperties properties;
    private final RuntimeMetrics metrics;
    private final TaskScheduler taskScheduler;
    private final ExecutorService workerExecutor;
    private final Clock clock;
    private final Semaphore workerSlots;
    private final CandidateBuffer candidateBuffer;
    private final InterfaceWorker worker;

    // Lock hierarchy / roles:
    // - lifecycleLock: guards start/stop transitions, scheduled futures, and the wakeup flags below;
    //   never held while doing SFTP I/O.
    // - drainLock: serializes SFTP incoming scans and candidate-buffer access (awaited during stop).
    // - recoveryLock: serializes periodic stale-claim recovery scans (awaited during stop).
    private final Object lifecycleLock = new Object();
    private final ReentrantLock drainLock = new ReentrantLock();
    private final ReentrantLock recoveryLock = new ReentrantLock();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final AtomicReference<ScheduledFuture<?>> pollFuture = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> recoveryFuture = new AtomicReference<>();

    // Guarded strictly by lifecycleLock to eliminate wakeup/reschedule races between a worker
    // releasing a slot and pollAndReschedule() deciding its next sleep delay:
    // - pollInFlight: a poll cycle is currently executing; worker completions set wakeupRequested
    //   instead of scheduling concurrently.
    // - wakeupRequested: a worker finished while pollInFlight was true, so reschedule immediately.
    // - waitingForWorkerSlot: the last cycle ended in WORKERS_BUSY, so the next finishing worker
    //   should wake the poller immediately rather than waiting for BUSY_RETRY_DELAY_MS.
    private boolean pollInFlight;
    private boolean wakeupRequested;
    private boolean waitingForWorkerSlot;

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
        this.properties = properties;
        this.metrics = metrics;
        this.taskScheduler = taskScheduler;
        this.workerExecutor = workerExecutor;
        this.clock = clock;
        this.workerSlots = new Semaphore(properties.workerConcurrency());
        this.candidateBuffer = new CandidateBuffer(storage, properties, metrics, clock);
        this.worker = new InterfaceWorker(storage, processor, metrics);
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

    /**
     * Runs one poll cycle and schedules the next one based on {@link DrainOutcome}:
     * {@code DRAINED} loops immediately (0 ms), {@code WORKERS_BUSY} pauses until a worker frees a
     * slot or {@link #BUSY_RETRY_DELAY_MS} elapses, and {@code IDLE} sleeps for
     * {@code baseIntervalMs + random jitter} to avoid synchronized multi-pod polling spikes.
     */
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
            if (LOGGER.isWarnEnabled()) {
                LOGGER.warn("event=poll_cycle_failed reason=\"{}\" cause=\"{}\"",
                        FailureReasons.sanitizeLogValue(ex.getMessage()),
                        FailureReasons.sanitizeLogValue(deepestCause(ex)));
            }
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
            if (LOGGER.isWarnEnabled()) {
                LOGGER.warn("event=stale_recovery_failed reason=\"{}\"", FailureReasons.sanitizeLogValue(ex.getMessage()));
            }
        }
        scheduleNextRecovery(properties.staleRecoveryIntervalMs() + nextJitterMs());
    }

    private DrainOutcome drainUnderLock() {
        if (stopping.get()) {
            candidateBuffer.clear();
            return DrainOutcome.IDLE;
        }
        if (workerSlots.availablePermits() == 0) {
            candidateBuffer.refreshBacklogIfStale();
            return DrainOutcome.WORKERS_BUSY;
        }

        candidateBuffer.ensureFresh();
        if (candidateBuffer.isEmpty()) {
            metrics.setBacklogCount(0);
            return DrainOutcome.IDLE;
        }

        DrainBatchResult batch = dispatchBufferedCandidates();
        candidateBuffer.updateBacklogMetric();
        return resolveDrainOutcome(batch);
    }

    private DrainBatchResult dispatchBufferedCandidates() {
        int handledCount = 0;
        while (!candidateBuffer.isEmpty() && !stopping.get()) {
            if (!workerSlots.tryAcquire()) {
                return new DrainBatchResult(true, handledCount);
            }
            if (submitToWorker(candidateBuffer.pollFirst())) {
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
            candidateBuffer.clear();
            return DrainOutcome.IDLE;
        }
        if (workerSlots.availablePermits() == 0) {
            return DrainOutcome.WORKERS_BUSY;
        }
        if (!candidateBuffer.isEmpty()) {
            return DrainOutcome.DRAINED;
        }
        if (batch.handledCount() == 0) {
            return DrainOutcome.IDLE;
        }
        return candidateBuffer.hasMoreWorkAfterEmptyBuffer() ? DrainOutcome.DRAINED : DrainOutcome.IDLE;
    }

    private record DrainBatchResult(boolean workersBusy, int handledCount) {
    }

    private boolean submitToWorker(IncomingInterface candidate) {
        try {
            workerExecutor.execute(() -> runWorker(candidate));
            return true;
        } catch (RuntimeException ex) {
            workerSlots.release();
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("event=interface_dispatch_failed customer={} type={} file={} reason=\"{}\"",
                        candidate.customer(), candidate.messageType(), candidate.filename(),
                        FailureReasons.sanitizeLogValue(ex.getMessage()));
            }
            return false;
        }
    }

    private void runWorker(IncomingInterface candidate) {
        try {
            worker.process(candidate);
        } finally {
            workerSlots.release();
            wakePollerIfWaiting();
        }
    }

    // Releases the worker's concurrency permit and wakes a poller parked in WORKERS_BUSY
    // (or sets wakeupRequested if a poll cycle is currently in flight).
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
        scheduleLocked(pollFuture, this::pollAndReschedule, delayMs);
    }

    private void scheduleNextRecovery(long delayMs) {
        synchronized (lifecycleLock) {
            scheduleNextRecoveryLocked(delayMs);
        }
    }

    private void scheduleNextRecoveryLocked(long delayMs) {
        scheduleLocked(recoveryFuture, this::recoverStaleAndReschedule, delayMs);
    }

    private void scheduleLocked(AtomicReference<ScheduledFuture<?>> slot, Runnable task, long delayMs) {
        if (!running.get()) {
            return;
        }
        ScheduledFuture<?> next = taskScheduler.schedule(task, clock.instant().plusMillis(delayMs));
        ScheduledFuture<?> previous = slot.getAndSet(next);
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
