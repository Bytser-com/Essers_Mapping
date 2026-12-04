package be.pxl.services.runtime.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for connecting to the {@code sftp-shared} server with the mapping packages.
 * This is a different server than {@code sftp-runtime} with the customer interfaces ({@code sftp.runtime.*}).
 */
@ConfigurationProperties(prefix = "sftp.shared")
public record SharedSftpProperties(
        String host,
        int port,
        String user,
        String password,
        String knownHosts,
        String packagesPath,
        boolean allowUnknownKeys,
        int timeoutMs,
        int poolSize,
        Long cacheTtlMs
) {
    public static final String DEFAULT_HOST = "localhost";
    public static final int DEFAULT_PORT = 2222;
    public static final String DEFAULT_USER = "shareduser";
    public static final String DEFAULT_PACKAGES_PATH = "/Packages";
    public static final int DEFAULT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_POOL_SIZE = 10;
    public static final long DEFAULT_CACHE_TTL_MS = 30_000L;

    @ConstructorBinding
    public SharedSftpProperties {
        if (host == null || host.isBlank()) {
            host = DEFAULT_HOST;
        }
        if (port <= 0 || port > 65_535) {
            port = DEFAULT_PORT;
        }
        if (user == null || user.isBlank()) {
            user = DEFAULT_USER;
        }
        if (password == null) {
            password = "";
        }
        if (packagesPath == null || packagesPath.isBlank()) {
            packagesPath = DEFAULT_PACKAGES_PATH;
        }
        if (timeoutMs <= 0) {
            timeoutMs = DEFAULT_TIMEOUT_MS;
        }
        if (poolSize <= 0) {
            poolSize = DEFAULT_POOL_SIZE;
        }
        if (cacheTtlMs == null) {
            cacheTtlMs = DEFAULT_CACHE_TTL_MS;
        } else if (cacheTtlMs < 0) {
            cacheTtlMs = 0L;
        }
    }

    public SharedSftpProperties(
            String host,
            int port,
            String user,
            String password,
            String packagesPath,
            boolean allowUnknownKeys,
            int timeoutMs,
            int poolSize
    ) {
        this(host, port, user, password, null, packagesPath, allowUnknownKeys, timeoutMs, poolSize, DEFAULT_CACHE_TTL_MS);
    }

    // Never print the password, also not when the properties end up in a log
    @Override
    public String toString() {
        return "SharedSftpProperties[host=" + host + ", port=" + port + ", user=" + user
                + ", password=****, knownHosts=" + (knownHosts == null ? "" : knownHosts)
                + ", packagesPath=" + packagesPath + ", allowUnknownKeys=" + allowUnknownKeys
                + ", timeoutMs=" + timeoutMs + ", poolSize=" + poolSize
                + ", cacheTtlMs=" + cacheTtlMs + "]";
    }
}
