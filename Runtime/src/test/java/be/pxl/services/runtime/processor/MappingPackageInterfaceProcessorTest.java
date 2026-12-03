package be.pxl.services.runtime.processor;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import be.pxl.services.runtime.domain.ActiveMappingPackage;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.SharedStorageException;
import be.pxl.services.runtime.storage.MappingPackageStorage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MappingPackageInterfaceProcessorTest {

    private MappingPackageStorage mappingPackageStorage;
    private MappingPackageInterfaceProcessor processor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        mappingPackageStorage = mock(MappingPackageStorage.class);
        processor = new MappingPackageInterfaceProcessor(mappingPackageStorage);
    }

    @Test
    @DisplayName("Validates payload and resolves active mapping package for claimed customer and messageType")
    void processesValidPayloadAndResolvesActivePackage() throws Exception {
        ClaimedInterface claimed = sampleClaimed();
        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon", "outbound", "v2", ActiveMappingPackage.STATUS_ACTIVE,
                "2026-11-20T10:00:00Z", "lead_analyst", objectMapper.readTree("{\"mappings\":[]}")
        );
        when(mappingPackageStorage.getActivePackage("nouryon", "outbound")).thenReturn(activePackage);

        assertDoesNotThrow(() -> processor.process(claimed, "<order/>".getBytes(StandardCharsets.UTF_8)));
        verify(mappingPackageStorage).getActivePackage("nouryon", "outbound");
    }

    @Test
    @DisplayName("Rejects null metadata or empty payloads before querying sftp-shared")
    void rejectsInvalidInputs() {
        ClaimedInterface claimed = sampleClaimed();

        assertThrows(IllegalArgumentException.class,
                () -> processor.process(null, "<x/>".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> processor.process(claimed, null));
        assertThrows(IllegalArgumentException.class, () -> processor.process(claimed, new byte[0]));
        verifyNoInteractions(mappingPackageStorage);
    }

    @Test
    @DisplayName("Propagates MappingPackageNotFoundException and SharedStorageException to poller")
    void propagatesStorageExceptions() {
        ClaimedInterface claimed = sampleClaimed();
        byte[] xml = "<order/>".getBytes(StandardCharsets.UTF_8);

        when(mappingPackageStorage.getActivePackage("nouryon", "outbound"))
                .thenThrow(new MappingPackageNotFoundException("missing"))
                .thenThrow(new SharedStorageException("sftp-shared down"));

        assertThrows(MappingPackageNotFoundException.class, () -> processor.process(claimed, xml));
        assertThrows(SharedStorageException.class, () -> processor.process(claimed, xml));
    }

    private static ClaimedInterface sampleClaimed() {
        return new ClaimedInterface(
                "nouryon", "outbound", "order1.xml", "/Clients/nouryon/outbound",
                "/Clients/nouryon/outbound/processing/order1.xml.pod1.processing"
        );
    }
}
