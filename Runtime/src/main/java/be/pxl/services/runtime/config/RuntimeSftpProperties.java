package be.pxl.services.runtime.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for connecting to the {@code sftp-runtime} server.
 * Credentials are supplied exclusively via environment variables or secrets and
 * are always redacted in {@link #toString()}.
 */
@ConfigurationProperties(prefix = "sftp.runtime")
public record RuntimeSftpProperties(
        String host,
        int port,
        String user,
        String password,
        String privateKey,
        String privateKeyPassphrase,
        String knownHosts,
        String remoteDir,
        boolean allowUnknownKeys,
        long sessionWaitTimeoutMs,
        int connectTimeoutMs,
        long maxFileSizeBytes,
        boolean partitionProcessedByDate,
        ProcessedMode processedMode
) {
    /**
     * Strategy for handling claimed XML interfaces in {@code processing/} after successful processing.
     */
    public enum ProcessedMode {
        /** Move into flat {@code processed/<filename>}. */
        FLAT,
        /** Move into UTC date-partitioned {@code processed/YYYY-MM-DD/<filename>}. */
        DATE_PARTITIONED,
        /** Delete immediately from {@code processing/} after confirmed processing (ideal for 1M+ files/day). */
        DELETE
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(RuntimeSftpProperties.class);

    public static final String DEFAULT_HOST = "localhost";
    public static final int DEFAULT_PORT = 2223;
    public static final int MAX_PORT = 65_535;
    public static final String DEFAULT_USER = "runtimeuser";
    public static final String DEFAULT_REMOTE_DIR = "/Clients";
    public static final long DEFAULT_SESSION_WAIT_TIMEOUT_MS = 10_000L;
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final long DEFAULT_MAX_FILE_SIZE_BYTES = 26_214_400L; // 25 MiB

    @ConstructorBinding
    public RuntimeSftpProperties {
        host = defaultIfBlank(host, DEFAULT_HOST);
        port = validatePort(port);
        user = defaultIfBlank(user, DEFAULT_USER);
        password = password == null ? "" : password;
        remoteDir = defaultIfBlank(remoteDir, DEFAULT_REMOTE_DIR);
        sessionWaitTimeoutMs = positiveLongOrDefault(
                "session-wait-timeout-ms", sessionWaitTimeoutMs, DEFAULT_SESSION_WAIT_TIMEOUT_MS);
        connectTimeoutMs = positiveIntOrDefault(
                "connect-timeout-ms", connectTimeoutMs, DEFAULT_CONNECT_TIMEOUT_MS);
        maxFileSizeBytes = positiveLongOrDefault(
                "max-file-size-bytes", maxFileSizeBytes, DEFAULT_MAX_FILE_SIZE_BYTES);
        processedMode = resolveProcessedMode(processedMode, partitionProcessedByDate);
    }

    private static String defaultIfBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static int validatePort(int port) {
        if (port <= 0 || port > MAX_PORT) {
            LOGGER.warn("Invalid sftp.runtime.port={} (expected 1..{}); falling back to {}",
                    port, MAX_PORT, DEFAULT_PORT);
            return DEFAULT_PORT;
        }
        return port;
    }

    private static long positiveLongOrDefault(String propertyName, long value, long fallback) {
        if (value <= 0) {
            LOGGER.warn("Invalid sftp.runtime.{}={}; falling back to {}", propertyName, value, fallback);
            return fallback;
        }
        return value;
    }

    private static int positiveIntOrDefault(String propertyName, int value, int fallback) {
        if (value <= 0) {
            LOGGER.warn("Invalid sftp.runtime.{}={}; falling back to {}", propertyName, value, fallback);
            return fallback;
        }
        return value;
    }

    private static ProcessedMode resolveProcessedMode(ProcessedMode mode, boolean partitionProcessedByDate) {
        if (mode == null) {
            return partitionProcessedByDate ? ProcessedMode.DATE_PARTITIONED : ProcessedMode.FLAT;
        }
        if (mode == ProcessedMode.FLAT && partitionProcessedByDate) {
            // Preserve legacy SFTP_RUNTIME_PARTITION_PROCESSED_BY_DATE=true override
            return ProcessedMode.DATE_PARTITIONED;
        }
        return mode;
    }

    public RuntimeSftpProperties(
            String host,
            int port,
            String user,
            String password,
            String privateKey,
            String privateKeyPassphrase,
            String knownHosts,
            String remoteDir,
            boolean allowUnknownKeys,
            long sessionWaitTimeoutMs,
            int connectTimeoutMs,
            long maxFileSizeBytes
    ) {
        this(host, port, user, password, privateKey, privateKeyPassphrase, knownHosts,
                remoteDir, allowUnknownKeys, sessionWaitTimeoutMs, connectTimeoutMs,
                maxFileSizeBytes, false, ProcessedMode.FLAT);
    }

    @Override
    public String toString() {
        return "RuntimeSftpProperties[host=" + host
                + ", port=" + port
                + ", user=" + user
                + ", password=****"
                + ", privateKey=" + (privateKey == null || privateKey.isBlank() ? "" : "<configured>")
                + ", privateKeyPassphrase=****"
                + ", knownHosts=" + (knownHosts == null ? "" : knownHosts)
                + ", remoteDir=" + remoteDir
                + ", allowUnknownKeys=" + allowUnknownKeys
                + ", sessionWaitTimeoutMs=" + sessionWaitTimeoutMs
                + ", connectTimeoutMs=" + connectTimeoutMs
                + ", maxFileSizeBytes=" + maxFileSizeBytes
                + ", partitionProcessedByDate=" + partitionProcessedByDate
                + ", processedMode=" + processedMode
                + "]";
    }
}
