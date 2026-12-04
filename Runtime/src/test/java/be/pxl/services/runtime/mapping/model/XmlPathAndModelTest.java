package be.pxl.services.runtime.mapping.model;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import be.pxl.services.runtime.mapping.SourceXmlContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlPathAndModelTest {

    @Test
    @DisplayName("XmlPath parses element paths, attribute paths, and strips namespace prefixes")
    void parsesElementsAttributesAndNamespaces() {
        XmlPath elementPath = XmlPath.parse(" DELVRY03/IDOC/E1EDL20/CITY1 ");
        assertEquals("/DELVRY03/IDOC/E1EDL20/CITY1", elementPath.normalized());
        assertEquals(List.of("DELVRY03", "IDOC", "E1EDL20", "CITY1"), elementPath.elementSegments());
        assertEquals("DELVRY03", elementPath.rootElement());
        assertEquals("CITY1", elementPath.lastElement());
        assertEquals(4, elementPath.elementDepth());
        assertFalse(elementPath.isAttribute());
        assertEquals(Optional.empty(), elementPath.attributeName());
        assertEquals(elementPath, elementPath.elementPath());

        XmlPath attrPath = XmlPath.parse("/ns:DELVRY03/p:IDOC/@xlink:BEGIN");
        assertEquals("/DELVRY03/IDOC/@BEGIN", attrPath.normalized());
        assertTrue(attrPath.isAttribute());
        assertEquals(Optional.of("BEGIN"), attrPath.attributeName());
        assertEquals(XmlPath.parse("/DELVRY03/IDOC"), attrPath.elementPath());
        assertEquals(Optional.of(XmlPath.parse("/DELVRY03/IDOC")), attrPath.parent());
    }

    @Test
    @DisplayName("XmlPath navigation, prefix checks, relative segments, and equality work consistently")
    void supportsNavigationPrefixAndEquality() {
        XmlPath root = XmlPath.ofElements(List.of("DELVRY03"));
        assertEquals(Optional.empty(), root.parent());

        XmlPath idoc = root.childElement("IDOC");
        XmlPath item = idoc.childElement("E1EDL24");
        XmlPath qty = item.childElement("LFIMG");

        assertEquals(Optional.of(idoc), item.parent());
        assertTrue(qty.startsWithElements(idoc));
        assertTrue(qty.startsWithElements(qty));
        assertFalse(idoc.startsWithElements(qty));
        assertFalse(qty.startsWithElements(XmlPath.parse("/DELVRY03/IDOC/@BEGIN")));
        assertEquals(List.of("E1EDL24", "LFIMG"), qty.relativeElementSegments(idoc));
        assertThrows(IllegalArgumentException.class, () -> idoc.relativeElementSegments(qty));

        XmlPath duplicate = XmlPath.parse("/DELVRY03/IDOC/E1EDL24/LFIMG");
        assertEquals(qty, duplicate);
        assertEquals(qty.hashCode(), duplicate.hashCode());
        assertEquals("/DELVRY03/IDOC/E1EDL24/LFIMG", qty.toString());
        assertNotEquals(qty, item);
        assertNotEquals(qty, "/DELVRY03/IDOC/E1EDL24/LFIMG");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "/",
            "/A/",
            "/A//B",
            "/A/./B",
            "/A/../B",
            "/@attr",
            "/A/@attr/B",
            "/A/@",
            "/A/bad name",
            "/A/bad<tag",
            "/A/bad>tag",
            "/A/bad\\tag",
            "/A/ns:"
    })
    @DisplayName("XmlPath rejects invalid path strings")
    void rejectsInvalidXmlPaths(String rawPath) {
        assertThrows(IllegalArgumentException.class, () -> XmlPath.parse(rawPath));
    }

    @Test
    @DisplayName("XmlPath rejects null parse input and empty ofElements list")
    void rejectsNullAndEmptyXmlPathInputs() {
        assertThrows(IllegalArgumentException.class, () -> XmlPath.parse(null));
        assertThrows(IllegalArgumentException.class, () -> XmlPath.ofElements(null));
        assertThrows(IllegalArgumentException.class, () -> XmlPath.ofElements(List.of()));
    }

    @Test
    @DisplayName("DataType resolves codes case-insensitively and formats decimals without scientific notation")
    void resolvesDataTypeCodesAndFormatsDecimals() {
        assertEquals("S", DataType.STRING.code());
        assertEquals("I", DataType.INTEGER.code());
        assertEquals("F", DataType.FLOAT.code());

        assertEquals(DataType.STRING, DataType.fromCode(null));
        assertEquals(DataType.STRING, DataType.fromCode("  "));
        assertEquals(DataType.STRING, DataType.fromCode("s"));
        assertEquals(DataType.STRING, DataType.fromCode("STRING"));
        assertEquals(DataType.INTEGER, DataType.fromCode("i"));
        assertEquals(DataType.INTEGER, DataType.fromCode("int"));
        assertEquals(DataType.INTEGER, DataType.fromCode("INTEGER"));
        assertEquals(DataType.FLOAT, DataType.fromCode("f"));
        assertEquals(DataType.FLOAT, DataType.fromCode("double"));
        assertEquals(DataType.FLOAT, DataType.fromCode("DECIMAL"));
        assertThrows(IllegalArgumentException.class, () -> DataType.fromCode("DATE"));

        assertEquals("", DataType.FLOAT.formatDecimal(null));
        assertEquals("3", DataType.INTEGER.formatDecimal(new BigDecimal("2.5")));
        assertEquals("2", DataType.INTEGER.formatDecimal(new BigDecimal("2.4")));
        assertEquals("7.5", DataType.FLOAT.formatDecimal(new BigDecimal("7.500")));
        assertEquals("0", DataType.FLOAT.formatDecimal(new BigDecimal("0.000")));
        assertEquals("1000", DataType.FLOAT.formatDecimal(new BigDecimal("1000.00")));
    }

    @Test
    @DisplayName("MappingExpression collects nested source paths and enforces defaults and immutability")
    void validatesMappingExpressionModels() {
        XmlPath p1 = XmlPath.parse("/A/ONE");
        XmlPath p2 = XmlPath.parse("/A/TWO");
        XmlPath p3 = XmlPath.parse("/A/THREE");

        MappingExpression.ConstantExpression constant = new MappingExpression.ConstantExpression("val", null);
        assertEquals(DataType.STRING, constant.dataType());
        assertTrue(constant.referencedSourcePaths().isEmpty());

        MappingExpression.ConcatExpression concat = new MappingExpression.ConcatExpression(List.of(
                new MappingExpression.ConcatPart(2, null, new MappingExpression.FieldExpression(p2)),
                new MappingExpression.ConcatPart(1, "-", new MappingExpression.FieldExpression(p1))
        ));
        assertEquals(1, concat.parts().get(0).position());
        assertEquals("", concat.parts().get(1).separator());

        MappingExpression.FallbackExpression fallback = new MappingExpression.FallbackExpression(List.of(
                new MappingExpression.FallbackCandidate(2, constant),
                new MappingExpression.FallbackCandidate(1, new MappingExpression.FieldExpression(p3))
        ));
        assertEquals(1, fallback.candidates().get(0).priority());

        MappingExpression.FormulaExpression formula = new MappingExpression.FormulaExpression(
                "x + y",
                null,
                Map.of("x", concat, "y", fallback)
        );
        assertEquals(DataType.FLOAT, formula.dataType());
        assertEquals(Set.of(p1, p2, p3), formula.referencedSourcePaths());

        assertThrows(IllegalArgumentException.class, () -> new MappingExpression.FormulaExpression(" ", DataType.FLOAT, Map.of()));
    }

    @Test
    @DisplayName("MappingRule, MappingPackageDefinition, and SourceXmlContext apply defaults and defensive copies")
    void validatesRulePackageAndSourceContext() {
        XmlPath target = XmlPath.parse("/TGT/NODE");
        MappingExpression expr = new MappingExpression.ConstantExpression("OK", DataType.STRING);

        MappingRule rule = new MappingRule("  ", target, null, expr);
        assertEquals("1:1", rule.mappingType());
        assertEquals(DataType.STRING, rule.dataType());

        List<MappingRule> mutableRules = new ArrayList<>();
        mutableRules.add(rule);
        MappingPackageDefinition pkg = new MappingPackageDefinition(" ", mutableRules);
        mutableRules.clear();

        assertEquals("3.0", pkg.schemaVersion());
        assertEquals(1, pkg.rules().size());
        assertThrows(UnsupportedOperationException.class, () -> pkg.rules().add(rule));

        SourceXmlContext ctx = path -> path.equals(target) ? List.of("first", "second") : List.of();
        assertEquals(Optional.of("first"), ctx.resolveFirstValue(target));
        assertEquals(Optional.empty(), ctx.resolveFirstValue(XmlPath.parse("/TGT/OTHER")));
    }
}
