package be.pxl.services.runtime.config;

import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for the adaptive SFTP drain-loop poller and bounded parallel worker pool.
 */
@ConfigurationProperties(prefix = "runtime.poller")
public record RuntimePollerProperties(
        boolean enabled,
        long baseIntervalMs,
        long maxJitterMs,
        long minFileAgeMs,
        int workerConcurrency,
        long staleClaimTimeoutMs,
        long staleRecoveryIntervalMs,
        int shutdownAwaitSeconds,
        String instanceId,
        int maxScanEntries,
        int claimShuffleWindow,
        long candidateBufferTtlMs
) {
    private static final Logger LOGGER = LoggerFactory.getLogger(RuntimePollerProperties.class);
    private static final String PREFIX = "runtime.poller";
    private static final Pattern INVALID_INSTANCE_ID_CHARS = Pattern.compile("[^A-Za-z0-9_-]");

    public static final long DEFAULT_BASE_INTERVAL_MS = 5_000L;
    public static final long DEFAULT_MAX_JITTER_MS = 1_500L;
    public static final long DEFAULT_MIN_FILE_AGE_MS = 3_000L;
    public static final int DEFAULT_WORKER_CONCURRENCY = 4;
    public static final long DEFAULT_STALE_CLAIM_TIMEOUT_MS = 300_000L;
    public static final long DEFAULT_STALE_RECOVERY_INTERVAL_MS = 60_000L;
    public static final int DEFAULT_SHUTDOWN_AWAIT_SECONDS = 20;
    public static final int DEFAULT_MAX_SCAN_ENTRIES = 500;
    public static final int DEFAULT_CLAIM_SHUFFLE_WINDOW = 32;
    public static final long DEFAULT_CANDIDATE_BUFFER_TTL_MS = 15_000L;
    public static final int MAX_INSTANCE_ID_LENGTH = 64;

    @ConstructorBinding
    public RuntimePollerProperties {
        baseIntervalMs = PropertyValidation.positiveLongOrDefault(
                LOGGER, PREFIX, "base-interval-ms", baseIntervalMs, DEFAULT_BASE_INTERVAL_MS);
        maxJitterMs = PropertyValidation.nonNegativeLongOrZero(LOGGER, PREFIX, "max-jitter-ms", maxJitterMs);
        minFileAgeMs = PropertyValidation.nonNegativeLongOrZero(LOGGER, PREFIX, "min-file-age-ms", minFileAgeMs);
        workerConcurrency = PropertyValidation.positiveIntOrDefault(
                LOGGER, PREFIX, "worker-concurrency", workerConcurrency, DEFAULT_WORKER_CONCURRENCY);
        staleClaimTimeoutMs = PropertyValidation.positiveLongOrDefault(
                LOGGER, PREFIX, "stale-claim-timeout-ms", staleClaimTimeoutMs, DEFAULT_STALE_CLAIM_TIMEOUT_MS);
        staleRecoveryIntervalMs = PropertyValidation.positiveLongOrDefault(
                LOGGER, PREFIX, "stale-recovery-interval-ms", staleRecoveryIntervalMs, DEFAULT_STALE_RECOVERY_INTERVAL_MS);
        shutdownAwaitSeconds = PropertyValidation.positiveIntOrDefault(
                LOGGER, PREFIX, "shutdown-await-seconds", shutdownAwaitSeconds, DEFAULT_SHUTDOWN_AWAIT_SECONDS);
        instanceId = resolveInstanceId(instanceId);
        maxScanEntries = PropertyValidation.positiveIntOrDefault(
                LOGGER, PREFIX, "max-scan-entries", maxScanEntries, DEFAULT_MAX_SCAN_ENTRIES);
        claimShuffleWindow = PropertyValidation.nonNegativeIntOrZero(
                LOGGER, PREFIX, "claim-shuffle-window", claimShuffleWindow);
        candidateBufferTtlMs = PropertyValidation.nonNegativeLongOrZero(
                LOGGER, PREFIX, "candidate-buffer-ttl-ms", candidateBufferTtlMs);
    }

    public RuntimePollerProperties(
            boolean enabled,
            long baseIntervalMs,
            long maxJitterMs,
            long minFileAgeMs,
            int workerConcurrency,
            long staleClaimTimeoutMs,
            long staleRecoveryIntervalMs,
            int shutdownAwaitSeconds,
            String instanceId
    ) {
        this(enabled, baseIntervalMs, maxJitterMs, minFileAgeMs, workerConcurrency,
                staleClaimTimeoutMs, staleRecoveryIntervalMs, shutdownAwaitSeconds, instanceId,
                DEFAULT_MAX_SCAN_ENTRIES, DEFAULT_CLAIM_SHUFFLE_WINDOW, DEFAULT_CANDIDATE_BUFFER_TTL_MS);
    }

    /**
     * Normalize a pod/instance identifier so it is clean and bounded for logs and diagnostics.
     */
    public static String cleanInstanceId(String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw.trim().replace('.', '-');
        String cleaned = INVALID_INSTANCE_ID_CHARS.matcher(normalized).replaceAll("");
        return cleaned.length() > MAX_INSTANCE_ID_LENGTH ? cleaned.substring(0, MAX_INSTANCE_ID_LENGTH) : cleaned;
    }

    private static String resolveInstanceId(String raw) {
        String cleaned = cleanInstanceId(raw);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        return "runtime-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
