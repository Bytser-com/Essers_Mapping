package be.pxl.services.runtime.config;

import org.slf4j.Logger;

/**
 * Shared validation and safe-default helpers for {@code @ConfigurationProperties} records.
 */
final class PropertyValidation {

    static final int MAX_PORT = 65_535;

    private PropertyValidation() {
    }

    static String defaultIfBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    static int validPortOrDefault(Logger logger, String prefix, int port, int fallback) {
        if (port <= 0 || port > MAX_PORT) {
            logger.warn("Invalid {}.port={} (expected 1..{}); falling back to {}", prefix, port, MAX_PORT, fallback);
            return fallback;
        }
        return port;
    }

    static int positiveIntOrDefault(Logger logger, String prefix, String propertyName, int value, int fallback) {
        if (value <= 0) {
            logger.warn("Invalid {}.{}={}; falling back to {}", prefix, propertyName, value, fallback);
            return fallback;
        }
        return value;
    }

    static long positiveLongOrDefault(Logger logger, String prefix, String propertyName, long value, long fallback) {
        if (value <= 0) {
            logger.warn("Invalid {}.{}={}; falling back to {}", prefix, propertyName, value, fallback);
            return fallback;
        }
        return value;
    }

    static int nonNegativeIntOrZero(Logger logger, String prefix, String propertyName, int value) {
        if (value < 0) {
            logger.warn("Invalid {}.{}={}; clamping to 0", prefix, propertyName, value);
            return 0;
        }
        return value;
    }

    static long nonNegativeLongOrZero(Logger logger, String prefix, String propertyName, long value) {
        if (value < 0) {
            logger.warn("Invalid {}.{}={}; clamping to 0", prefix, propertyName, value);
            return 0L;
        }
        return value;
    }
}
