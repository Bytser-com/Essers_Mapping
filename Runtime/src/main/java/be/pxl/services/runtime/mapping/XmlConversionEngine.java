package be.pxl.services.runtime.mapping;

import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;

import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import tools.jackson.databind.JsonNode;

/**
 * Converts an incoming customer XML document into the target XML structure defined by
 * an active {@link MappingPackageDefinition} (or raw {@code MPackage.json}).
 */
@Service
public class XmlConversionEngine {

    private final XmlDocumentSupport xmlDocumentSupport;
    private final TargetTreeBuilder targetTreeBuilder;
    private final ExpressionEvaluator expressionEvaluator;
    private final MappingPackageParser mappingPackageParser;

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

    public byte[] convert(byte[] sourceXml, MappingPackageDefinition mappingPackage) {
        if (mappingPackage == null) {
            throw new InvalidMappingPackageException("Mapping package definition must not be null");
        }
        Document sourceDocument = xmlDocumentSupport.parseXml(sourceXml);
        Document targetDocument = targetTreeBuilder.buildTargetDocument(
                sourceDocument,
                mappingPackage.rules(),
                expressionEvaluator);
        return xmlDocumentSupport.serializeXml(targetDocument);
    }

    public byte[] convert(byte[] sourceXml, JsonNode mappingPackageJson) {
        MappingPackageDefinition definition = mappingPackageParser.parse(mappingPackageJson);
        return convert(sourceXml, definition);
    }
}
