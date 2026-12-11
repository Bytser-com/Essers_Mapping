package be.pxl.services.runtime.storage;

import java.io.EOFException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedChannelException;

import org.apache.sshd.common.SshException;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.SharedStorageException;

/**
 * Executes pooled SFTP callbacks with transparent eviction and single retry when an idle
 * pooled SSH connection breaks (for example after an SFTPGo pod restart), eliminating the
 * per-borrow {@code testSession(true)} network round-trip on the healthy fast path.
 */
final class SftpSessionRetrySupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpSessionRetrySupport.class);

    private SftpSessionRetrySupport() {
    }

    static <T> T executeWithRetry(
            SftpRemoteFileTemplate template,
            SessionCallback<SftpClient.DirEntry, T> callback
    ) {
        try {
            return executeMarkingDirtyOnTransportError(template, callback);
        } catch (RuntimeException firstEx) {
            if (!isRecoverableTransportError(firstEx)) {
                throw firstEx;
            }
            LOGGER.debug("Evicted stale SFTP session after transport error ({}); retrying once on fresh session",
                    firstEx.getMessage());
            return executeMarkingDirtyOnTransportError(template, callback);
        }
    }

    private static <T> T executeMarkingDirtyOnTransportError(
            SftpRemoteFileTemplate template,
            SessionCallback<SftpClient.DirEntry, T> callback
    ) {
        return template.execute(session -> {
            try {
                return callback.doInSession(session);
            } catch (Exception ex) {
                if (isRecoverableTransportError(ex)) {
                    session.dirty();
                }
                throw ex;
            }
        });
    }

    static boolean isRecoverableTransportError(Throwable error) {
        boolean sawTransportError = false;
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SftpException
                    || current instanceof InterfacePayloadTooLargeException
                    || current instanceof InvalidMappingPackageException
                    || current instanceof MappingPackageNotFoundException
                    || current instanceof SharedStorageException) {
                return false;
            }
            if (current instanceof SshException
                    || current instanceof ClosedChannelException
                    || current instanceof EOFException
                    || current instanceof SocketException
                    || current instanceof SocketTimeoutException) {
                sawTransportError = true;
            }
        }
        return sawTransportError;
    }
}
