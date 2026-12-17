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
        boolean partitionProcessedByDate
) {
    private static final Logger LOGGER = LoggerFactory.getLogger(RuntimeSftpProperties.class);
    private static final String PREFIX = "sftp.runtime";

    public static final String DEFAULT_HOST = "localhost";
    public static final int DEFAULT_PORT = 2223;
    public static final String DEFAULT_USER = "runtimeuser";
    public static final String DEFAULT_REMOTE_DIR = "/";
    public static final long DEFAULT_SESSION_WAIT_TIMEOUT_MS = 10_000L;
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final long DEFAULT_MAX_FILE_SIZE_BYTES = 26_214_400L; // 25 MiB

    @ConstructorBinding
    public RuntimeSftpProperties {
        host = PropertyValidation.defaultIfBlank(host, DEFAULT_HOST);
        port = PropertyValidation.validPortOrDefault(LOGGER, PREFIX, port, DEFAULT_PORT);
        user = PropertyValidation.defaultIfBlank(user, DEFAULT_USER);
        password = password == null ? "" : password;
        remoteDir = PropertyValidation.defaultIfBlank(remoteDir, DEFAULT_REMOTE_DIR);
        sessionWaitTimeoutMs = PropertyValidation.positiveLongOrDefault(
                LOGGER, PREFIX, "session-wait-timeout-ms", sessionWaitTimeoutMs, DEFAULT_SESSION_WAIT_TIMEOUT_MS);
        connectTimeoutMs = PropertyValidation.positiveIntOrDefault(
                LOGGER, PREFIX, "connect-timeout-ms", connectTimeoutMs, DEFAULT_CONNECT_TIMEOUT_MS);
        maxFileSizeBytes = PropertyValidation.positiveLongOrDefault(
                LOGGER, PREFIX, "max-file-size-bytes", maxFileSizeBytes, DEFAULT_MAX_FILE_SIZE_BYTES);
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
                maxFileSizeBytes, false);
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
                + "]";
    }
}
