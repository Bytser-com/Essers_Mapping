package be.pxl.services.runtime.exception;

/**
 * Thrown when no registered {@code InterfaceConverter} supports the incoming customer
 * interface format or mapping package input format.
 */
public class UnsupportedInterfaceFormatException extends InvalidInterfaceInputException {

    public UnsupportedInterfaceFormatException(String message) {
        super(message);
    }

    public UnsupportedInterfaceFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
