package be.pxl.services.runtime.processor;

import java.util.Objects;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.domain.ActiveMappingPackage;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.mapping.MappingPackageParser;
import be.pxl.services.runtime.mapping.XmlConversionEngine;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.storage.MappingPackageStorage;

/**
 * Primary {@link InterfaceProcessor} that fetches the active mapping package for a claimed
 * customer interface, parses its rules, converts the XML document, and dispatches the result.
 */
@Component
@Primary
public class MappingInterfaceProcessor implements InterfaceProcessor {

    private final MappingPackageStorage mappingPackageStorage;
    private final MappingPackageParser mappingPackageParser;
    private final XmlConversionEngine xmlConversionEngine;
    private final ConvertedInterfaceDispatcher convertedInterfaceDispatcher;

    public MappingInterfaceProcessor(
            MappingPackageStorage mappingPackageStorage,
            MappingPackageParser mappingPackageParser,
            XmlConversionEngine xmlConversionEngine,
            @Qualifier("sftpConvertedInterfaceDispatcher") ConvertedInterfaceDispatcher convertedInterfaceDispatcher) {
        this.mappingPackageStorage = Objects.requireNonNull(
                mappingPackageStorage, "mappingPackageStorage must not be null");
        this.mappingPackageParser = Objects.requireNonNull(
                mappingPackageParser, "mappingPackageParser must not be null");
        this.xmlConversionEngine = Objects.requireNonNull(
                xmlConversionEngine, "xmlConversionEngine must not be null");
        this.convertedInterfaceDispatcher = Objects.requireNonNull(
                convertedInterfaceDispatcher, "convertedInterfaceDispatcher must not be null");
    }

    @Override
    public void process(ClaimedInterface claimedInterface, byte[] xmlContent) {
        if (claimedInterface == null) {
            throw new IllegalArgumentException("claimedInterface must not be null");
        }
        if (xmlContent == null || xmlContent.length == 0) {
            throw new InvalidXmlException(
                    "Interface payload is empty for file: " + claimedInterface.filename());
        }

        ActiveMappingPackage activePackage = mappingPackageStorage.getActivePackage(
                claimedInterface.customer(),
                claimedInterface.messageType());
        if (activePackage == null) {
            throw new InvalidMappingPackageException(
                    "Active mapping package is missing for customer="
                            + claimedInterface.customer()
                            + " type=" + claimedInterface.messageType());
        }

        MappingPackageDefinition definition = mappingPackageParser.parse(activePackage.mappingPackage());
        byte[] convertedXml = xmlConversionEngine.convert(xmlContent, definition);
        convertedInterfaceDispatcher.dispatch(
                new ConvertedInterface(claimedInterface, activePackage.version(), convertedXml));
    }

    @Override
    public boolean handlesProcessedFinalization() {
        return convertedInterfaceDispatcher.handlesProcessedFinalization();
    }
}
