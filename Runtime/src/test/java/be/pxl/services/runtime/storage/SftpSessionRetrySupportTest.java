package be.pxl.services.runtime.storage;

import java.io.EOFException;
import java.net.SocketException;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.sshd.common.SshException;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;

import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.SharedStorageException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SftpSessionRetrySupportTest {

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("Marks stale pooled session dirty and retries once on broken SSH transport")
    void marksDirtyAndRetriesOnceOnTransportError() {
        SftpRemoteFileTemplate template = mock(SftpRemoteFileTemplate.class);
        Session<SftpClient.DirEntry> brokenSession = mock(Session.class);
        Session<SftpClient.DirEntry> freshSession = mock(Session.class);
        AtomicInteger attempts = new AtomicInteger(0);

        when(template.execute(any())).thenAnswer(inv -> {
            SessionCallback<SftpClient.DirEntry, Object> callback = inv.getArgument(0);
            int attempt = attempts.incrementAndGet();
            try {
                return callback.doInSession(attempt == 1 ? brokenSession : freshSession);
            } catch (Exception ex) {
                throw new IllegalStateException("Wrapped template error", ex);
            }
        });

        String result = SftpSessionRetrySupport.executeWithRetry(template, session -> {
            if (session == brokenSession) {
                throw new SocketException("Connection reset by peer");
            }
            return "recovered";
        });

        assertEquals("recovered", result);
        assertEquals(2, attempts.get());
        verify(brokenSession).dirty();
        verify(freshSession, never()).dirty();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("Does not retry or dirty session on SFTP protocol or domain exceptions")
    void doesNotRetryOnSftpProtocolError() {
        SftpRemoteFileTemplate template = mock(SftpRemoteFileTemplate.class);
        Session<SftpClient.DirEntry> session = mock(Session.class);
        AtomicInteger attempts = new AtomicInteger(0);

        when(template.execute(any())).thenAnswer(inv -> {
            SessionCallback<SftpClient.DirEntry, Object> callback = inv.getArgument(0);
            attempts.incrementAndGet();
            try {
                return callback.doInSession(session);
            } catch (Exception ex) {
                throw new IllegalStateException("Wrapped SFTP error", ex);
            }
        });

        assertThrows(IllegalStateException.class, () -> SftpSessionRetrySupport.executeWithRetry(template, s -> {
            throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Denied");
        }));

        assertEquals(1, attempts.get());
        verify(session, never()).dirty();
    }

    @Test
    @DisplayName("Classifies transport errors vs SFTP/domain errors accurately")
    void classifiesRecoverableErrors() {
        assertTrue(SftpSessionRetrySupport.isRecoverableTransportError(new SshException("Session closed")));
        assertTrue(SftpSessionRetrySupport.isRecoverableTransportError(new ClosedChannelException()));
        assertTrue(SftpSessionRetrySupport.isRecoverableTransportError(new EOFException("Unexpected EOF")));
        assertTrue(SftpSessionRetrySupport.isRecoverableTransportError(
                new RuntimeException("outer", new SocketException("Broken pipe"))));

        assertFalse(SftpSessionRetrySupport.isRecoverableTransportError(
                new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "Missing")));
        assertFalse(SftpSessionRetrySupport.isRecoverableTransportError(
                new InterfacePayloadTooLargeException("Too big")));
        assertFalse(SftpSessionRetrySupport.isRecoverableTransportError(
                new InvalidMappingPackageException("MPackage.json is not valid JSON")));
        assertFalse(SftpSessionRetrySupport.isRecoverableTransportError(
                new MappingPackageNotFoundException("Not found")));
        assertFalse(SftpSessionRetrySupport.isRecoverableTransportError(
                new SharedStorageException("SFTP error")));
    }
}
