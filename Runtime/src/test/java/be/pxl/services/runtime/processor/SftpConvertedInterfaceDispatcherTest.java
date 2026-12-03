package be.pxl.services.runtime.processor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;
import be.pxl.services.runtime.exception.RuntimeStorageException;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;

class SftpConvertedInterfaceDispatcherTest {

    private RuntimeInterfaceStorage storage;
    private SftpConvertedInterfaceDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        storage = mock(RuntimeInterfaceStorage.class);
        dispatcher = new SftpConvertedInterfaceDispatcher(storage);
    }

    @Test
    @DisplayName("Constructor rejects null RuntimeInterfaceStorage")
    void constructorRejectsNullStorage() {
        assertThatThrownBy(() -> new SftpConvertedInterfaceDispatcher(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("runtimeInterfaceStorage");
    }

    @Test
    @DisplayName("handlesProcessedFinalization returns true so InterfacePoller skips redundant moveToProcessed")
    void handlesProcessedFinalizationReturnsTrue() {
        assertThat(dispatcher.handlesProcessedFinalization()).isTrue();
    }

    @Test
    @DisplayName("dispatch rejects null ConvertedInterface without touching storage")
    void dispatchRejectsNullConvertedInterface() {
        assertThatThrownBy(() -> dispatcher.dispatch(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("convertedInterface");
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("dispatch delegates converted XML delivery to RuntimeInterfaceStorage")
    void dispatchDelegatesToStorage() {
        ClaimedInterface claimed = sampleClaimed();
        byte[] convertedXml = "<SHP_OBDLV_SAVE_REPLICA05/>".getBytes(StandardCharsets.UTF_8);
        ConvertedInterface converted = new ConvertedInterface(claimed, "v3", convertedXml);

        when(storage.deliverConvertedToProcessed(claimed, convertedXml))
                .thenReturn("/Clients/nouryon/inbound/processed/order_1.xml");

        dispatcher.dispatch(converted);

        verify(storage).deliverConvertedToProcessed(claimed, convertedXml);
    }

    @Test
    @DisplayName("dispatch propagates transient RuntimeStorageException so poller retains file in processing/")
    void dispatchPropagatesRuntimeStorageException() {
        ClaimedInterface claimed = sampleClaimed();
        byte[] convertedXml = "<SHP/>".getBytes(StandardCharsets.UTF_8);
        ConvertedInterface converted = new ConvertedInterface(claimed, "v3", convertedXml);

        when(storage.deliverConvertedToProcessed(claimed, convertedXml))
                .thenThrow(new RuntimeStorageException("sftp-runtime temporarily unreachable"));

        assertThatThrownBy(() -> dispatcher.dispatch(converted))
                .isInstanceOf(RuntimeStorageException.class)
                .hasMessageContaining("sftp-runtime");
    }

    private static ClaimedInterface sampleClaimed() {
        return new ClaimedInterface(
                "nouryon",
                "inbound",
                "order_1.xml",
                "/Clients/nouryon/inbound",
                "/Clients/nouryon/inbound/processing/order_1.xml.1700000000000.abcdef.processing"
        );
    }
}
