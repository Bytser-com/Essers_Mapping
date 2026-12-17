package be.pxl.services.runtime.mapping;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import be.pxl.services.runtime.exception.XmlConversionException;

/**
 * Stateless, deterministic recursive-descent arithmetic evaluator backed by {@link BigDecimal}
 * with {@link MathContext#DECIMAL64}.
 *
 * <p>Implemented as a small hand-written parser instead of a scripting engine (such as JS/SpEL)
 * to prevent arbitrary code execution from mapping packages and avoid binary floating-point
 * rounding drift on logistics weights and quantities.
 *
 * <p>Grammar (lowest to highest precedence):
 * <pre>
 * expr    := term (('+' | '-') term)*
 * term    := unary (('*' | '/') unary)*
 * unary   := ('+' | '-') unary | primary
 * primary := NUMBER | IDENTIFIER | '(' expr ')'
 * </pre>
 */
@Component
public class FormulaEvaluator {

    private static final MathContext MATH_CONTEXT = MathContext.DECIMAL64;
    private static final int MAX_DEPTH = 64;

    public FormulaEvaluator() {
        // Stateless component
    }

    public BigDecimal evaluate(String formula, Map<String, BigDecimal> variableValues) {
        if (formula == null || formula.isBlank()) {
            throw new XmlConversionException("Formula must not be blank");
        }
        Map<String, BigDecimal> safeVariables = variableValues != null ? variableValues : Map.of();
        Parser parser = new Parser(formula, safeVariables);
        return parser.parse();
    }

    private static final class Parser {

        private final String formula;
        private final Map<String, BigDecimal> variables;
        private int pos;
        private int depth;

        private Parser(String formula, Map<String, BigDecimal> variables) {
            this.formula = formula;
            this.variables = variables;
        }

        private BigDecimal parse() {
            BigDecimal result = parseExpr();
            skipWhitespace();
            if (pos < formula.length()) {
                throw new XmlConversionException(
                        "Unexpected token at position " + pos + " in formula: " + formula
                );
            }
            return result;
        }

        private BigDecimal parseExpr() {
            BigDecimal left = parseTerm();
            while (true) {
                skipWhitespace();
                if (match('+')) {
                    left = left.add(parseTerm(), MATH_CONTEXT);
                } else if (match('-')) {
                    left = left.subtract(parseTerm(), MATH_CONTEXT);
                } else {
                    return left;
                }
            }
        }

        private BigDecimal parseTerm() {
            BigDecimal left = parseUnary();
            while (true) {
                skipWhitespace();
                if (match('*')) {
                    left = left.multiply(parseUnary(), MATH_CONTEXT);
                } else if (match('/')) {
                    BigDecimal divisor = parseUnary();
                    if (divisor.compareTo(BigDecimal.ZERO) == 0) {
                        throw new XmlConversionException("Division by zero in formula: " + formula);
                    }
                    left = left.divide(divisor, MATH_CONTEXT);
                } else {
                    return left;
                }
            }
        }

        private BigDecimal parseUnary() {
            skipWhitespace();
            if (match('+')) {
                return parseWithDepth(this::parseUnary);
            }
            if (match('-')) {
                return parseWithDepth(this::parseUnary).negate(MATH_CONTEXT);
            }
            return parsePrimary();
        }

        private BigDecimal parsePrimary() {
            skipWhitespace();
            if (pos >= formula.length()) {
                throw new XmlConversionException("Unexpected end of formula: " + formula);
            }

            char current = formula.charAt(pos);
            if (current == '(') {
                pos++;
                BigDecimal value = parseWithDepth(this::parseExpr);
                skipWhitespace();
                if (!match(')')) {
                    throw new XmlConversionException("Mismatched parentheses in formula: " + formula);
                }
                return value;
            }
            if (isAsciiDigit(current) || current == '.') {
                return parseNumber();
            }
            if (isIdentifierStart(current)) {
                return parseIdentifier();
            }
            throw new XmlConversionException(
                    "Unexpected character '" + current + "' at position " + pos + " in formula: " + formula
            );
        }

        private BigDecimal parseNumber() {
            int start = pos;
            int integerDigits = consumeDigits();
            int fractionalDigits = 0;

            if (pos < formula.length() && formula.charAt(pos) == '.') {
                pos++;
                fractionalDigits = consumeDigits();
                if (fractionalDigits == 0) {
                    throw new XmlConversionException("Invalid number literal at position " + start + " in formula: " + formula);
                }
            }
            if (integerDigits == 0 && fractionalDigits == 0) {
                throw new XmlConversionException("Invalid number literal at position " + start + " in formula: " + formula);
            }

            String token = formula.substring(start, pos);
            try {
                return new BigDecimal(token);
            } catch (NumberFormatException ex) {
                throw new XmlConversionException("Invalid number literal '" + token + "' in formula: " + formula, ex);
            }
        }

        private BigDecimal parseIdentifier() {
            int start = pos;
            pos++;
            while (pos < formula.length() && isIdentifierPart(formula.charAt(pos))) {
                pos++;
            }
            String name = formula.substring(start, pos);
            if (!variables.containsKey(name)) {
                throw new XmlConversionException("Undefined variable in formula: " + name);
            }
            BigDecimal value = variables.get(name);
            return value != null ? value : BigDecimal.ZERO;
        }

        // Caps parenthesis/unary nesting depth to prevent StackOverflowError on crafted formulas.
        private BigDecimal parseWithDepth(Supplier<BigDecimal> action) {
            depth++;
            if (depth > MAX_DEPTH) {
                throw new XmlConversionException("Formula exceeds maximum nesting depth of " + MAX_DEPTH);
            }
            try {
                return action.get();
            } finally {
                depth--;
            }
        }

        private int consumeDigits() {
            int count = 0;
            while (pos < formula.length() && isAsciiDigit(formula.charAt(pos))) {
                pos++;
                count++;
            }
            return count;
        }

        private void skipWhitespace() {
            while (pos < formula.length() && Character.isWhitespace(formula.charAt(pos))) {
                pos++;
            }
        }

        private boolean match(char expected) {
            if (pos < formula.length() && formula.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        private static boolean isAsciiDigit(char ch) {
            return ch >= '0' && ch <= '9';
        }

        private static boolean isIdentifierStart(char ch) {
            return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_';
        }

        private static boolean isIdentifierPart(char ch) {
            return isIdentifierStart(ch) || isAsciiDigit(ch);
        }
    }
}
