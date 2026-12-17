package be.pxl.services.runtime.exception;

/**
 * Thrown when an error occurs while evaluating mapping rules or building the target XML document.
 */
public class XmlConversionException extends InterfaceConversionException {

    public XmlConversionException(String message) {
        super(message);
    }

    public XmlConversionException(String message, Throwable cause) {
        super(message, cause);
    }
}
