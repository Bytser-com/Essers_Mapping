package be.pxl.services.runtime.mapping;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.mapping.model.DataType;
import be.pxl.services.runtime.mapping.model.MappingExpression;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;

/**
 * Stateless parser that validates and normalizes {@code MPackage.json} (schema v3.0 and legacy v1.0)
 * into a {@link MappingPackageDefinition}.
 */
@Component
public class MappingPackageParser {

    private static final String DEFAULT_SCHEMA_VERSION = "3.0";
    private static final String DEFAULT_MAPPING_TYPE = "1:1";
    private static final String DROPPED_MAPPING_TYPE = "1:0";
    private static final String FIELD_SCHEMA_VERSION = "schema_version";
    private static final String FIELD_DATA_TYPE = "data_type";
    private static final String CONTEXT_DATA_TYPE = "." + FIELD_DATA_TYPE;
    private static final int MAX_EXPRESSION_DEPTH = 64;

    public MappingPackageParser() {
        // Stateless component
    }

    /**
     * Parses and validates a raw {@code MPackage.json} tree into an immutable
     * {@link MappingPackageDefinition}. Supports both schema v3.0 expression rules and legacy v1.0
     * flat {@code source_path}/{@code target_path} entries.
     */
    public MappingPackageDefinition parse(JsonNode rootNode) {
        if (rootNode == null || !rootNode.isObject()) {
            throw new InvalidMappingPackageException("Mapping package must be a JSON object");
        }
        JsonNode mappingsNode = rootNode.get("mappings");
        if (mappingsNode == null || !mappingsNode.isArray()) {
            throw new InvalidMappingPackageException("Mapping package must contain a 'mappings' array");
        }

        JsonNode schemaVersionNode = rootNode.path(FIELD_SCHEMA_VERSION);
        String schemaVersion = parseSchemaVersion(schemaVersionNode);
        String inputFormat = parseOptionalInputFormat(rootNode.path("meta").path("input_format"));
        boolean explicitSchemaVersion = !schemaVersionNode.isMissingNode()
                && !schemaVersionNode.isNull()
                && !schemaVersionNode.asString().isBlank();
        List<MappingRule> rules = new ArrayList<>();
        for (int i = 0; i < mappingsNode.size(); i++) {
            parseMappingEntry(mappingsNode.get(i), i, schemaVersion, explicitSchemaVersion, rules);
        }
        return new MappingPackageDefinition(schemaVersion, inputFormat, rules);
    }

    private String parseOptionalInputFormat(JsonNode inputFormatNode) {
        if (inputFormatNode == null || inputFormatNode.isMissingNode() || inputFormatNode.isNull()) {
            return null;
        }
        if (!inputFormatNode.isString()) {
            throw new InvalidMappingPackageException("'meta.input_format' must be a string");
        }
        String raw = inputFormatNode.asString().trim();
        return raw.isEmpty() ? null : raw.toLowerCase(Locale.ROOT);
    }

    private String parseSchemaVersion(JsonNode schemaVersionNode) {
        if (schemaVersionNode.isMissingNode() || schemaVersionNode.isNull()) {
            return DEFAULT_SCHEMA_VERSION;
        }
        if (!schemaVersionNode.isString()) {
            throw new InvalidMappingPackageException("'schema_version' must be a string");
        }
        String raw = schemaVersionNode.asString().trim();
        return raw.isEmpty() ? DEFAULT_SCHEMA_VERSION : raw;
    }

    private void parseMappingEntry(
            JsonNode entry,
            int index,
            String schemaVersion,
            boolean explicitSchemaVersion,
            List<MappingRule> rules
    ) {
        String context = "mappings[" + index + "]";
        if (entry == null || !entry.isObject()) {
            throw new InvalidMappingPackageException(context + " must be a JSON object");
        }

        // Detect v3 entries either by v3-only fields or an explicit "3.x" schema_version; entries
        // without those markers fall back to the legacy v1 flat source_path -> target_path format.
        boolean isV3Entry = entry.has("expression")
                || entry.has("mapping_type")
                || entry.has("target_paths")
                || (explicitSchemaVersion && schemaVersion.startsWith("3."));
        if (isV3Entry) {
            parseV3Entry(entry, context, rules);
        } else {
            parseLegacyV1Entry(entry, context, rules);
        }
    }

