package be.pxl.services.runtime.processor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Fallback;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.domain.ActiveMappingPackage;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.storage.MappingPackageStorage;

/**
 * Default fallback processor that validates each claimed customer XML interface
 * and resolves the customer's active mapping package from {@code sftp-shared}
 * until downstream XML conversion and delivery (US 152/55) are wired into {@link InterfaceProcessor}.
 */
@Component
@Fallback
public class MappingPackageInterfaceProcessor implements InterfaceProcessor {

    private static final Logger LOGGER = LoggerFactory.getLogger(MappingPackageInterfaceProcessor.class);

    private final MappingPackageStorage mappingPackageStorage;

    public MappingPackageInterfaceProcessor(MappingPackageStorage mappingPackageStorage) {
        this.mappingPackageStorage = mappingPackageStorage;
    }

    @Override
    public void process(ClaimedInterface claimedInterface, byte[] xmlContent) {
        if (claimedInterface == null) {
            throw new IllegalArgumentException("claimedInterface must not be null");
        }
        if (xmlContent == null || xmlContent.length == 0) {
            throw new IllegalArgumentException(
                    "Interface payload is empty for file: " + claimedInterface.filename());
        }

        ActiveMappingPackage activePackage = mappingPackageStorage.getActivePackage(
                claimedInterface.customer(), claimedInterface.messageType());

        LOGGER.debug("Resolved active mapping package version={} for customer={} type={} file={} sizeBytes={}",
                activePackage.version(),
                claimedInterface.customer(),
                claimedInterface.messageType(),
                claimedInterface.filename(),
                xmlContent.length);
    }
}
