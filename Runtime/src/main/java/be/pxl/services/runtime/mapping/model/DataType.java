package be.pxl.services.runtime.mapping.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

import be.pxl.services.runtime.exception.XmlConversionException;

/**
 * Supported mapping data types from {@code conversion-v3.json} ({@code S}, {@code I}, {@code F}).
 */
public enum DataType {
    STRING("S"),
    INTEGER("I"),
    FLOAT("F");

    private static final int MAX_DECIMAL_MAGNITUDE = 1000;

    private final String code;

    DataType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static DataType fromCode(String rawCode) {
        if (rawCode == null || rawCode.isBlank()) {
            return STRING;
        }
        return switch (rawCode.trim().toUpperCase(Locale.ROOT)) {
            case "S", "STRING" -> STRING;
            case "I", "INT", "INTEGER" -> INTEGER;
            case "F", "FLOAT", "DOUBLE", "DECIMAL" -> FLOAT;
            default -> throw new IllegalArgumentException("Unsupported data_type: " + rawCode);
        };
    }

    public String formatDecimal(BigDecimal value) {
        if (value == null) {
            return "";
        }
        if (!isWithinDecimalBounds(value)) {
            throw new XmlConversionException("Numeric value exceeds maximum supported range for formatting");
        }
        if (this == INTEGER) {
            return value.setScale(0, RoundingMode.HALF_UP).toPlainString();
        }
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        return normalized.toPlainString();
    }

    public static boolean isWithinDecimalBounds(BigDecimal value) {
        long magnitude = (long) value.precision() - value.scale();
        return Math.abs((long) value.scale()) <= MAX_DECIMAL_MAGNITUDE
                && Math.abs(magnitude) <= MAX_DECIMAL_MAGNITUDE;
    }
}