    private void parseV3Entry(JsonNode entry, String context, List<MappingRule> rules) {
        String mappingType = parseOptionalString(entry.path("mapping_type"), DEFAULT_MAPPING_TYPE, context + ".mapping_type");
        DataType explicitDataType = parseExplicitDataType(entry.path(FIELD_DATA_TYPE), context + CONTEXT_DATA_TYPE);
        DataType effectiveRuleDataType = explicitDataType != null ? explicitDataType : DataType.STRING;
        DataType defaultFormulaDataType = explicitDataType != null ? explicitDataType : DataType.FLOAT;

        // Always validate expression so corrupt 1:0 entries fail fast.
        MappingExpression expression = parseExpression(
                entry.get("expression"),
                defaultFormulaDataType,
                context + ".expression",
                0
        );

        // Dropped mappings (1:0) intentionally produce no target XML elements and therefore require
        // no target_path(s), while still having their expression validated above.
        if (DROPPED_MAPPING_TYPE.equals(mappingType)) {
            return;
        }

        List<XmlPath> targetPaths = parseTargetPaths(entry, context);
        if (targetPaths.isEmpty()) {
            throw new InvalidMappingPackageException(
                    context + " with mapping_type '" + mappingType + "' must define at least one target_path or target_paths"
            );
        }

        for (XmlPath targetPath : targetPaths) {
            rules.add(new MappingRule(mappingType, targetPath, effectiveRuleDataType, expression));
        }
    }

    private void parseLegacyV1Entry(JsonNode entry, String context, List<MappingRule> rules) {
        JsonNode targetNode = entry.path("target_path");
        if (targetNode.isMissingNode() || targetNode.isNull()) {
            return;
        }
        if (!targetNode.isString()) {
            throw new InvalidMappingPackageException(context + ".target_path must be a string");
        }
        String rawTarget = targetNode.asString();
        if (rawTarget.isBlank()) {
            return;
        }
        XmlPath targetPath = parseXmlPath(rawTarget, context + ".target_path");

        JsonNode sourceNode = entry.path("source_path");
        MappingExpression expression;
        if (sourceNode.isMissingNode() || sourceNode.isNull()) {
            expression = new MappingExpression.ConstantExpression("", DataType.STRING);
        } else if (!sourceNode.isString()) {
            throw new InvalidMappingPackageException(context + ".source_path must be a string");
        } else if (sourceNode.asString().isBlank()) {
            expression = new MappingExpression.ConstantExpression("", DataType.STRING);
        } else {
            expression = new MappingExpression.FieldExpression(
                    parseXmlPath(sourceNode.asString(), context + ".source_path")
            );
        }

        rules.add(new MappingRule(DEFAULT_MAPPING_TYPE, targetPath, DataType.STRING, expression));
    }

    private List<XmlPath> parseTargetPaths(JsonNode entry, String context) {
        JsonNode singleNode = entry.path("target_path");
        JsonNode listNode = entry.path("target_paths");

        boolean hasSingle = !singleNode.isMissingNode() && !singleNode.isNull();
        boolean hasList = !listNode.isMissingNode() && !listNode.isNull();

        if (hasSingle && hasList) {
            throw new InvalidMappingPackageException(context + " must not specify both 'target_path' and 'target_paths'");
        }
        if (!hasSingle && !hasList) {
            return List.of();
        }
        if (hasList) {
            return parseTargetPathArray(listNode, context + ".target_paths");
        }
        if (!singleNode.isString() || singleNode.asString().isBlank()) {
            throw new InvalidMappingPackageException(context + ".target_path must be a non-blank string");
        }
        return List.of(parseXmlPath(singleNode.asString(), context + ".target_path"));
    }

    private List<XmlPath> parseTargetPathArray(JsonNode arrayNode, String context) {
        if (!arrayNode.isArray()) {
            throw new InvalidMappingPackageException(context + " must be an array");
        }
        if (arrayNode.isEmpty()) {
            return List.of();
        }
        List<XmlPath> result = new ArrayList<>(arrayNode.size());
        for (int i = 0; i < arrayNode.size(); i++) {
            JsonNode item = arrayNode.get(i);
            String itemContext = context + "[" + i + "]";
            if (item == null || !item.isString() || item.asString().isBlank()) {
                throw new InvalidMappingPackageException(itemContext + " must be a non-blank string");
            }
            result.add(parseXmlPath(item.asString(), itemContext));
        }
        return result;
    }

