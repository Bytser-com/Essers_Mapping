package be.pxl.services.runtime.exception;

/**
 * Thrown when an {@code MPackage.json} payload has an invalid structure or unsupported rule definition.
 */
public class InvalidMappingPackageException extends RuntimeException {

    public InvalidMappingPackageException(String message) {
        super(message);
    }

    public InvalidMappingPackageException(String message, Throwable cause) {
        super(message, cause);
    }
}
