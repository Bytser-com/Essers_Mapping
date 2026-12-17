package be.pxl.services.runtime.processor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import be.pxl.services.runtime.domain.ActiveMappingPackage;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;
import be.pxl.services.runtime.exception.InvalidInterfaceInputException;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.UnsupportedInterfaceFormatException;
import be.pxl.services.runtime.mapping.InterfaceConverter;
import be.pxl.services.runtime.mapping.MappingPackageParser;
import be.pxl.services.runtime.mapping.XmlConversionEngine;
import be.pxl.services.runtime.mapping.model.DataType;
import be.pxl.services.runtime.mapping.model.MappingExpression.FieldExpression;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;
import be.pxl.services.runtime.storage.MappingPackageStorage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
class MappingInterfaceProcessorTest {

    @Mock
    private MappingPackageStorage mappingPackageStorage;

    @Mock
    private MappingPackageParser mappingPackageParser;

    @Mock
    private XmlConversionEngine xmlConversionEngine;

    @Mock
    private ConvertedInterfaceDispatcher convertedInterfaceDispatcher;

    private MappingInterfaceProcessor processor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        processor = new MappingInterfaceProcessor(
                mappingPackageStorage,
                mappingPackageParser,
                xmlConversionEngine,
                convertedInterfaceDispatcher);
    }

    @Test
    void process_fetchesActivePackageParsesConvertsAndDispatchesInOrder() {
        ClaimedInterface claimed = sampleClaimedInterface();
        byte[] inputXml = "<DELVRY03><CITY1>Hasselt</CITY1></DELVRY03>".getBytes(StandardCharsets.UTF_8);
        byte[] outputXml = "<SHP><CITY>Hasselt</CITY></SHP>".getBytes(StandardCharsets.UTF_8);
        JsonNode rawJson = objectMapper.readTree("{\"schema_version\":\"3.0\",\"mappings\":[]}");

        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon",
                "inbound",
                "3.0.0",
                ActiveMappingPackage.STATUS_ACTIVE,
                "2026-12-01T10:00:00Z",
                "analist_a",
                rawJson);
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                new MappingRule(
                        "1:1",
                        XmlPath.parse("/SHP/CITY"),
                        DataType.STRING,
                        new FieldExpression(XmlPath.parse("/DELVRY03/CITY1")))
        ));

        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(activePackage);
        when(mappingPackageParser.parse(rawJson)).thenReturn(definition);
        when(xmlConversionEngine.supports(claimed, "xml", definition)).thenReturn(true);
        when(xmlConversionEngine.convert(inputXml, definition)).thenReturn(outputXml);

        processor.process(claimed, inputXml);

        ArgumentCaptor<ConvertedInterface> captor = ArgumentCaptor.forClass(ConvertedInterface.class);
        InOrder order = inOrder(
                mappingPackageStorage,
                mappingPackageParser,
                xmlConversionEngine,
                convertedInterfaceDispatcher);
        order.verify(mappingPackageStorage).getActivePackage("nouryon", "inbound");
        order.verify(mappingPackageParser).parse(rawJson);
        order.verify(xmlConversionEngine).convert(inputXml, definition);
        order.verify(convertedInterfaceDispatcher).dispatch(captor.capture());

        ConvertedInterface dispatched = captor.getValue();
        assertThat(dispatched.source()).isEqualTo(claimed);
        assertThat(dispatched.packageVersion()).isEqualTo("3.0.0");
        assertThat(dispatched.convertedXml()).isEqualTo(outputXml);
    }

    @Test
    void process_rejectsNullClaimedInterfaceWithoutCallingDependencies() {
        byte[] inputXml = "<DELVRY03/>".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> processor.process(null, inputXml))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("claimedInterface");

        verifyNoInteractions(
                mappingPackageStorage,
                mappingPackageParser,
                xmlConversionEngine,
                convertedInterfaceDispatcher);
    }

    @Test
    void process_rejectsNullOrEmptyXmlPayloadWithInvalidXmlException() {
        ClaimedInterface claimed = sampleClaimedInterface();

        assertThatThrownBy(() -> processor.process(claimed, null))
                .isInstanceOf(InvalidXmlException.class)
                .hasMessageContaining("order-001.xml");
        assertThatThrownBy(() -> processor.process(claimed, new byte[0]))
                .isInstanceOf(InvalidXmlException.class)
                .hasMessageContaining("order-001.xml");

        verifyNoInteractions(
                mappingPackageStorage,
                mappingPackageParser,
                xmlConversionEngine,
                convertedInterfaceDispatcher);
    }

    @Test
    void process_rejectsNullActivePackageFromStorage() {
        ClaimedInterface claimed = sampleClaimedInterface();
        byte[] inputXml = "<DELVRY03/>".getBytes(StandardCharsets.UTF_8);
        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(null);

        assertThatThrownBy(() -> processor.process(claimed, inputXml))
                .isInstanceOf(InvalidMappingPackageException.class);

        verifyNoInteractions(mappingPackageParser, xmlConversionEngine, convertedInterfaceDispatcher);
    }

    @Test
    void process_propagatesParserExceptionWithoutDispatching() {
        ClaimedInterface claimed = sampleClaimedInterface();
        byte[] inputXml = "<DELVRY03/>".getBytes(StandardCharsets.UTF_8);
        JsonNode rawJson = objectMapper.readTree("{}");
        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon", "inbound", "1.0.0", ActiveMappingPackage.STATUS_ACTIVE,
                "2026-12-01T10:00:00Z", "analist_a", rawJson);

        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(activePackage);
        when(mappingPackageParser.parse(rawJson)).thenThrow(new InvalidMappingPackageException("bad package"));

        assertThatThrownBy(() -> processor.process(claimed, inputXml))
                .isInstanceOf(InvalidMappingPackageException.class)
                .hasMessage("bad package");

        verifyNoInteractions(xmlConversionEngine, convertedInterfaceDispatcher);
    }

    @Test
    void process_propagatesConversionExceptionWithoutDispatching() {
        ClaimedInterface claimed = sampleClaimedInterface();
        byte[] inputXml = "<BROKEN".getBytes(StandardCharsets.UTF_8);
        JsonNode rawJson = objectMapper.readTree("{\"schema_version\":\"3.0\",\"mappings\":[]}");
        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon", "inbound", "1.0.0", ActiveMappingPackage.STATUS_ACTIVE,
                "2026-12-01T10:00:00Z", "analist_a", rawJson);
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of());

        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(activePackage);
        when(mappingPackageParser.parse(rawJson)).thenReturn(definition);
        when(xmlConversionEngine.supports(claimed, "xml", definition)).thenReturn(true);
        when(xmlConversionEngine.convert(any(byte[].class), any(MappingPackageDefinition.class)))
                .thenThrow(new InvalidXmlException("Interface is geen geldige XML"));

        assertThatThrownBy(() -> processor.process(claimed, inputXml))
                .isInstanceOf(InvalidXmlException.class);

        verifyNoInteractions(convertedInterfaceDispatcher);
    }

    @Test
    void process_reusesCachedParsedDefinitionForSameActivePackageJsonInstance() {
        ClaimedInterface claimed = sampleClaimedInterface();
        byte[] inputXml = "<DELVRY03><CITY1>Hasselt</CITY1></DELVRY03>".getBytes(StandardCharsets.UTF_8);
        byte[] outputXml = "<SHP><CITY>Hasselt</CITY></SHP>".getBytes(StandardCharsets.UTF_8);
        JsonNode rawJson = objectMapper.readTree("{\"schema_version\":\"3.0\",\"mappings\":[]}");
        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon", "inbound", "3.0.0", ActiveMappingPackage.STATUS_ACTIVE,
                "2026-12-01T10:00:00Z", "analist_a", rawJson);
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of());

        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(activePackage);
        when(mappingPackageParser.parse(rawJson)).thenReturn(definition);
        when(xmlConversionEngine.supports(claimed, "xml", definition)).thenReturn(true);
        when(xmlConversionEngine.convert(inputXml, definition)).thenReturn(outputXml);

        processor.process(claimed, inputXml);
        processor.process(claimed, inputXml);

        verify(mappingPackageParser, times(1)).parse(rawJson);
        verify(xmlConversionEngine, times(2)).convert(inputXml, definition);
        verify(convertedInterfaceDispatcher, times(2)).dispatch(any(ConvertedInterface.class));
    }

    @Test
    void process_dispatchesToMatchingRegisteredConverterForNonXmlInputFormats() {
        InterfaceConverter ediConverter = mock(InterfaceConverter.class);
        MappingInterfaceProcessor multiFormatProcessor = new MappingInterfaceProcessor(
                mappingPackageStorage,
                mappingPackageParser,
                List.of(xmlConversionEngine, ediConverter),
                convertedInterfaceDispatcher);

        ClaimedInterface ediClaimed = new ClaimedInterface(
                "nouryon", "inbound", "order-001.edi", "/processing/nouryon/inbound/order-001.edi.processing");
        byte[] ediPayload = "UNB+UNOA:2+NOURYON+ESSERS'".getBytes(StandardCharsets.UTF_8);
        byte[] convertedXml = "<SHP><ORDER>1</ORDER></SHP>".getBytes(StandardCharsets.UTF_8);
        JsonNode rawJson = objectMapper.readTree("{\"schema_version\":\"3.0\",\"meta\":{\"input_format\":\"edi\"},\"mappings\":[]}");
        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon", "inbound", "3.0.0", ActiveMappingPackage.STATUS_ACTIVE,
                "2026-12-01T10:00:00Z", "analist_a", rawJson);
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", "edi", List.of());

        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(activePackage);
        when(mappingPackageParser.parse(rawJson)).thenReturn(definition);
        when(xmlConversionEngine.supports(ediClaimed, "unknown", definition)).thenReturn(false);
        when(ediConverter.supports(ediClaimed, "unknown", definition)).thenReturn(true);
        when(ediConverter.convert(ediPayload, definition)).thenReturn(convertedXml);

        multiFormatProcessor.process(ediClaimed, ediPayload);

        verify(ediConverter).convert(ediPayload, definition);
        verify(convertedInterfaceDispatcher).dispatch(new ConvertedInterface(ediClaimed, "3.0.0", convertedXml));
    }

    @Test
    void process_throwsUnsupportedInterfaceFormatExceptionWithMagicByteTypeWhenNoConverterMatches() {
        ClaimedInterface pdfClaimed = new ClaimedInterface(
                "nouryon", "inbound", "invoice.pdf", "/processing/nouryon/inbound/invoice.pdf.processing");
        byte[] pdfPayload = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);
        JsonNode rawJson = objectMapper.readTree("{\"schema_version\":\"3.0\",\"mappings\":[]}");
        ActiveMappingPackage activePackage = new ActiveMappingPackage(
                "nouryon", "inbound", "3.0.0", ActiveMappingPackage.STATUS_ACTIVE,
                "2026-12-01T10:00:00Z", "analist_a", rawJson);
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of());

        when(mappingPackageStorage.getActivePackage("nouryon", "inbound")).thenReturn(activePackage);
        when(mappingPackageParser.parse(rawJson)).thenReturn(definition);
        when(xmlConversionEngine.supports(pdfClaimed, "pdf", definition)).thenReturn(false);

        assertThatThrownBy(() -> processor.process(pdfClaimed, pdfPayload))
                .isInstanceOf(UnsupportedInterfaceFormatException.class)
                .hasMessageContaining("invoice.pdf")
                .hasMessageContaining("detectedType=pdf");

        verifyNoInteractions(convertedInterfaceDispatcher);
    }

    @Test
    void process_rejectsEmptyNonXmlPayloadWithGenericInvalidInterfaceInputException() {
        ClaimedInterface ediClaimed = new ClaimedInterface(
                "nouryon", "inbound", "order-001.edi", "/processing/nouryon/inbound/order-001.edi.processing");
        byte[] emptyPayload = new byte[0];

        assertThatThrownBy(() -> processor.process(ediClaimed, emptyPayload))
                .isInstanceOf(InvalidInterfaceInputException.class)
                .isNotInstanceOf(InvalidXmlException.class)
                .hasMessageContaining("order-001.edi");
    }

    @Test
    void constructor_rejectsEmptyConverterList() {
        List<InterfaceConverter> noConverters = List.of();
        assertThatThrownBy(() -> new MappingInterfaceProcessor(
                mappingPackageStorage, mappingPackageParser, noConverters, convertedInterfaceDispatcher))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ClaimedInterface sampleClaimedInterface() {
        return new ClaimedInterface(
                "nouryon",
                "inbound",
                "order-001.xml",
                "/nouryon/inbound/processing/order-001.xml");
    }
}
