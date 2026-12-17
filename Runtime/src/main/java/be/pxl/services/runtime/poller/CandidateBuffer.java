package be.pxl.services.runtime.poller;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.metrics.RuntimeMetrics;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;

/**
 * Local TTL-bounded candidate buffer guarded by {@link InterfacePoller}'s drain lock.
 * Avoids O(N^2) SFTP directory re-scans while preserving fair FIFO window shuffling
 * across Kubernetes replicas and accurate backlog metrics for KEDA/HPA.
 */
final class CandidateBuffer {

    private final RuntimeInterfaceStorage storage;
    private final RuntimePollerProperties properties;
    private final RuntimeMetrics metrics;
    private final Clock clock;

    private final Deque<IncomingInterface> pendingCandidates = new ArrayDeque<>();
    private Instant pendingCandidatesFetchedAt = Instant.EPOCH;
    private volatile Instant lastBacklogScanAt = Instant.EPOCH;
    private int lastFetchedBatchSize;
    private int estimatedOverflowBacklog;

    CandidateBuffer(
            RuntimeInterfaceStorage storage,
            RuntimePollerProperties properties,
            RuntimeMetrics metrics,
            Clock clock
    ) {
        this.storage = storage;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    void ensureFresh() {
        Instant now = clock.instant();
        if (pendingCandidates.isEmpty() || isExpired(now)) {
            refill(now);
        }
    }

    /**
     * Keeps {@code runtime_sftp_backlog_files} fresh for KEDA/HPA even while all workers
     * remain saturated for longer than {@code baseIntervalMs}, without re-introducing busy scans.
     */
    void refreshBacklogIfStale() {
        Instant lastScan = lastBacklogScanAt;
        Instant now = clock.instant();
        if (!Instant.EPOCH.equals(lastScan)
                && Duration.between(lastScan, now).toMillis() >= properties.baseIntervalMs()) {
            refill(now);
        }
    }

    boolean isEmpty() {
        return pendingCandidates.isEmpty();
    }

    IncomingInterface pollFirst() {
        return pendingCandidates.pollFirst();
    }

    void clear() {
        pendingCandidates.clear();
        estimatedOverflowBacklog = 0;
    }

    void updateBacklogMetric() {
        metrics.setBacklogCount(pendingCandidates.size() + estimatedOverflowBacklog);
    }

    boolean hasMoreWorkAfterEmptyBuffer() {
        return lastFetchedBatchSize >= properties.workerConcurrency() || estimatedOverflowBacklog > 0;
    }

    private void refill(Instant now) {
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
        updateBacklogMetric();
    }

    private boolean isExpired(Instant now) {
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
}
