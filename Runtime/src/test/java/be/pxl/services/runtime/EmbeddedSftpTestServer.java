package be.pxl.services.runtime;

import java.io.IOException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.server.SftpFileSystemAccessor;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.apache.sshd.sftp.server.SftpSubsystemProxy;
import org.springframework.integration.file.remote.session.CachingSessionFactory;
import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

/**
 * Shared embedded Apache MINA SSHD server fixture for Runtime SFTP integration tests.
 * Centralizes host-key setup, atomic no-overwrite rename semantics, pooled session creation,
 * server restart simulation, and clean teardown.
 */
public final class EmbeddedSftpTestServer implements AutoCloseable {

    private final Path home;
    private final Path hostKeyPath;
    private final String username;
    private final String password;
    private final boolean atomicNoOverwrite;
    private SshServer sshServer;
    private final DefaultSftpSessionFactory delegateFactory;
    private final CachingSessionFactory<SftpClient.DirEntry> cachingFactory;
    private final SftpRemoteFileTemplate template;

    private EmbeddedSftpTestServer(
            Path home,
            Path hostKeyPath,
            String username,
            String password,
            int poolSize,
            boolean testSession,
            boolean atomicNoOverwrite
    ) throws IOException {
        this.home = home;
        this.hostKeyPath = hostKeyPath;
        this.username = username;
        this.password = password;
        this.atomicNoOverwrite = atomicNoOverwrite;
        this.sshServer = startSshServer(0);

        this.delegateFactory = new DefaultSftpSessionFactory(false);
        this.delegateFactory.setHost("127.0.0.1");
        this.delegateFactory.setPort(this.sshServer.getPort());
        this.delegateFactory.setUser(username);
        this.delegateFactory.setPassword(password);
        this.delegateFactory.setTimeout(5_000);
        this.delegateFactory.setAllowUnknownKeys(true);

        this.cachingFactory = new CachingSessionFactory<>(this.delegateFactory, poolSize);
        this.cachingFactory.setTestSession(testSession);
        this.template = new SftpRemoteFileTemplate(this.cachingFactory);
    }

    public static EmbeddedSftpTestServer start(
            Path tempDir,
            String name,
            String username,
            int poolSize,
            boolean testSession,
            boolean atomicNoOverwrite
    ) throws IOException {
        Path home = Files.createDirectories(tempDir.resolve(name + "-home"));
        Path hostKeyPath = tempDir.resolve(name + "-hostkey.ser");
        String ephemeralPassword = UUID.randomUUID().toString();
        return new EmbeddedSftpTestServer(
                home, hostKeyPath, username, ephemeralPassword, poolSize, testSession, atomicNoOverwrite);
    }

    public Path home() {
        return home;
    }

    public int port() {
        return sshServer.getPort();
    }

    public String username() {
        return username;
    }

    public String password() {
        return password;
    }

    public DefaultSftpSessionFactory delegateFactory() {
        return delegateFactory;
    }

    public CachingSessionFactory<SftpClient.DirEntry> cachingFactory() {
        return cachingFactory;
    }

    public SftpRemoteFileTemplate template() {
        return template;
    }

    /**
     * Stops and restarts the embedded SSH server on the exact same TCP port so existing
     * pooled client connections break and retry logic can be verified end-to-end.
     */
    public void restartOnSamePort() throws IOException {
        int currentPort = sshServer.getPort();
        sshServer.stop(true);
        sshServer = startSshServer(currentPort);
    }

    @Override
    public void close() throws IOException {
        cachingFactory.destroy();
        delegateFactory.destroy();
        if (sshServer != null) {
            sshServer.stop(true);
        }
    }

    private SshServer startSshServer(int port) throws IOException {
        SshServer server = SshServer.setUpDefaultServer();
        server.setPort(port);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(hostKeyPath));
        server.setPasswordAuthenticator((user, pass, session) -> username.equals(user) && password.equals(pass));
        SftpSubsystemFactory subsystemFactory = atomicNoOverwrite
                ? new SftpSubsystemFactory.Builder()
                        .withFileSystemAccessor(atomicNoOverwriteFileSystemAccessor())
                        .build()
                : new SftpSubsystemFactory();
        server.setSubsystemFactories(List.of(subsystemFactory));
        server.setFileSystemFactory(new VirtualFileSystemFactory(home));
        server.start();
        return server;
    }

    /**
     * Enforces atomic no-overwrite rename semantics on the embedded Apache MINA SSHD server,
     * matching OpenSSH {@code sftp-server} (which uses atomic POSIX {@code link(2)+unlink(2)}).
     */
    private static SftpFileSystemAccessor atomicNoOverwriteFileSystemAccessor() {
        ReentrantLock renameLock = new ReentrantLock();
        return new SftpFileSystemAccessor() {
            @Override
            public void renameFile(
                    SftpSubsystemProxy subsystem,
                    Path oldPath,
                    Path newPath,
                    Collection<CopyOption> opts
            ) throws IOException {
                renameLock.lock();
                try {
                    if (!opts.contains(StandardCopyOption.REPLACE_EXISTING)
                            && Files.exists(newPath, LinkOption.NOFOLLOW_LINKS)) {
                        throw new FileAlreadyExistsException(newPath.toString());
                    }
                    SftpFileSystemAccessor.super.renameFile(subsystem, oldPath, newPath, opts);
                } finally {
                    renameLock.unlock();
                }
            }
        };
    }
}
