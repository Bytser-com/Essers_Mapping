package be.pxl.services.runtime;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.config.RuntimeSftpProperties;
import be.pxl.services.runtime.config.SharedSftpProperties;

/**
 * Concise test factories for Runtime configuration property records.
 */
public final class RuntimeTestProperties {

    private RuntimeTestProperties() {
    }

    public static RuntimeSftpProperties runtimeSftp(
            int port,
            String user,
            String password,
            long maxFileSizeBytes,
            boolean partitionProcessedByDate
    ) {
        return new RuntimeSftpProperties(
                "127.0.0.1", port, user, password,
                null, null, null, "/", true,
                5_000L, 5_000, maxFileSizeBytes, partitionProcessedByDate,
                RuntimeSftpProperties.DEFAULT_ALLOWED_EXTENSIONS
        );
    }

    public static SharedSftpProperties sharedSftp(
            int port,
            String user,
            String password,
            int poolSize,
            long cacheTtlMs
    ) {
        return new SharedSftpProperties(
                "127.0.0.1", port, user, password,
                null, "/Packages", true, 5_000, poolSize, cacheTtlMs
        );
    }

    public static RuntimePollerProperties poller(
            long baseIntervalMs,
            long maxJitterMs,
            long minFileAgeMs,
            int concurrency,
            int shutdownAwaitSeconds,
            String instanceId
    ) {
        return new RuntimePollerProperties(
                true,
                baseIntervalMs,
                maxJitterMs,
                minFileAgeMs,
                concurrency,
                RuntimePollerProperties.DEFAULT_STALE_CLAIM_TIMEOUT_MS,
                RuntimePollerProperties.DEFAULT_STALE_RECOVERY_INTERVAL_MS,
                shutdownAwaitSeconds,
                instanceId,
                RuntimePollerProperties.DEFAULT_MAX_SCAN_ENTRIES,
                RuntimePollerProperties.DEFAULT_CLAIM_SHUFFLE_WINDOW,
                RuntimePollerProperties.DEFAULT_CANDIDATE_BUFFER_TTL_MS
        );
    }
}
