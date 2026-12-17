package be.pxl.services.runtime.exception;

/**
 * Base exception for errors occurring while transforming a parsed customer interface
 * into the target H. Essers XML format.
 */
public class InterfaceConversionException extends RuntimeException {

    public InterfaceConversionException(String message) {
        super(message);
    }

    public InterfaceConversionException(String message, Throwable cause) {
        super(message, cause);
    }
}
