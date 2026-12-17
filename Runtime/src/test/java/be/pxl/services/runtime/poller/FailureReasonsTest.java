package be.pxl.services.runtime.poller;

import java.io.IOException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import be.pxl.services.runtime.exception.InterfaceConversionException;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.InvalidInterfaceInputException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.UnsupportedInterfaceFormatException;
import be.pxl.services.runtime.exception.XmlConversionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailureReasonsTest {

    private static String describe(Throwable failure) {
        return FailureReasons.classify(failure).reason();
    }

    @Test
    @DisplayName("TC-154-01 an interface that is not valid XML gets a readable reason")
    void invalidXmlGetsReadableReason() {
        String reason = describe(new InvalidXmlException("Interface XML contains no root element"));

        assertEquals("Interface is geen geldige XML (Interface XML contains no root element)", reason);
    }

    @Test
    @DisplayName("TC-154-01 the sentence is not repeated when the message already starts with it")
    void invalidXmlSentenceIsNotRepeated() {
        String reason = describe(
                new InvalidXmlException("Interface is geen geldige XML: Premature end of file."));

        assertEquals("Interface is geen geldige XML: Premature end of file.", reason);
    }

    @Test
    @DisplayName("TC-154-02 a mapping package that cannot be read gets a readable reason")
    void invalidMappingPackageGetsReadableReason() {
        String reason = describe(
                new InvalidMappingPackageException("Mapping package must contain a 'mappings' array"));

        assertEquals("Mapping package kan niet ingelezen worden (Mapping package must contain a 'mappings' array)",
                reason);
    }

    @Test
    @DisplayName("TC-154-02 a missing active mapping package gets a readable reason")
    void missingMappingPackageGetsReadableReason() {
        String reason = describe(
                new MappingPackageNotFoundException("No outbound mapping package found for customer 'nouryon'"));

        assertEquals("Geen actief mapping package voor deze klant en dit type "
                + "(No outbound mapping package found for customer 'nouryon')", reason);
    }

    @Test
    @DisplayName("TC-154-03 an error during the conversion gets a readable reason")
    void conversionErrorGetsReadableReason() {
        String reason = describe(new XmlConversionException("Division by zero in formula: A/B"));

        assertEquals("Fout tijdens de conversie (Division by zero in formula: A/B)", reason);
    }

    @Test
    @DisplayName("an interface that is too large gets a readable reason")
    void tooLargeInterfaceGetsReadableReason() {
        String reason = describe(new InterfacePayloadTooLargeException("Exceeds 25MB limit"));

        assertEquals("Interface is te groot om te verwerken (Exceeds 25MB limit)", reason);
    }

    @Test
    @DisplayName("a known failure without message gets only the readable sentence")
    void knownFailureWithoutMessageGetsOnlySentence() {
        assertEquals("Fout tijdens de conversie", describe(new XmlConversionException("  ")));
    }

    @Test
    @DisplayName("a wrapped known failure is still recognised")
    void wrappedKnownFailureIsRecognised() {
        RuntimeException wrapped = new RuntimeException("worker failed",
                new InvalidXmlException("Interface XML contains no root element"));

        assertEquals("Interface is geen geldige XML (Interface XML contains no root element)",
                describe(wrapped));
    }

    @Test
    @DisplayName("an unexpected failure only shows its type, never its internal message")
    void unexpectedFailureDoesNotLeakMessage() {
        String reason = describe(
                new IllegalStateException("connect to sftp-shared:2222 as shareduser failed at /Packages"));

        assertEquals("Onverwachte fout bij het verwerken (IllegalStateException)", reason);
        assertFalse(reason.contains("shareduser"));
        assertFalse(reason.contains("/Packages"));
    }

    @Test
    @DisplayName("an unexpected cause inside an unexpected failure is not copied either")
    void unexpectedCauseIsNotCopied() {
        String reason = describe(new RuntimeException("outer", new IOException("secret path /etc/x")));

        assertEquals("Onverwachte fout bij het verwerken (RuntimeException)", reason);
    }

    @Test
    @DisplayName("a failure whose cause points to itself does not loop forever")
    void causeCycleStops() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);

        assertEquals("Onverwachte fout bij het verwerken (RuntimeException)", describe(first));
    }

    @Test
    @DisplayName("no failure at all still gives a reason")
    void nullFailureGivesReason() {
        assertEquals(FailureReasons.UNEXPECTED_ERROR, describe(null));
    }

    @Test
    @DisplayName("line breaks and control characters cannot add extra lines to the error note")
    void detailIsSingleLine() {
        String reason = describe(
                new XmlConversionException("bad value\nreason=forged\r\ncustomer=other\u0000end"));

        assertEquals("Fout tijdens de conversie (bad value reason=forged customer=other end)", reason);
        assertFalse(reason.contains("\n"));
        assertFalse(reason.contains("\r"));
    }

    @Test
    @DisplayName("Unicode line separators, C1 controls and bidi overrides cannot fake a line or reorder text")
    void unicodeLineBreaksAndBidiAreRemoved() {
        char lineSep = (char) 0x2028;
        char paraSep = (char) 0x2029;
        char nextLine = (char) 0x0085;
        char bidiOverride = (char) 0x202E;
        char zeroWidth = (char) 0x200B;

        String raw = "bad" + lineSep + "reason=forged" + paraSep
                + "x" + nextLine + "y" + bidiOverride + "z" + zeroWidth + "end";
        String reason = describe(new XmlConversionException(raw));

        assertEquals("Fout tijdens de conversie (bad reason=forged x y z end)", reason);
        for (char unsafe : new char[] {lineSep, paraSep, nextLine, bidiOverride, zeroWidth}) {
            assertFalse(reason.indexOf(unsafe) >= 0, "unsafe character U+" + Integer.toHexString(unsafe));
        }
    }

    @Test
    @DisplayName("a huge message is cut before it is cleaned and still ends with ...")
    void hugeMessageIsCutEarly() {
        String detail = FailureReasons.cleanDetail(" ".repeat(2_000_000) + "end");

        assertEquals("...", detail);
    }

    @Test
    @DisplayName("a long message made mostly of spaces is still marked as shortened")
    void cutMessageWithManySpacesIsMarked() {
        String detail = FailureReasons.cleanDetail("start" + " ".repeat(5000) + "end");

        assertEquals("start...", detail);
    }

    @Test
    @DisplayName("a very long message is shortened")
    void longDetailIsShortened() {
        String reason = describe(new XmlConversionException("x".repeat(5000)));

        String detail = reason.substring("Fout tijdens de conversie (".length(), reason.length() - 1);
        assertEquals(FailureReasons.MAX_DETAIL_LENGTH, detail.length());
        assertTrue(detail.endsWith("..."));
    }

    @Test
    @DisplayName("shortening does not cut a two-character symbol in half")
    void shorteningKeepsSurrogatePairs() {
        String message = "a".repeat(FailureReasons.MAX_DETAIL_LENGTH - 4) + "😀" + "b".repeat(50);

        String detail = FailureReasons.cleanDetail(message);

        assertTrue(detail.endsWith("..."));
        assertFalse(Character.isHighSurrogate(detail.charAt(detail.length() - 4)));
    }

    @Test
    @DisplayName("classify assigns stable codes and distinguishes expected business rejections from unexpected bugs")
    void classifyAssignsCodesAndExpectedFlag() {
        FailureReasons.FailureClassification xml = FailureReasons.classify(new InvalidXmlException("Premature EOF"));
        assertEquals(FailureReasons.CODE_INVALID_XML, xml.code());
        assertTrue(xml.expectedBusinessFailure());

        FailureReasons.FailureClassification missing = FailureReasons.classify(new MappingPackageNotFoundException("none"));
        assertEquals(FailureReasons.CODE_MAPPING_PACKAGE_NOT_FOUND, missing.code());
        assertTrue(missing.expectedBusinessFailure());

        FailureReasons.FailureClassification invalidPkg = FailureReasons.classify(new InvalidMappingPackageException("bad"));
        assertEquals(FailureReasons.CODE_INVALID_MAPPING_PACKAGE, invalidPkg.code());
        assertTrue(invalidPkg.expectedBusinessFailure());

        FailureReasons.FailureClassification conv = FailureReasons.classify(new XmlConversionException("div/0"));
        assertEquals(FailureReasons.CODE_XML_CONVERSION_ERROR, conv.code());
        assertTrue(conv.expectedBusinessFailure());

        FailureReasons.FailureClassification tooBig = FailureReasons.classify(new InterfacePayloadTooLargeException("25MB"));
        assertEquals(FailureReasons.CODE_PAYLOAD_TOO_LARGE, tooBig.code());
        assertTrue(tooBig.expectedBusinessFailure());

        FailureReasons.FailureClassification bug = FailureReasons.classify(new NullPointerException("boom"));
        assertEquals(FailureReasons.CODE_UNEXPECTED_ERROR, bug.code());
        assertFalse(bug.expectedBusinessFailure());

        FailureReasons.FailureClassification nullErr = FailureReasons.classify(null);
        assertEquals(FailureReasons.CODE_UNEXPECTED_ERROR, nullErr.code());
        assertFalse(nullErr.expectedBusinessFailure());
    }

    @Test
    @DisplayName("generic input, unsupported format and conversion exceptions classify as expected failures for non-XML formats")
    void genericFormatExceptionsClassifyAsExpectedBusinessFailures() {
        FailureReasons.FailureClassification unsupported = FailureReasons.classify(
                new UnsupportedInterfaceFormatException("No converter for order.edi"));
        assertEquals(FailureReasons.CODE_UNSUPPORTED_INPUT_FORMAT, unsupported.code());
        assertTrue(unsupported.expectedBusinessFailure());
        assertEquals("Bestandsformaat van de interface wordt niet ondersteund (No converter for order.edi)",
                unsupported.reason());

        FailureReasons.FailureClassification invalidInput = FailureReasons.classify(
                new InvalidInterfaceInputException("Missing UNB interchange header"));
        assertEquals(FailureReasons.CODE_INVALID_INPUT, invalidInput.code());
        assertTrue(invalidInput.expectedBusinessFailure());
        assertEquals("Interface kan niet ingelezen worden (Missing UNB interchange header)",
                invalidInput.reason());

        FailureReasons.FailureClassification conversion = FailureReasons.classify(
                new InterfaceConversionException("Missing required EDIFACT segment NAD"));
        assertEquals(FailureReasons.CODE_CONVERSION_ERROR, conversion.code());
        assertTrue(conversion.expectedBusinessFailure());
        assertEquals("Fout tijdens de conversie (Missing required EDIFACT segment NAD)",
                conversion.reason());
    }

    @Test
    @DisplayName("sanitizeLogValue strips newlines and replaces double quotes so logfmt stays single-line")
    void sanitizeLogValueKeepsSingleLineAndEscapesQuotes() {
        String sanitized = FailureReasons.sanitizeLogValue("Invalid \"tag\"\nforged=true");

        assertEquals("Invalid 'tag' forged=true", sanitized);
        assertFalse(sanitized.contains("\""));
        assertFalse(sanitized.contains("\n"));
    }
}
