package be.pxl.services.runtime.processor;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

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
import tools.jackson.databind.JsonNode;

/**
 * {@link InterfaceProcessor} that fetches the active mapping package for a claimed
 * customer interface, parses (and caches) its rules, converts the XML document, and
 * dispatches the result.
 */
@Component
public class MappingInterfaceProcessor implements InterfaceProcessor {

    private static final int MAX_PARSED_DEFINITIONS = 256;

    private final MappingPackageStorage mappingPackageStorage;
    private final MappingPackageParser mappingPackageParser;
    private final XmlConversionEngine xmlConversionEngine;
    private final ConvertedInterfaceDispatcher convertedInterfaceDispatcher;
    private final ConcurrentHashMap<JsonIdentityKey, MappingPackageDefinition> parsedDefinitionCache =
            new ConcurrentHashMap<>();

    public MappingInterfaceProcessor(
            MappingPackageStorage mappingPackageStorage,
            MappingPackageParser mappingPackageParser,
            XmlConversionEngine xmlConversionEngine,
            ConvertedInterfaceDispatcher convertedInterfaceDispatcher) {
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

        MappingPackageDefinition definition = resolveDefinition(activePackage.mappingPackage());
        byte[] convertedXml = xmlConversionEngine.convert(xmlContent, definition);
        convertedInterfaceDispatcher.dispatch(
                new ConvertedInterface(claimedInterface, activePackage.version(), convertedXml));
    }

    private MappingPackageDefinition resolveDefinition(JsonNode mappingPackageJson) {
        if (mappingPackageJson == null) {
            return mappingPackageParser.parse(null);
        }
        JsonIdentityKey key = new JsonIdentityKey(mappingPackageJson);
        MappingPackageDefinition cached = parsedDefinitionCache.get(key);
        if (cached != null) {
            return cached;
        }
        MappingPackageDefinition parsed = mappingPackageParser.parse(mappingPackageJson);
        if (parsedDefinitionCache.size() >= MAX_PARSED_DEFINITIONS) {
            parsedDefinitionCache.clear();
        }
        parsedDefinitionCache.put(key, parsed);
        return parsed;
    }

    private static final class JsonIdentityKey {
        private final JsonNode node;

        private JsonIdentityKey(JsonNode node) {
            this.node = node;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof JsonIdentityKey that && this.node == that.node;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(node);
        }
    }
}
