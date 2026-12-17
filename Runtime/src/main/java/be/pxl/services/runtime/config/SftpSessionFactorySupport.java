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

    static DefaultSftpSessionFactory createDelegateFactory(
            String host,
            int port,
            String user,
            String password,
            String privateKey,
            String privateKeyPassphrase,
            String knownHosts,
            boolean allowUnknownKeys,
            int timeoutMs,
            ResourceLoader resourceLoader
    ) {
        // Dedicated SSH connection per pooled session avoids single-TCP pinning & SSH MaxSessions limits.
        DefaultSftpSessionFactory factory = new DefaultSftpSessionFactory(false);
        factory.setHost(host);
        factory.setPort(port);
        factory.setUser(user);
        factory.setTimeout(timeoutMs);
        if (password != null && !password.isEmpty()) {
            factory.setPassword(password);
        }
        if (privateKey != null && !privateKey.isBlank()) {
            factory.setPrivateKey(resourceLoader.getResource(privateKey));
            if (privateKeyPassphrase != null && !privateKeyPassphrase.isEmpty()) {
                factory.setPrivateKeyPassphrase(privateKeyPassphrase);
            }
        }
        if (knownHosts != null && !knownHosts.isBlank()) {
            factory.setKnownHostsResource(resourceLoader.getResource(knownHosts));
        }
        factory.setAllowUnknownKeys(allowUnknownKeys);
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
