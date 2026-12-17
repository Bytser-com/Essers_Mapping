package be.pxl.services.runtime.mapping;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import be.pxl.services.runtime.exception.XmlConversionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FormulaEvaluatorTest {

    private final FormulaEvaluator evaluator = new FormulaEvaluator();

    @Test
    @DisplayName("Evaluates basic arithmetic with operator precedence and left-associativity")
    void evaluatesPrecedenceAndAssociativity() {
        assertDecimalEquals("14", evaluator.evaluate("2 + 3 * 4", Map.of()));
        assertDecimalEquals("20", evaluator.evaluate("(2 + 3) * 4", Map.of()));
        assertDecimalEquals("7", evaluator.evaluate("10 - 6 / 2", Map.of()));
        assertDecimalEquals("5", evaluator.evaluate("10 - 3 - 2", Map.of()));
        assertDecimalEquals("2", evaluator.evaluate("24 / 6 / 2", Map.of()));
        assertDecimalEquals("3.75", evaluator.evaluate("1.25 + 2.5", Map.of()));
        assertDecimalEquals("0.5", evaluator.evaluate(".5", Map.of()));
        assertDecimalEquals("0", evaluator.evaluate("0.0", Map.of()));
    }

    @Test
    @DisplayName("Evaluates unary plus, unary minus, and nested parentheses")
    void evaluatesUnaryAndNestedParentheses() {
        assertDecimalEquals("-5", evaluator.evaluate("-5", Map.of()));
        assertDecimalEquals("5", evaluator.evaluate("+5", Map.of()));
        assertDecimalEquals("5", evaluator.evaluate("--5", Map.of()));
        assertDecimalEquals("10", evaluator.evaluate("-(2 + 3) * -2", Map.of()));
        assertDecimalEquals("7", evaluator.evaluate("10 + -3", Map.of()));
        assertDecimalEquals("3", evaluator.evaluate("((1 + 2))", Map.of()));
    }

    @Test
    @DisplayName("Evaluates conversion-v3.json formulas with variables")
    void evaluatesConversionV3Formulas() {
        Map<String, BigDecimal> stockVars = Map.of(
                "DozenAanwezig", new BigDecimal("100"),
                "DozenWeg", new BigDecimal("30"),
                "DozenBinnen", new BigDecimal("5")
        );
        assertDecimalEquals("75", evaluator.evaluate("DozenAanwezig - DozenWeg + DozenBinnen", stockVars));

        Map<String, BigDecimal> weightVars = Map.of(
                "Weight", new BigDecimal("12.5"),
                "ConversionFactor", new BigDecimal("2"),
                "TareOffset", new BigDecimal("1.25")
        );
        assertDecimalEquals("26.25", evaluator.evaluate("(Weight * ConversionFactor) + TareOffset", weightVars));

        Map<String, BigDecimal> underscoreVars = Map.of("_a1", new BigDecimal("4"), "B_2", new BigDecimal("6"));
        assertDecimalEquals("10", evaluator.evaluate("_a1 + B_2", underscoreVars));
    }

    @Test
    @DisplayName("Treats null variable value as zero and null variable map as empty")
    void handlesNullVariableValuesAndNullMap() {
        Map<String, BigDecimal> vars = new HashMap<>();
        vars.put("x", null);
        vars.put("y", new BigDecimal("7"));

        assertDecimalEquals("7", evaluator.evaluate("x + y", vars));
        assertDecimalEquals("3", evaluator.evaluate("1 + 2", null));
    }

    @Test
    @DisplayName("Uses MathContext.DECIMAL64 for non-terminating decimal divisions")
    void handlesNonTerminatingDivision() {
        BigDecimal result = evaluator.evaluate("1 / 3", Map.of());
        assertEquals(0, new BigDecimal("0.3333333333333333").compareTo(result));
    }

    @Test
    @DisplayName("Throws XmlConversionException for undefined variables")
    void throwsOnUndefinedVariable() {
        Map<String, BigDecimal> vars = Map.of("Known", BigDecimal.ONE);
        XmlConversionException ex = assertThrows(
                XmlConversionException.class,
                () -> evaluator.evaluate("Known + MissingVar", vars)
        );
        assertTrue(ex.getMessage().contains("Undefined variable in formula: MissingVar"));
    }

    @Test
    @DisplayName("Throws XmlConversionException on division by zero")
    void throwsOnDivisionByZero() {
        Map<String, BigDecimal> emptyVars = Map.of();
        XmlConversionException literalEx = assertThrows(
                XmlConversionException.class,
                () -> evaluator.evaluate("10 / 0", emptyVars)
        );
        assertTrue(literalEx.getMessage().contains("Division by zero"));

        assertThrows(
                XmlConversionException.class,
                () -> evaluator.evaluate("10 / (5 - 5)", emptyVars)
        );
        Map<String, BigDecimal> zeroVars = Map.of("ZeroVar", new BigDecimal("0.00"));
        assertThrows(
                XmlConversionException.class,
                () -> evaluator.evaluate("10 / ZeroVar", zeroVars)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "(1 + 2",
            "1 + 2)",
            "()",
            "1 2",
            "1 + 2 3",
            "10abc",
            "10.",
            ".",
            "1.2.3",
            "1 +",
            "* 2",
            "1 + * 2",
            "1 @ 2",
            "1; 2",
            "Runtime.getRuntime()"
    })
    @DisplayName("Rejects invalid, malformed, or unsafe formula syntax")
    void rejectsMalformedFormulas(String badFormula) {
        assertThrows(XmlConversionException.class, () -> evaluator.evaluate(badFormula, Map.of()));
    }

    @Test
    @DisplayName("Rejects null formula and excessively deep nesting or unary chains")
    void rejectsNullFormulaAndExcessiveDepth() {
        assertThrows(XmlConversionException.class, () -> evaluator.evaluate(null, Map.of()));

        String deepParens = "(".repeat(65) + "1" + ")".repeat(65);
        assertThrows(XmlConversionException.class, () -> evaluator.evaluate(deepParens, Map.of()));

        String deepUnary = "-".repeat(65) + "1";
        assertThrows(XmlConversionException.class, () -> evaluator.evaluate(deepUnary, Map.of()));
    }

    private static void assertDecimalEquals(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                () -> "Expected " + expected + " but got " + actual);
    }
}
