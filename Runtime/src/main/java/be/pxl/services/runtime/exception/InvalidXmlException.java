package be.pxl.services.runtime.exception;

/**
 * Thrown when an incoming customer interface cannot be parsed as valid, safe XML.
 */
public class InvalidXmlException extends InvalidInterfaceInputException {

    public InvalidXmlException(String message) {
        super(message);
    }

    public InvalidXmlException(String message, Throwable cause) {
        super(message, cause);
    }
}
