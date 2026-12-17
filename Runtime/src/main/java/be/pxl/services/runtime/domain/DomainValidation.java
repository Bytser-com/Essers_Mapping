package be.pxl.services.runtime.domain;

/**
 * Shared validation helpers for immutable SFTP interface domain records.
 */
final class DomainValidation {

    private DomainValidation() {
    }

    static String requireExactNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        if (!value.equals(value.trim())) {
            throw new IllegalArgumentException(field + " must not have leading or trailing whitespace");
        }
        return value;
    }
}