    private MappingExpression parseExpression(
            JsonNode exprNode,
            DataType defaultFormulaDataType,
            String context,
            int depth
    ) {
        // Guard against maliciously deep recursive JSON expressions (concat/fallback/formula).
        if (depth > MAX_EXPRESSION_DEPTH) {
            throw new InvalidMappingPackageException(context + " exceeds maximum expression nesting depth of " + MAX_EXPRESSION_DEPTH);
        }
        if (exprNode == null || !exprNode.isObject()) {
            throw new InvalidMappingPackageException(context + " must be a JSON object");
        }
        JsonNode typeNode = exprNode.path("type");
        if (!typeNode.isString() || typeNode.asString().isBlank()) {
            throw new InvalidMappingPackageException(context + ".type must be a non-blank string");
        }

        String type = typeNode.asString().trim().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "field" -> parseFieldExpression(exprNode, context);
            case "constant" -> parseConstantExpression(exprNode, context);
            case "concat" -> parseConcatExpression(exprNode, context, depth);
            case "fallback" -> parseFallbackExpression(exprNode, defaultFormulaDataType, context, depth);
            case "formula" -> parseFormulaExpression(exprNode, defaultFormulaDataType, context, depth);
            default -> throw new InvalidMappingPackageException(context + " has unsupported expression type: " + typeNode.asString());
        };
    }

    private MappingExpression.FieldExpression parseFieldExpression(JsonNode exprNode, String context) {
        JsonNode pathNode = exprNode.path("path");
        if (!pathNode.isString() || pathNode.asString().isBlank()) {
            throw new InvalidMappingPackageException(context + ".path must be a non-blank string");
        }
        return new MappingExpression.FieldExpression(parseXmlPath(pathNode.asString(), context + ".path"));
    }

    private MappingExpression.ConstantExpression parseConstantExpression(JsonNode exprNode, String context) {
        String value = readScalarAsString(exprNode.path("value"), context + ".value");
        DataType explicitType = parseExplicitDataType(exprNode.path(FIELD_DATA_TYPE), context + CONTEXT_DATA_TYPE);
        DataType dataType = explicitType != null ? explicitType : DataType.STRING;
        return new MappingExpression.ConstantExpression(value, dataType);
    }

    private MappingExpression.ConcatExpression parseConcatExpression(JsonNode exprNode, String context, int depth) {
        JsonNode partsNode = exprNode.get("parts");
        if (partsNode == null || !partsNode.isArray() || partsNode.isEmpty()) {
            throw new InvalidMappingPackageException(context + ".parts must be a non-empty array");
        }

        List<MappingExpression.ConcatPart> parts = new ArrayList<>(partsNode.size());
        for (int i = 0; i < partsNode.size(); i++) {
            JsonNode partNode = partsNode.get(i);
            String partContext = context + ".parts[" + i + "]";
            if (partNode == null || !partNode.isObject()) {
                throw new InvalidMappingPackageException(partContext + " must be a JSON object");
            }
            int position = requireInt(partNode.path("position"), partContext + ".position");
            String separator = parseOptionalSeparator(partNode.path("separator"), partContext + ".separator");
            MappingExpression source = parseExpression(partNode.get("source"), DataType.FLOAT, partContext + ".source", depth + 1);
            parts.add(new MappingExpression.ConcatPart(position, separator, source));
        }
        return new MappingExpression.ConcatExpression(parts);
    }

    private MappingExpression.FallbackExpression parseFallbackExpression(
            JsonNode exprNode,
            DataType defaultFormulaDataType,
            String context,
            int depth
    ) {
        JsonNode candidatesNode = exprNode.get("candidates");
        if (candidatesNode == null || !candidatesNode.isArray() || candidatesNode.isEmpty()) {
            throw new InvalidMappingPackageException(context + ".candidates must be a non-empty array");
        }

        List<MappingExpression.FallbackCandidate> candidates = new ArrayList<>(candidatesNode.size());
        for (int i = 0; i < candidatesNode.size(); i++) {
            JsonNode candidateNode = candidatesNode.get(i);
            String candidateContext = context + ".candidates[" + i + "]";
            if (candidateNode == null || !candidateNode.isObject()) {
                throw new InvalidMappingPackageException(candidateContext + " must be a JSON object");
            }
            int priority = requireInt(candidateNode.path("priority"), candidateContext + ".priority");
            MappingExpression source = parseExpression(
                    candidateNode.get("source"), defaultFormulaDataType, candidateContext + ".source", depth + 1);
            candidates.add(new MappingExpression.FallbackCandidate(priority, source));
        }
        return new MappingExpression.FallbackExpression(candidates);
    }

    private MappingExpression.FormulaExpression parseFormulaExpression(
            JsonNode exprNode,
            DataType defaultFormulaDataType,
            String context,
            int depth
    ) {
        JsonNode formulaNode = exprNode.path("formula");
        if (!formulaNode.isString() || formulaNode.asString().isBlank()) {
            throw new InvalidMappingPackageException(context + ".formula must be a non-blank string");
        }

        DataType explicitType = parseExplicitDataType(exprNode.path(FIELD_DATA_TYPE), context + CONTEXT_DATA_TYPE);
        DataType dataType = explicitType != null ? explicitType : defaultFormulaDataType;

        Map<String, MappingExpression> variables = parseFormulaVariables(exprNode.path("variables"), context + ".variables", depth);
        return new MappingExpression.FormulaExpression(formulaNode.asString(), dataType, variables);
    }

    private Map<String, MappingExpression> parseFormulaVariables(JsonNode varsNode, String context, int depth) {
        Map<String, MappingExpression> variables = new LinkedHashMap<>();
        if (varsNode.isMissingNode() || varsNode.isNull()) {
            return variables;
        }
        if (!varsNode.isObject()) {
            throw new InvalidMappingPackageException(context + " must be a JSON object");
        }
        for (Map.Entry<String, JsonNode> entry : varsNode.properties()) {
            String varName = entry.getKey();
            if (varName == null || varName.isBlank()) {
                throw new InvalidMappingPackageException(context + " contains a blank variable name");
            }
            MappingExpression varExpr = parseExpression(entry.getValue(), DataType.FLOAT, context + "." + varName, depth + 1);
            variables.put(varName, varExpr);
        }
        return variables;
    }

    private String readScalarAsString(JsonNode valueNode, String context) {
        if (valueNode.isMissingNode() || valueNode.isNull()) {
            return "";
        }
        if (valueNode.isString() || valueNode.isNumber() || valueNode.isBoolean()) {
            return valueNode.asString();
        }
        throw new InvalidMappingPackageException(context + " must be a string, number, boolean, or null");
    }

    private DataType parseExplicitDataType(JsonNode dataTypeNode, String context) {
        if (dataTypeNode.isMissingNode() || dataTypeNode.isNull()) {
            return null;
        }
        if (!dataTypeNode.isString()) {
            throw new InvalidMappingPackageException(context + " must be a string");
        }
        String raw = dataTypeNode.asString();
        if (raw.isBlank()) {
            return null;
        }
        try {
            return DataType.fromCode(raw);
        } catch (IllegalArgumentException ex) {
            throw new InvalidMappingPackageException(context + " has invalid value: " + ex.getMessage(), ex);
        }
    }

    private String parseOptionalString(JsonNode node, String defaultValue, String context) {
        if (node.isMissingNode() || node.isNull()) {
            return defaultValue;
        }
        if (!node.isString()) {
            throw new InvalidMappingPackageException(context + " must be a string");
        }
        String trimmed = node.asString().trim();
        return trimmed.isEmpty() ? defaultValue : trimmed;
    }

    private String parseOptionalSeparator(JsonNode node, String context) {
        if (node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (!node.isString()) {
            throw new InvalidMappingPackageException(context + " must be a string");
        }
        return node.asString();
    }

    private int requireInt(JsonNode node, String context) {
        if (node == null || !node.isInt()) {
            throw new InvalidMappingPackageException(context + " must be an integer");
        }
        return node.intValue();
    }

    private XmlPath parseXmlPath(String rawPath, String context) {
        try {
            return XmlPath.parse(rawPath);
        } catch (IllegalArgumentException ex) {
            throw new InvalidMappingPackageException(context + " is invalid: " + ex.getMessage(), ex);
        }
    }
}
