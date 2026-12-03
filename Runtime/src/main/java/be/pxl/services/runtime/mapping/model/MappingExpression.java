package be.pxl.services.runtime.mapping.model;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Recursive expression AST supporting all mapping relations defined in {@code conversion-v3.json}:
 * {@code field}, {@code constant}, {@code concat}, {@code fallback}, and {@code formula}.
 */
public sealed interface MappingExpression permits
        MappingExpression.FieldExpression,
        MappingExpression.ConstantExpression,
        MappingExpression.ConcatExpression,
        MappingExpression.FallbackExpression,
        MappingExpression.FormulaExpression {

    void collectSourcePaths(Set<XmlPath> sink);

    default Set<XmlPath> referencedSourcePaths() {
        Set<XmlPath> paths = new LinkedHashSet<>();
        collectSourcePaths(paths);
        return paths;
    }

    record FieldExpression(XmlPath path) implements MappingExpression {
        public FieldExpression {
            Objects.requireNonNull(path, "path must not be null");
        }

        @Override
        public void collectSourcePaths(Set<XmlPath> sink) {
            sink.add(path);
        }
    }

    record ConstantExpression(String value, DataType dataType) implements MappingExpression {
        public ConstantExpression {
            dataType = dataType != null ? dataType : DataType.STRING;
        }

        @Override
        public void collectSourcePaths(Set<XmlPath> sink) {
            // Constants do not reference any source XML path.
        }
    }

    record ConcatPart(int position, String separator, MappingExpression source) {
        public ConcatPart {
            separator = separator != null ? separator : "";
            Objects.requireNonNull(source, "source must not be null");
        }
    }

    record ConcatExpression(List<ConcatPart> parts) implements MappingExpression {
        public ConcatExpression {
            Objects.requireNonNull(parts, "parts must not be null");
            parts = parts.stream()
                    .sorted(Comparator.comparingInt(ConcatPart::position))
                    .toList();
        }

        @Override
        public void collectSourcePaths(Set<XmlPath> sink) {
            for (ConcatPart part : parts) {
                part.source().collectSourcePaths(sink);
            }
        }
    }

    record FallbackCandidate(int priority, MappingExpression source) {
        public FallbackCandidate {
            Objects.requireNonNull(source, "source must not be null");
        }
    }

    record FallbackExpression(List<FallbackCandidate> candidates) implements MappingExpression {
        public FallbackExpression {
            Objects.requireNonNull(candidates, "candidates must not be null");
            candidates = candidates.stream()
                    .sorted(Comparator.comparingInt(FallbackCandidate::priority))
                    .toList();
        }

        @Override
        public void collectSourcePaths(Set<XmlPath> sink) {
            for (FallbackCandidate candidate : candidates) {
                candidate.source().collectSourcePaths(sink);
            }
        }
    }

    record FormulaExpression(String formula, DataType dataType, Map<String, MappingExpression> variables)
            implements MappingExpression {
        public FormulaExpression {
            if (formula == null || formula.isBlank()) {
                throw new IllegalArgumentException("formula must not be blank");
            }
            dataType = dataType != null ? dataType : DataType.FLOAT;
            Map<String, MappingExpression> copy = new LinkedHashMap<>();
            if (variables != null) {
                for (Map.Entry<String, MappingExpression> entry : variables.entrySet()) {
                    Objects.requireNonNull(entry.getKey(), "variable name must not be null");
                    Objects.requireNonNull(entry.getValue(), "variable expression must not be null");
                    copy.put(entry.getKey(), entry.getValue());
                }
            }
            variables = Collections.unmodifiableMap(copy);
        }

        @Override
        public void collectSourcePaths(Set<XmlPath> sink) {
            for (MappingExpression variableExpr : variables.values()) {
                variableExpr.collectSourcePaths(sink);
            }
        }
    }
}
