package be.pxl.services.runtime.mapping;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.exception.XmlConversionException;
import be.pxl.services.runtime.mapping.model.DataType;
import be.pxl.services.runtime.mapping.model.MappingExpression;

/**
 * Evaluates recursive {@link MappingExpression} AST nodes against a {@link SourceXmlContext}.
 */
@Component
public class ExpressionEvaluator {

    private static final int MAX_NUMERIC_INPUT_LENGTH = 64;
    private static final int MAX_DECIMAL_MAGNITUDE = 1000;

    private final FormulaEvaluator formulaEvaluator;

    public ExpressionEvaluator() {
        this(new FormulaEvaluator());
    }

    @Autowired
    public ExpressionEvaluator(FormulaEvaluator formulaEvaluator) {
        this.formulaEvaluator = Objects.requireNonNull(formulaEvaluator, "formulaEvaluator must not be null");
    }

    public List<String> evaluateValues(
            MappingExpression expression,
            DataType targetDataType,
            SourceXmlContext context
    ) {
        Objects.requireNonNull(expression, "expression must not be null");
        Objects.requireNonNull(context, "context must not be null");
        DataType effectiveTargetType = targetDataType != null ? targetDataType : DataType.STRING;

        return switch (expression) {
            case MappingExpression.FieldExpression field -> evaluateField(field, context);
            case MappingExpression.ConstantExpression constant -> evaluateConstant(constant);
            case MappingExpression.ConcatExpression concat -> evaluateConcat(concat, context);
            case MappingExpression.FallbackExpression fallback -> evaluateFallback(fallback, effectiveTargetType, context);
            case MappingExpression.FormulaExpression formula -> evaluateFormula(formula, effectiveTargetType, context);
        };
    }

    public Optional<String> evaluateSingle(
            MappingExpression expression,
            DataType targetDataType,
            SourceXmlContext context
    ) {
        List<String> values = evaluateValues(expression, targetDataType, context);
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }

    private List<String> evaluateField(MappingExpression.FieldExpression field, SourceXmlContext context) {
        List<String> values = context.resolveValues(field.path());
        return values == null ? List.of() : values;
    }

    private List<String> evaluateConstant(MappingExpression.ConstantExpression constant) {
        return List.of(constant.value() == null ? "" : constant.value());
    }

    private List<String> evaluateConcat(MappingExpression.ConcatExpression concat, SourceXmlContext context) {
        List<ResolvedConcatPart> nonEmptyParts = new ArrayList<>(concat.parts().size());
        for (MappingExpression.ConcatPart part : concat.parts()) {
            Optional<String> evaluated = evaluateSingle(part.source(), DataType.STRING, context);
            if (evaluated.isPresent() && !evaluated.get().isBlank()) {
                nonEmptyParts.add(new ResolvedConcatPart(evaluated.get(), part.separator()));
            }
        }
        if (nonEmptyParts.isEmpty()) {
            return List.of();
        }

        StringBuilder result = new StringBuilder();
        for (int i = 0; i < nonEmptyParts.size(); i++) {
            ResolvedConcatPart part = nonEmptyParts.get(i);
            result.append(part.value());
            if (i < nonEmptyParts.size() - 1) {
                result.append(part.separator());
            }
        }
        return List.of(result.toString());
    }

    private List<String> evaluateFallback(
            MappingExpression.FallbackExpression fallback,
            DataType targetDataType,
            SourceXmlContext context
    ) {
        for (MappingExpression.FallbackCandidate candidate : fallback.candidates()) {
            Optional<String> evaluated = evaluateSingle(candidate.source(), targetDataType, context);
            if (evaluated.isPresent() && !evaluated.get().isBlank()) {
                return List.of(evaluated.get());
            }
        }
        return List.of();
    }

    private List<String> evaluateFormula(
            MappingExpression.FormulaExpression formula,
            DataType targetDataType,
            SourceXmlContext context
    ) {
        Map<String, BigDecimal> resolvedVariables = new LinkedHashMap<>();
        for (Map.Entry<String, MappingExpression> entry : formula.variables().entrySet()) {
            String varName = entry.getKey();
            Optional<String> rawValue = evaluateSingle(entry.getValue(), DataType.FLOAT, context);
            if (rawValue.isEmpty() || rawValue.get().isBlank()) {
                resolvedVariables.put(varName, BigDecimal.ZERO);
            } else {
                resolvedVariables.put(varName, parseDecimalVariable(varName, rawValue.get(), formula.formula()));
            }
        }

        BigDecimal result = formulaEvaluator.evaluate(formula.formula(), resolvedVariables);
        return List.of(formula.dataType().formatDecimal(result));
    }

    private BigDecimal parseDecimalVariable(String varName, String rawValue, String formulaText) {
        String trimmed = rawValue.trim();
        if (trimmed.length() > MAX_NUMERIC_INPUT_LENGTH) {
            throw new XmlConversionException(
                    "Variable '" + varName + "' exceeds maximum numeric length in formula: " + formulaText
            );
        }
        try {
            BigDecimal parsed = new BigDecimal(trimmed);
            long magnitude = (long) parsed.precision() - parsed.scale();
            if (Math.abs((long) parsed.scale()) > MAX_DECIMAL_MAGNITUDE
                    || Math.abs(magnitude) > MAX_DECIMAL_MAGNITUDE) {
                throw new XmlConversionException(
                        "Variable '" + varName + "' has out-of-range numeric value '" + trimmed + "' in formula: " + formulaText
                );
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new XmlConversionException(
                    "Variable '" + varName + "' has non-numeric value '" + trimmed + "' in formula: " + formulaText,
                    ex
            );
        }
    }

    private record ResolvedConcatPart(String value, String separator) {
    }
}
