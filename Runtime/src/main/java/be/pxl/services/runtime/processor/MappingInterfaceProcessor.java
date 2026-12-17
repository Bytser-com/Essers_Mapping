package be.pxl.services.runtime.processor;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.domain.ActiveMappingPackage;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;
import be.pxl.services.runtime.exception.InvalidInterfaceInputException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.UnsupportedInterfaceFormatException;
import be.pxl.services.runtime.mapping.FileTypeDetector;
import be.pxl.services.runtime.mapping.InterfaceConverter;
import be.pxl.services.runtime.mapping.MappingPackageParser;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.storage.MappingPackageStorage;
import tools.jackson.databind.JsonNode;

/**
 * {@link InterfaceProcessor} that fetches the active mapping package for a claimed
 * customer interface, parses (and caches) its rules, selects a matching
 * {@link InterfaceConverter} for the incoming format, converts to H. Essers XML, and
 * dispatches the result.
 */
@Component
public class MappingInterfaceProcessor implements InterfaceProcessor {

    private static final int MAX_PARSED_DEFINITIONS = 256;

    private final MappingPackageStorage mappingPackageStorage;
    private final MappingPackageParser mappingPackageParser;
    private final List<InterfaceConverter> converters;
    private final ConvertedInterfaceDispatcher convertedInterfaceDispatcher;
    private final ConcurrentHashMap<JsonIdentityKey, MappingPackageDefinition> parsedDefinitionCache =
            new ConcurrentHashMap<>();

    @Autowired
    public MappingInterfaceProcessor(
            MappingPackageStorage mappingPackageStorage,
            MappingPackageParser mappingPackageParser,
            List<InterfaceConverter> converters,
            ConvertedInterfaceDispatcher convertedInterfaceDispatcher) {
        this.mappingPackageStorage = Objects.requireNonNull(
                mappingPackageStorage, "mappingPackageStorage must not be null");
        this.mappingPackageParser = Objects.requireNonNull(
                mappingPackageParser, "mappingPackageParser must not be null");
        Objects.requireNonNull(converters, "converters must not be null");
        if (converters.isEmpty()) {
            throw new IllegalArgumentException("At least one InterfaceConverter must be registered");
        }
        this.converters = List.copyOf(converters);
        this.convertedInterfaceDispatcher = Objects.requireNonNull(
                convertedInterfaceDispatcher, "convertedInterfaceDispatcher must not be null");
    }

    public MappingInterfaceProcessor(
            MappingPackageStorage mappingPackageStorage,
            MappingPackageParser mappingPackageParser,
            InterfaceConverter converter,
            ConvertedInterfaceDispatcher convertedInterfaceDispatcher) {
        this(
                mappingPackageStorage,
                mappingPackageParser,
                List.of(Objects.requireNonNull(converter, "converter must not be null")),
                convertedInterfaceDispatcher);
    }

    @Override
    public void process(ClaimedInterface claimedInterface, byte[] sourceContent) {
        if (claimedInterface == null) {
            throw new IllegalArgumentException("claimedInterface must not be null");
        }
        if (sourceContent == null || sourceContent.length == 0) {
            String message = "Interface payload is empty for file: " + claimedInterface.filename();
            if (isXmlFilename(claimedInterface.filename())) {
                throw new InvalidXmlException(message);
            }
            throw new InvalidInterfaceInputException(message);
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
        String detectedFileType = FileTypeDetector.detectType(sourceContent);
        InterfaceConverter converter = resolveConverter(claimedInterface, detectedFileType, definition);
        byte[] convertedXml = converter.convert(sourceContent, definition);
        convertedInterfaceDispatcher.dispatch(
                new ConvertedInterface(claimedInterface, activePackage.version(), convertedXml));
    }

    private InterfaceConverter resolveConverter(
            ClaimedInterface claimedInterface,
            String detectedFileType,
            MappingPackageDefinition definition
    ) {
        for (InterfaceConverter converter : converters) {
            if (converter.supports(claimedInterface, detectedFileType, definition)) {
                return converter;
            }
        }
        String requestedFormat = definition.inputFormat() != null ? definition.inputFormat() : "auto";
        throw new UnsupportedInterfaceFormatException(
                "No converter registered for file '" + claimedInterface.filename()
                        + "' (detectedType=" + detectedFileType + ", inputFormat=" + requestedFormat + ")");
    }

    private static boolean isXmlFilename(String filename) {
        return filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".xml");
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
