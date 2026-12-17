package be.pxl.services.runtime.exception;

/**
 * Base exception for incoming customer interface payloads that are empty, malformed,
 * or cannot be parsed according to their expected input format (XML, EDI, PDF, etc.).
 */
public class InvalidInterfaceInputException extends RuntimeException {

    public InvalidInterfaceInputException(String message) {
        super(message);
    }

    public InvalidInterfaceInputException(String message, Throwable cause) {
        super(message, cause);
    }
}
