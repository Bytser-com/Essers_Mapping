package be.pxl.services.runtime.mapping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import be.pxl.services.runtime.exception.XmlConversionException;
import be.pxl.services.runtime.mapping.model.DataType;
import be.pxl.services.runtime.mapping.model.MappingExpression;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExpressionEvaluatorTest {

    private final ExpressionEvaluator evaluator = new ExpressionEvaluator();

    @Test
    @DisplayName("FieldExpression returns all repeating values and empty list when missing")
    void evaluatesFieldExpression() {
        XmlPath cityPath = XmlPath.parse("/DELVRY03/IDOC/CITY1");
        XmlPath tagPath = XmlPath.parse("/DELVRY03/IDOC/TAG");
        XmlPath missingPath = XmlPath.parse("/DELVRY03/IDOC/MISSING");

        SourceXmlContext ctx = contextOf(Map.of(
                cityPath, List.of("Hasselt"),
                tagPath, List.of("URGENT", "FRAGILE")
        ));

        assertEquals(List.of("Hasselt"), evaluator.evaluateValues(new MappingExpression.FieldExpression(cityPath), DataType.STRING, ctx));
        assertEquals(List.of("URGENT", "FRAGILE"), evaluator.evaluateValues(new MappingExpression.FieldExpression(tagPath), DataType.STRING, ctx));
        assertEquals(Optional.of("URGENT"), evaluator.evaluateSingle(new MappingExpression.FieldExpression(tagPath), DataType.STRING, ctx));
        assertEquals(List.of(), evaluator.evaluateValues(new MappingExpression.FieldExpression(missingPath), DataType.STRING, ctx));
        assertEquals(Optional.empty(), evaluator.evaluateSingle(new MappingExpression.FieldExpression(missingPath), DataType.STRING, ctx));

        SourceXmlContext nullReturningContext = path -> null;
        assertEquals(List.of(), evaluator.evaluateValues(new MappingExpression.FieldExpression(cityPath), DataType.STRING, nullReturningContext));
    }

    @Test
    @DisplayName("ConstantExpression returns single value and converts null to empty string")
    void evaluatesConstantExpression() {
        SourceXmlContext emptyCtx = path -> List.of();

        assertEquals(List.of("BE"), evaluator.evaluateValues(new MappingExpression.ConstantExpression("BE", DataType.STRING), DataType.STRING, emptyCtx));
        assertEquals(List.of("10"), evaluator.evaluateValues(new MappingExpression.ConstantExpression("10", DataType.INTEGER), DataType.INTEGER, emptyCtx));
        assertEquals(List.of(""), evaluator.evaluateValues(new MappingExpression.ConstantExpression(null, DataType.STRING), DataType.STRING, emptyCtx));
    }

    @Test
    @DisplayName("ConcatExpression joins non-blank parts and omits separators for missing or trailing parts")
    void evaluatesConcatExpressionOmittingMissingAndTrailingSeparators() {
        XmlPath streetPath = XmlPath.parse("/SRC/STREET1");
        XmlPath housePath = XmlPath.parse("/SRC/HOUSE_SUPL");
        XmlPath cityPath = XmlPath.parse("/SRC/CITY1");
        XmlPath postalPath = XmlPath.parse("/SRC/POSTL_COD1");

        // Deliberately unsorted positions to verify ordering
        MappingExpression.ConcatExpression streetConcat = new MappingExpression.ConcatExpression(List.of(
                new MappingExpression.ConcatPart(4, "", new MappingExpression.FieldExpression(postalPath)),
                new MappingExpression.ConcatPart(2, ",", new MappingExpression.FieldExpression(housePath)),
                new MappingExpression.ConcatPart(1, " ", new MappingExpression.FieldExpression(streetPath)),
                new MappingExpression.ConcatPart(3, " ", new MappingExpression.FieldExpression(cityPath))
        ));

        // All 4 parts present
        SourceXmlContext allPresent = contextOf(Map.of(
                streetPath, List.of("Main St"),
                housePath, List.of("12A"),
                cityPath, List.of("Hasselt"),
                postalPath, List.of("3500")
        ));
        assertEquals(List.of("Main St 12A,Hasselt 3500"), evaluator.evaluateValues(streetConcat, DataType.STRING, allPresent));

        // Middle part missing -> comma omitted
        SourceXmlContext missingMiddle = contextOf(Map.of(
                streetPath, List.of("Main St"),
                housePath, List.of("   "),
                cityPath, List.of("Hasselt"),
                postalPath, List.of("3500")
        ));
        assertEquals(List.of("Main St Hasselt 3500"), evaluator.evaluateValues(streetConcat, DataType.STRING, missingMiddle));

        // Last part missing -> trailing separator after CITY1 omitted
        SourceXmlContext missingTrailing = contextOf(Map.of(
                streetPath, List.of("Main St"),
                housePath, List.of("12A"),
                cityPath, List.of("Hasselt")
        ));
        assertEquals(List.of("Main St 12A,Hasselt"), evaluator.evaluateValues(streetConcat, DataType.STRING, missingTrailing));

        // Only first part present -> trailing separator omitted
        SourceXmlContext onlyFirst = contextOf(Map.of(streetPath, List.of("Main St")));
        assertEquals(List.of("Main St"), evaluator.evaluateValues(streetConcat, DataType.STRING, onlyFirst));

        // All parts missing/blank -> empty list
        SourceXmlContext allBlank = contextOf(Map.of(streetPath, List.of("  ")));
        assertEquals(List.of(), evaluator.evaluateValues(streetConcat, DataType.STRING, allBlank));
    }

    @Test
    @DisplayName("FallbackExpression returns first non-blank candidate in priority order")
    void evaluatesFallbackExpression() {
        XmlPath tel1 = XmlPath.parse("/SRC/TELF1");
        XmlPath tel2 = XmlPath.parse("/SRC/TELF2");
        XmlPath email = XmlPath.parse("/SRC/E_MAIL");

        MappingExpression.FallbackExpression fallback = new MappingExpression.FallbackExpression(List.of(
                new MappingExpression.FallbackCandidate(3, new MappingExpression.FieldExpression(email)),
                new MappingExpression.FallbackCandidate(1, new MappingExpression.FieldExpression(tel1)),
                new MappingExpression.FallbackCandidate(2, new MappingExpression.FieldExpression(tel2))
        ));

        assertEquals(List.of("+32111"), evaluator.evaluateValues(fallback, DataType.STRING,
                contextOf(Map.of(tel1, List.of("+32111"), tel2, List.of("+32222")))));
        assertEquals(List.of("+32222"), evaluator.evaluateValues(fallback, DataType.STRING,
                contextOf(Map.of(tel1, List.of("  "), tel2, List.of("+32222"), email, List.of("a@b.be")))));
        assertEquals(List.of("a@b.be"), evaluator.evaluateValues(fallback, DataType.STRING,
                contextOf(Map.of(email, List.of("a@b.be")))));
        assertEquals(List.of(), evaluator.evaluateValues(fallback, DataType.STRING, contextOf(Map.of())));
    }

    @Test
    @DisplayName("FormulaExpression treats missing/blank variables as 0 and formats per DataType")
    void evaluatesFormulaExpressionWithMissingVariablesAsZero() {
        XmlPath aanwezig = XmlPath.parse("/SRC/DOZEN_AANWEZIG");
        XmlPath weg = XmlPath.parse("/SRC/DOZEN_WEG");
        XmlPath binnen = XmlPath.parse("/SRC/DOZEN_BINNEN");

        MappingExpression.FormulaExpression intFormula = new MappingExpression.FormulaExpression(
                "DozenAanwezig - DozenWeg + DozenBinnen",
                DataType.INTEGER,
                Map.of(
                        "DozenAanwezig", new MappingExpression.FieldExpression(aanwezig),
                        "DozenWeg", new MappingExpression.FieldExpression(weg),
                        "DozenBinnen", new MappingExpression.FieldExpression(binnen)
                )
        );

        // Missing DozenWeg and blank DozenBinnen both bind to 0; whitespace trimmed on DozenAanwezig
        SourceXmlContext partialCtx = contextOf(Map.of(
                aanwezig, List.of(" 42.6 "),
                binnen, List.of("   ")
        ));
        assertEquals(List.of("43"), evaluator.evaluateValues(intFormula, DataType.INTEGER, partialCtx));

        // All missing -> 0
        assertEquals(List.of("0"), evaluator.evaluateValues(intFormula, DataType.INTEGER, contextOf(Map.of())));
    }

    @Test
    @DisplayName("FormulaExpression throws XmlConversionException on non-numeric variable value")
    void throwsOnNonNumericFormulaVariable() {
        XmlPath badField = XmlPath.parse("/SRC/WEIGHT");
        MappingExpression.FormulaExpression formula = new MappingExpression.FormulaExpression(
                "Weight * 2",
                DataType.FLOAT,
                Map.of("Weight", new MappingExpression.FieldExpression(badField))
        );
        SourceXmlContext ctx = contextOf(Map.of(badField, List.of("N/A")));

        XmlConversionException ex = assertThrows(
                XmlConversionException.class,
                () -> evaluator.evaluateValues(formula, DataType.FLOAT, ctx)
        );
        assertTrue(ex.getMessage().contains("Weight"));
        assertTrue(ex.getMessage().contains("N/A"));
    }

    @Test
    @DisplayName("Evaluates all 13 parsed rules from docs/conversion-v3.json including nested composites")
    void evaluatesAllConversionV3RulesEndToEnd() throws IOException {
        MappingPackageParser parser = new MappingPackageParser();
        MappingPackageDefinition definition = parser.parse(new ObjectMapper().readTree(loadConversionV3Json()));

        SourceXmlContext ctx = contextOf(Map.ofEntries(
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1"), List.of("Genk")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/VBELN"), List.of("80012345")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/STREET1"), List.of("Transportlaan")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/POSTL_COD1"), List.of("3600")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/E_MAIL"), List.of("ops@nouryon.example")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/DOZEN_AANWEZIG"), List.of("50")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/DOZEN_WEG"), List.of("12")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/BRGEW"), List.of("10.5")),
                Map.entry(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/E1EDL26/UMVKZ"), List.of("2"))
        ));

        Map<String, String> evaluatedByTarget = new LinkedHashMap<>();
        for (MappingRule rule : definition.rules()) {
            evaluator.evaluateSingle(rule.expression(), rule.dataType(), ctx)
                    .ifPresent(val -> evaluatedByTarget.put(rule.targetPath().normalized(), val));
        }

        assertEquals("Genk", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/CITY"));
        assertEquals("BE", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/COUNTRY"));
        assertEquals("10", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVHDR/EMPLOYEES"));
        assertEquals("7.5", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVHDR/TEMPERATURE"));
        assertEquals("80012345", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVHDUNITM/DELIV_NUMB"));
        assertEquals("80012345", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVITEMRPO/DELIV_NUMB"));
        assertEquals("80012345", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVHDR/DELIV_NUMB"));
        assertEquals("Transportlaan Genk 3600", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/STREET"));
        assertEquals("ops@nouryon.example", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/TEL1_NUMBER"));
        // DOZEN_BINNEN missing -> 0 => 50 - 12 + 0 = 38
        assertEquals("38", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVITEM/DLV_QTY_STOCK"));
        // PARTNER_ID and PARTNER_Q missing -> fallback constant UNKNOWN => ID-UNKNOWN_NOURYON
        assertEquals("ID-UNKNOWN_NOURYON", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/ADDR_NO"));
        assertEquals("ID-UNKNOWN_NOURYON", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVPARTNER/PARTNER_NO"));
        // NTGEW missing -> fallback BRGEW (10.5) * 2 + 1.25 = 22.25
        assertEquals("22.25", evaluatedByTarget.get("/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVITEM/NET_WEIGHT_CALC"));
    }

    @Test
    @DisplayName("Rejects null constructor dependency and null evaluation arguments")
    void rejectsNullArguments() {
        assertThrows(NullPointerException.class, () -> new ExpressionEvaluator(null));
        SourceXmlContext emptyCtx = path -> List.of();
        MappingExpression constant = new MappingExpression.ConstantExpression("x", DataType.STRING);
        assertThrows(NullPointerException.class, () -> evaluator.evaluateValues(null, DataType.STRING, emptyCtx));
        assertThrows(NullPointerException.class, () -> evaluator.evaluateValues(constant, DataType.STRING, null));
    }

    private static SourceXmlContext contextOf(Map<XmlPath, List<String>> values) {
        return path -> values.getOrDefault(path, List.of());
    }

    private static String loadConversionV3Json() throws IOException {
        try (var stream = ExpressionEvaluatorTest.class.getResourceAsStream("/conversion-v3.json")) {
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
