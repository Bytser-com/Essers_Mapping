package be.pxl.services.runtime.exception;

/**
 * Thrown when a customer has no mapping package for the requested package type.
 */
public class MappingPackageNotFoundException extends RuntimeException {

    // Error code in the 404 response, so the caller can recognise this case without parsing the text
    public static final String ERROR_CODE = "NO_ACTIVE_MAPPING";

    public MappingPackageNotFoundException(String message) {
        super(message);
    }
}
