package be.pxl.services.runtime.processor;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;

/**
 * Primary {@link ConvertedInterfaceDispatcher} (US 55) that atomically writes the converted
 * H. Essers XML into {@code processed/} on {@code sftp-runtime} and removes the original
 * claimed source file from {@code processing/} within a single pooled SFTP session.
 */
@Component
public class SftpConvertedInterfaceDispatcher implements ConvertedInterfaceDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpConvertedInterfaceDispatcher.class);

    private final RuntimeInterfaceStorage runtimeInterfaceStorage;

    public SftpConvertedInterfaceDispatcher(RuntimeInterfaceStorage runtimeInterfaceStorage) {
        this.runtimeInterfaceStorage = Objects.requireNonNull(
                runtimeInterfaceStorage, "runtimeInterfaceStorage must not be null");
    }

    @Override
    public void dispatch(ConvertedInterface convertedInterface) {
        if (convertedInterface == null) {
            throw new IllegalArgumentException("convertedInterface must not be null");
        }
        ClaimedInterface source = convertedInterface.source();
        String deliveredPath = runtimeInterfaceStorage.deliverConvertedToProcessed(
                source, convertedInterface.convertedXml());
        LOGGER.debug(
                "Delivered converted XML to {} for customer={} type={} packageVersion={} outputBytes={}",
                deliveredPath,
                source.customer(),
                source.messageType(),
                convertedInterface.packageVersion(),
                convertedInterface.convertedXml().length);
    }

    @Override
    public boolean handlesProcessedFinalization() {
        return true;
    }
}
