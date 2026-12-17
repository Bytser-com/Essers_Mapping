package be.pxl.services.runtime.config;

import org.apache.sshd.sftp.client.SftpClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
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
        return SftpSessionFactorySupport.createDelegateFactory(
                new SftpSessionFactorySupport.SftpEndpoint(
                        sftpProperties.host(),
                        sftpProperties.port(),
                        sftpProperties.timeoutMs(),
                        sftpProperties.knownHosts(),
                        sftpProperties.allowUnknownKeys()),
                SftpSessionFactorySupport.SftpCredentials.passwordOnly(
                        sftpProperties.user(),
                        sftpProperties.password()),
                resourceLoader);
    }

    @Bean(name = SHARED_SFTP_SESSION_FACTORY)
    public SessionFactory<SftpClient.DirEntry> sharedSftpSessionFactory(
            @Qualifier(SHARED_SFTP_CONNECTION) DefaultSftpSessionFactory connection,
            SharedSftpProperties sftpProperties
    ) {
        return SftpSessionFactorySupport.createCachingSessionFactory(
                connection, sftpProperties.poolSize(), sftpProperties.timeoutMs());
    }

    @Bean(name = SHARED_SFTP_TEMPLATE)
    public SftpRemoteFileTemplate sharedSftpTemplate(
            @Qualifier(SHARED_SFTP_SESSION_FACTORY) SessionFactory<SftpClient.DirEntry> sessionFactory
    ) {
        return new SftpRemoteFileTemplate(sessionFactory);
    }
}
