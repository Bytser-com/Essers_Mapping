package be.pxl.services.runtime.config;

import org.apache.sshd.sftp.client.SftpClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.integration.file.remote.session.CachingSessionFactory;
import org.springframework.integration.file.remote.session.SessionFactory;
import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

/**
 * Infrastructure beans for SFTP access to {@code sftp-shared} (mapping packages).
 * The beans have their own names, so they can live next to the {@code sftp-runtime} beans.
 */
@Configuration
@EnableConfigurationProperties(SharedSftpProperties.class)
public class SharedSftpConfig {

    public static final String SHARED_SFTP_CONNECTION = "sharedSftpConnection";
    public static final String SHARED_SFTP_SESSION_FACTORY = "sharedSftpSessionFactory";
    public static final String SHARED_SFTP_TEMPLATE = "sharedSftpTemplate";

    // Own bean, so Spring closes the SSH client and its threads when the application stops
    @Bean(name = SHARED_SFTP_CONNECTION)
    public DefaultSftpSessionFactory sharedSftpConnection(
            SharedSftpProperties sftpProperties,
            ResourceLoader resourceLoader
    ) {
        // Dedicated SSH connection per pooled session distributes load across sftp-shared replicas
        // and avoids single-TCP contention, SSH MaxSessions limits, and virtual-thread pinning.
        DefaultSftpSessionFactory factory = new DefaultSftpSessionFactory(false);
        factory.setHost(sftpProperties.host());
        factory.setPort(sftpProperties.port());
        factory.setUser(sftpProperties.user());
        if (!sftpProperties.password().isEmpty()) {
            factory.setPassword(sftpProperties.password());
        }
        if (sftpProperties.knownHosts() != null && !sftpProperties.knownHosts().isBlank()) {
            factory.setKnownHostsResource(resourceLoader.getResource(sftpProperties.knownHosts()));
        }
        factory.setAllowUnknownKeys(sftpProperties.allowUnknownKeys());
        factory.setTimeout(sftpProperties.timeoutMs());
        return factory;
    }

    @Bean(name = SHARED_SFTP_SESSION_FACTORY)
    public SessionFactory<SftpClient.DirEntry> sharedSftpSessionFactory(
            @Qualifier(SHARED_SFTP_CONNECTION) DefaultSftpSessionFactory connection,
            SharedSftpProperties sftpProperties
    ) {
        CachingSessionFactory<SftpClient.DirEntry> cachingFactory =
                new CachingSessionFactory<>(connection, sftpProperties.poolSize());
        cachingFactory.setSessionWaitTimeout(sftpProperties.timeoutMs());
        // Avoid per-borrow SFTP round-trips; stale sessions are evicted and retried on transport errors.
        cachingFactory.setTestSession(false);
        return cachingFactory;
    }

    @Bean(name = SHARED_SFTP_TEMPLATE)
    public SftpRemoteFileTemplate sharedSftpTemplate(
            @Qualifier(SHARED_SFTP_SESSION_FACTORY) SessionFactory<SftpClient.DirEntry> sessionFactory
    ) {
        return new SftpRemoteFileTemplate(sessionFactory);
    }
}
