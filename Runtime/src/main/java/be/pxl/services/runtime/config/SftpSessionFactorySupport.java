package be.pxl.services.runtime.config;

import org.apache.sshd.sftp.client.SftpClient;
import org.springframework.core.io.ResourceLoader;
import org.springframework.integration.file.remote.session.CachingSessionFactory;
import org.springframework.integration.file.remote.session.SessionFactory;
import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;

/**
 * Shared factory helpers for building dedicated-connection SFTP session pools.
 */
final class SftpSessionFactorySupport {

    private SftpSessionFactorySupport() {
    }

    record SftpEndpoint(String host, int port, int timeoutMs, String knownHosts, boolean allowUnknownKeys) {
    }

    record SftpCredentials(String user, String password, String privateKey, String privateKeyPassphrase) {
        static SftpCredentials passwordOnly(String user, String password) {
            return new SftpCredentials(user, password, null, null);
        }
    }

    static DefaultSftpSessionFactory createDelegateFactory(
            SftpEndpoint endpoint,
            SftpCredentials credentials,
            ResourceLoader resourceLoader
    ) {
        // Dedicated SSH connection per pooled session avoids single-TCP pinning & SSH MaxSessions limits.
        DefaultSftpSessionFactory factory = new DefaultSftpSessionFactory(false);
        factory.setHost(endpoint.host());
        factory.setPort(endpoint.port());
        factory.setUser(credentials.user());
        factory.setTimeout(endpoint.timeoutMs());
        if (credentials.password() != null && !credentials.password().isEmpty()) {
            factory.setPassword(credentials.password());
        }
        if (credentials.privateKey() != null && !credentials.privateKey().isBlank()) {
            factory.setPrivateKey(resourceLoader.getResource(credentials.privateKey()));
            if (credentials.privateKeyPassphrase() != null && !credentials.privateKeyPassphrase().isEmpty()) {
                factory.setPrivateKeyPassphrase(credentials.privateKeyPassphrase());
            }
        }
        if (endpoint.knownHosts() != null && !endpoint.knownHosts().isBlank()) {
            factory.setKnownHostsResource(resourceLoader.getResource(endpoint.knownHosts()));
        }
        factory.setAllowUnknownKeys(endpoint.allowUnknownKeys());
        return factory;
    }

    static SessionFactory<SftpClient.DirEntry> createCachingSessionFactory(
            DefaultSftpSessionFactory delegateFactory,
            int poolSize,
            long sessionWaitTimeoutMs
    ) {
        CachingSessionFactory<SftpClient.DirEntry> cachingFactory =
                new CachingSessionFactory<>(delegateFactory, poolSize);
        cachingFactory.setSessionWaitTimeout(sessionWaitTimeoutMs);
        // Avoid per-borrow SFTP round-trips; stale sessions are evicted and retried on transport errors.
        cachingFactory.setTestSession(false);
        return cachingFactory;
    }
}
