package be.pxl.services.runtime.mapping;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;

import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.mapping.TargetTreeBuilder.TargetNodeTemplate;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import tools.jackson.databind.JsonNode;

/**
 * Converts an incoming customer XML document into the target XML structure defined by
 * an active {@link MappingPackageDefinition} (or raw {@code MPackage.json}), caching
 * compiled {@link TargetNodeTemplate} trees per parsed package definition.
 */
@Service
public class XmlConversionEngine implements InterfaceConverter {

    public static final String FORMAT_XML = "xml";
    private static final String XML_EXTENSION = ".xml";
    private static final int MAX_COMPILED_TEMPLATES = 256;

    private final XmlDocumentSupport xmlDocumentSupport;
    private final TargetTreeBuilder targetTreeBuilder;
    private final ExpressionEvaluator expressionEvaluator;
    private final MappingPackageParser mappingPackageParser;
    private final ConcurrentHashMap<IdentityKey<MappingPackageDefinition>, TargetNodeTemplate> templateCache =
            new ConcurrentHashMap<>();

    public XmlConversionEngine() {
        this(new XmlDocumentSupport(), new ExpressionEvaluator(), new MappingPackageParser());
    }

    @Autowired
    public XmlConversionEngine(
            XmlDocumentSupport xmlDocumentSupport,
            ExpressionEvaluator expressionEvaluator,
            MappingPackageParser mappingPackageParser) {
        this.xmlDocumentSupport = Objects.requireNonNull(xmlDocumentSupport, "xmlDocumentSupport must not be null");
        this.targetTreeBuilder = new TargetTreeBuilder(this.xmlDocumentSupport);
        this.expressionEvaluator = Objects.requireNonNull(expressionEvaluator, "expressionEvaluator must not be null");
        this.mappingPackageParser = Objects.requireNonNull(mappingPackageParser, "mappingPackageParser must not be null");
    }

    @Override
    public String format() {
        return FORMAT_XML;
    }

    @Override
    public boolean supports(
            ClaimedInterface claimedInterface,
            String detectedFileType,
            MappingPackageDefinition mappingPackage
    ) {
        if (mappingPackage != null && mappingPackage.inputFormat() != null) {
            return FORMAT_XML.equalsIgnoreCase(mappingPackage.inputFormat());
        }
        if (FORMAT_XML.equalsIgnoreCase(detectedFileType)) {
            return true;
        }
        return FileTypeDetector.TYPE_UNKNOWN.equalsIgnoreCase(detectedFileType)
                && claimedInterface != null
                && claimedInterface.filename() != null
                && claimedInterface.filename().toLowerCase(Locale.ROOT).endsWith(XML_EXTENSION);
    }

    @Override
    public byte[] convert(byte[] sourceXml, MappingPackageDefinition mappingPackage) {
        if (mappingPackage == null) {
            throw new InvalidMappingPackageException("Mapping package definition must not be null");
        }
        TargetNodeTemplate rootTemplate = resolveTemplate(mappingPackage);
        Document sourceDocument = xmlDocumentSupport.parseXml(sourceXml);
        Document targetDocument = targetTreeBuilder.buildTargetDocument(
                sourceDocument,
                rootTemplate,
                expressionEvaluator);
        return xmlDocumentSupport.serializeXml(targetDocument);
    }

    public byte[] convert(byte[] sourceXml, JsonNode mappingPackageJson) {
        MappingPackageDefinition definition = mappingPackageParser.parse(mappingPackageJson);
        return convert(sourceXml, definition);
    }

    private TargetNodeTemplate resolveTemplate(MappingPackageDefinition mappingPackage) {
        IdentityKey<MappingPackageDefinition> key = new IdentityKey<>(mappingPackage);
        TargetNodeTemplate cached = templateCache.get(key);
        if (cached != null) {
            return cached;
        }
        TargetNodeTemplate compiled = targetTreeBuilder.buildTemplate(mappingPackage.rules());
        if (templateCache.size() >= MAX_COMPILED_TEMPLATES) {
            templateCache.clear();
        }
        templateCache.put(key, compiled);
        return compiled;
    }

    private static final class IdentityKey<T> {
        private final T ref;

        private IdentityKey(T ref) {
            this.ref = ref;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IdentityKey<?> that && this.ref == that.ref;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(ref);
        }
    }
}
