package be.pxl.services.runtime.mapping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.mapping.model.DataType;
import be.pxl.services.runtime.mapping.model.MappingExpression;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MappingPackageParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final MappingPackageParser parser = new MappingPackageParser();

    @Test
    @DisplayName("Parses full docs/conversion-v3.json: skips 1:0, expands 1:N and COMPOSITE target_paths")
    void parsesConversionV3ReferenceDocument() throws IOException {
        JsonNode root = objectMapper.readTree(loadConversionV3Json());

        MappingPackageDefinition definition = parser.parse(root);

        assertEquals("3.0", definition.schemaVersion());
        // 12 entries - 2 (1:0) + 2 extra (1:N has 3 targets) + 1 extra (COMPOSITE concat has 2 targets) = 13 rules
        assertEquals(13, definition.rules().size());

        // Rule 0: 1:1 field
        MappingRule cityRule = definition.rules().get(0);
        assertEquals("1:1", cityRule.mappingType());
        assertEquals(XmlPath.parse("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/CITY"), cityRule.targetPath());
        assertEquals(DataType.STRING, cityRule.dataType());
        MappingExpression.FieldExpression cityExpr = assertInstanceOf(MappingExpression.FieldExpression.class, cityRule.expression());
        assertEquals(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1"), cityExpr.path());

        // Rules 1..3: 0:1 constants (string, int, float)
        assertConstantRule(definition.rules().get(1), "BE", DataType.STRING);
        assertConstantRule(definition.rules().get(2), "10", DataType.INTEGER);
        assertConstantRule(definition.rules().get(3), "7.5", DataType.FLOAT);

        // Rules 4..6: 1:N expanded into 3 rules sharing VBELN field expression
        assertOneToManyRules(definition.rules().subList(4, 7), List.of(
                "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVHDUNITM/DELIV_NUMB",
                "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVITEMRPO/DELIV_NUMB",
                "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVHDR/DELIV_NUMB"
        ));

        // Rules 7..12: CONCAT, COND, FORM, and COMPOSITE rules
        assertComplexV3Rules(definition.rules());
    }

    private static void assertConstantRule(MappingRule rule, String expectedValue, DataType expectedType) {
        MappingExpression.ConstantExpression expr =
                assertInstanceOf(MappingExpression.ConstantExpression.class, rule.expression());
        assertEquals(expectedValue, expr.value());
        assertEquals(expectedType, expr.dataType());
    }

    private static void assertOneToManyRules(List<MappingRule> rules, List<String> expectedTargets) {
        for (int i = 0; i < expectedTargets.size(); i++) {
            MappingRule rule = rules.get(i);
            assertEquals("1:N", rule.mappingType());
            assertEquals(expectedTargets.get(i), rule.targetPath().normalized());
            assertInstanceOf(MappingExpression.FieldExpression.class, rule.expression());
        }
    }

    private static void assertComplexV3Rules(List<MappingRule> rules) {
        MappingExpression.ConcatExpression streetConcat = assertInstanceOf(
                MappingExpression.ConcatExpression.class, rules.get(7).expression());
        assertEquals(4, streetConcat.parts().size());
        assertEquals(" ", streetConcat.parts().get(0).separator());
        assertEquals(",", streetConcat.parts().get(1).separator());

        MappingExpression.FallbackExpression telFallback = assertInstanceOf(
                MappingExpression.FallbackExpression.class, rules.get(8).expression());
        assertEquals(3, telFallback.candidates().size());

        MappingExpression.FormulaExpression qtyFormula = assertInstanceOf(
                MappingExpression.FormulaExpression.class, rules.get(9).expression());
        assertEquals("DozenAanwezig - DozenWeg + DozenBinnen", qtyFormula.formula());
        assertEquals(DataType.INTEGER, qtyFormula.dataType());
        assertEquals(3, qtyFormula.variables().size());

        assertEquals("COMPOSITE", rules.get(10).mappingType());
        assertEquals("COMPOSITE", rules.get(11).mappingType());
        assertInstanceOf(MappingExpression.ConcatExpression.class, rules.get(10).expression());

        MappingExpression.FormulaExpression weightFormula = assertInstanceOf(
                MappingExpression.FormulaExpression.class, rules.get(12).expression());
        assertEquals(DataType.FLOAT, weightFormula.dataType());
        assertInstanceOf(MappingExpression.FallbackExpression.class, weightFormula.variables().get("Weight"));
    }

    @Test
    @DisplayName("Parses legacy schema v1.0 with field, empty constant, and skipped blank target")
    void parsesLegacyV1Schema() {
        JsonNode root = readJson("""
                {
                  "schema_version": "1.0",
                  "mappings": [
                    { "source_path": "/SRC/A", "target_path": "/TGT/A" },
                    { "target_path": "/TGT/B" },
                    { "source_path": "  ", "target_path": "/TGT/C" },
                    { "source_path": "/SRC/D", "target_path": null },
                    { "source_path": "/SRC/E", "target_path": "   " }
                  ]
                }
                """);

        MappingPackageDefinition definition = parser.parse(root);

        assertEquals("1.0", definition.schemaVersion());
        assertEquals(3, definition.rules().size());
        assertEquals(new MappingExpression.FieldExpression(XmlPath.parse("/SRC/A")), definition.rules().get(0).expression());
        assertEquals(new MappingExpression.ConstantExpression("", DataType.STRING), definition.rules().get(1).expression());
        assertEquals(new MappingExpression.ConstantExpression("", DataType.STRING), definition.rules().get(2).expression());
    }

    @Test
    @DisplayName("Defaults schema_version to 3.0 and mapping_type to 1:1 when omitted")
    void appliesSchemaVersionAndMappingTypeDefaults() {
        JsonNode root = readJson("""
                {
                  "mappings": [
                    {
                      "target_path": "/TGT/VAL",
                      "expression": { "type": "constant", "value": true }
                    },
                    {
                      "target_path": "/TGT/EMPTY",
                      "expression": { "type": "constant", "value": null }
                    }
                  ]
                }
                """);

        MappingPackageDefinition definition = parser.parse(root);

        assertEquals("3.0", definition.schemaVersion());
        assertEquals(2, definition.rules().size());
        assertEquals("1:1", definition.rules().get(0).mappingType());
        assertEquals("true", assertInstanceOf(MappingExpression.ConstantExpression.class, definition.rules().get(0).expression()).value());
        assertEquals("", assertInstanceOf(MappingExpression.ConstantExpression.class, definition.rules().get(1).expression()).value());
    }

    @Test
    @DisplayName("Sorts concat parts by position and fallback candidates by priority")
    void sortsPartsAndCandidates() {
        JsonNode root = readJson("""
                {
                  "mappings": [
                    {
                      "target_path": "/TGT/CONCAT",
                      "expression": {
                        "type": "concat",
                        "parts": [
                          { "position": 2, "source": { "type": "constant", "value": "B" } },
                          { "position": 1, "separator": "-", "source": { "type": "constant", "value": "A" } }
                        ]
                      }
                    },
                    {
                      "target_path": "/TGT/FALLBACK",
                      "expression": {
                        "type": "fallback",
                        "candidates": [
                          { "priority": 2, "source": { "type": "constant", "value": "SECOND" } },
                          { "priority": 1, "source": { "type": "constant", "value": "FIRST" } }
                        ]
                      }
                    }
                  ]
                }
                """);

        MappingPackageDefinition definition = parser.parse(root);

        MappingExpression.ConcatExpression concat = assertInstanceOf(
                MappingExpression.ConcatExpression.class, definition.rules().get(0).expression());
        assertEquals(1, concat.parts().get(0).position());
        assertEquals("-", concat.parts().get(0).separator());
        assertEquals("", concat.parts().get(1).separator());

        MappingExpression.FallbackExpression fallback = assertInstanceOf(
                MappingExpression.FallbackExpression.class, definition.rules().get(1).expression());
        assertEquals(1, fallback.candidates().get(0).priority());
    }

    @Test
    @DisplayName("Formula data_type inherits from rule or defaults to FLOAT when omitted")
    void resolvesFormulaDefaultDataType() {
        JsonNode root = readJson("""
                {
                  "mappings": [
                    {
                      "mapping_type": "FORM",
                      "target_path": "/TGT/INT_CALC",
                      "data_type": "I",
                      "expression": { "type": "formula", "formula": "1 + 2" }
                    },
                    {
                      "mapping_type": "FORM",
                      "target_path": "/TGT/FLOAT_CALC",
                      "expression": { "type": "formula", "formula": "1.5 + 2.5" }
                    }
                  ]
                }
                """);

        MappingPackageDefinition definition = parser.parse(root);

        MappingExpression.FormulaExpression intFormula = assertInstanceOf(
                MappingExpression.FormulaExpression.class, definition.rules().get(0).expression());
        assertEquals(DataType.INTEGER, intFormula.dataType());
        assertTrue(intFormula.variables().isEmpty());

        MappingExpression.FormulaExpression floatFormula = assertInstanceOf(
                MappingExpression.FormulaExpression.class, definition.rules().get(1).expression());
        assertEquals(DataType.FLOAT, floatFormula.dataType());
    }

    @Test
    @DisplayName("Skips 1:0 entries while validating expressions, and rejects non-1:0 v3 entries without targets or expression")
    void skipsOneToZeroAndRejectsInvalidV3Entries() {
        JsonNode validOneToZero = readJson("""
                {
                  "schema_version": "3.0",
                  "mappings": [
                    {
                      "mapping_type": "1:0",
                      "target_path": "/TGT/IGNORED",
                      "expression": { "type": "field", "path": "/SRC/B" }
                    }
                  ]
                }
                """);
        assertTrue(parser.parse(validOneToZero).rules().isEmpty());

        JsonNode missingTargetOnOneToOne = readJson("""
                {
                  "schema_version": "3.0",
                  "mappings": [
                    {
                      "mapping_type": "1:1",
                      "target_path": null,
                      "target_paths": [],
                      "expression": { "type": "field", "path": "/SRC/A" }
                    }
                  ]
                }
                """);
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(missingTargetOnOneToOne));

        JsonNode v3MissingExpression = readJson("""
                {
                  "schema_version": "3.0",
                  "mappings": [
                    {
                      "mapping_type": "1:1",
                      "target_path": "/TGT/A"
                    }
                  ]
                }
                """);
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(v3MissingExpression));

        JsonNode corruptOneToZero = readJson("""
                {
                  "mappings": [
                    {
                      "mapping_type": "1:0",
                      "target_path": null,
                      "expression": { "type": "unknown_type" }
                    }
                  ]
                }
                """);
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(corruptOneToZero));

        JsonNode condWithIntFormula = readJson("""
                {
                  "schema_version": "3.0",
                  "mappings": [
                    {
                      "mapping_type": "COND",
                      "target_path": "/TGT/QTY",
                      "data_type": "I",
                      "expression": {
                        "type": "fallback",
                        "candidates": [
                          { "priority": 1, "source": { "type": "formula", "formula": "1 + 2" } }
                        ]
                      }
                    }
                  ]
                }
                """);
        MappingPackageDefinition condDef = parser.parse(condWithIntFormula);
        MappingExpression.FallbackExpression fb = assertInstanceOf(
                MappingExpression.FallbackExpression.class, condDef.rules().getFirst().expression());
        MappingExpression.FormulaExpression nestedFormula = assertInstanceOf(
                MappingExpression.FormulaExpression.class, fb.candidates().getFirst().source());
        assertEquals(DataType.INTEGER, nestedFormula.dataType());
    }

    @Test
    @DisplayName("Rejects malformed root structure, target conflicts, invalid paths, and bad data types")
    void rejectsMalformedPackageAndRuleFields() {
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(null));
        assertInvalidPackageJson("[]");
        assertInvalidPackageJson("{}");
        assertInvalidPackageJson("""
                { "mappings": "not-an-array" }
                """);
        assertInvalidPackageJson("""
                { "schema_version": 3, "mappings": [] }
                """);
        assertInvalidPackageJson("""
                { "mappings": [ "not-an-object" ] }
                """);
        assertInvalidPackageJson("""
                {
                  "mappings": [
                    {
                      "target_path": "/TGT/A",
                      "target_paths": ["/TGT/B"],
                      "expression": { "type": "constant", "value": "x" }
                    }
                  ]
                }
                """);
        assertInvalidPackageJson("""
                {
                  "mappings": [
                    {
                      "target_path": "/TGT//BAD",
                      "expression": { "type": "constant", "value": "x" }
                    }
                  ]
                }
                """);
        assertInvalidPackageJson("""
                {
                  "mappings": [
                    {
                      "target_path": "/TGT/A",
                      "data_type": "BOOLEAN",
                      "expression": { "type": "constant", "value": "x" }
                    }
                  ]
                }
                """);
        assertInvalidPackageJson("""
                {
                  "mappings": [
                    { "target_path": 123 }
                  ]
                }
                """);
        assertInvalidPackageJson("""
                {
                  "mappings": [
                    { "target_path": "/TGT/A", "source_path": 456 }
                  ]
                }
                """);
    }

    private void assertInvalidPackageJson(String json) {
        JsonNode root = readJson(json);
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(root));
    }

    @Test
    @DisplayName("Rejects invalid expression structures for all expression types")
    void rejectsInvalidExpressions() {
        List<String> invalidExpressions = List.of(
                "null",
                "{}",
                """
                { "type": "unknown" }""",
                """
                { "type": "field", "path": "" }""",
                """
                { "type": "constant", "value": { "nested": true } }""",
                """
                { "type": "concat", "parts": [] }""",
                """
                { "type": "concat", "parts": [ { "position": "one", "source": { "type": "constant", "value": "a" } } ] }""",
                """
                { "type": "concat", "parts": [ { "position": 1, "separator": 5, "source": { "type": "constant", "value": "a" } } ] }""",
                """
                { "type": "fallback", "candidates": [] }""",
                """
                { "type": "fallback", "candidates": [ { "priority": "high", "source": { "type": "constant", "value": "a" } } ] }""",
                """
                { "type": "formula", "formula": "  " }""",
                """
                { "type": "formula", "formula": "a + 1", "variables": "not-an-object" }""",
                """
                { "type": "formula", "formula": "a + 1", "variables": { " ": { "type": "constant", "value": 1 } } }"""
        );

        for (String exprJson : invalidExpressions) {
            JsonNode root = readJson("""
                    {
                      "mappings": [
                        {
                          "target_path": "/TGT/A",
                          "expression": %s
                        }
                      ]
                    }
                    """.formatted(exprJson));
            assertThrows(InvalidMappingPackageException.class, () -> parser.parse(root),
                    "Expected failure for expression: " + exprJson);
        }
    }

    @Test
    @DisplayName("Rejects excessively nested expressions beyond depth limit")
    void rejectsExcessivelyNestedExpressions() {
        StringBuilder expr = new StringBuilder();
        int depth = 70;
        for (int i = 0; i < depth; i++) {
            expr.append("{\"type\":\"fallback\",\"candidates\":[{\"priority\":1,\"source\":");
        }
        expr.append("{\"type\":\"constant\",\"value\":\"x\"}");
        for (int i = 0; i < depth; i++) {
            expr.append("}]}");
        }

        JsonNode root = readJson("{\"mappings\":[{\"target_path\":\"/TGT/A\",\"expression\":" + expr + "}]}");
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(root));
    }

    @Test
    @DisplayName("Parses optional meta.input_format in lowercase and rejects non-string values")
    void parsesOptionalInputFormatMetadata() {
        MappingPackageDefinition withFormat = parser.parse(readJson("""
                {
                  "schema_version": "3.0",
                  "meta": { "input_format": " EDI " },
                  "mappings": []
                }
                """));
        assertEquals("edi", withFormat.inputFormat());

        MappingPackageDefinition withoutFormat = parser.parse(readJson("""
                {
                  "schema_version": "3.0",
                  "mappings": []
                }
                """));
        assertNull(withoutFormat.inputFormat());

        JsonNode invalidFormat = readJson("""
                {
                  "schema_version": "3.0",
                  "meta": { "input_format": 123 },
                  "mappings": []
                }
                """);
        assertThrows(InvalidMappingPackageException.class, () -> parser.parse(invalidFormat));
    }

    private JsonNode readJson(String json) {
        return objectMapper.readTree(json);
    }

    private static String loadConversionV3Json() throws IOException {
        try (var stream = MappingPackageParserTest.class.getResourceAsStream("/conversion-v3.json")) {
            if (stream != null) {
                return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        Path fromRuntimeDir = Path.of("../docs/conversion-v3.json");
        if (Files.exists(fromRuntimeDir)) {
            return Files.readString(fromRuntimeDir);
        }
        return Files.readString(Path.of("docs/conversion-v3.json"));
    }
}
