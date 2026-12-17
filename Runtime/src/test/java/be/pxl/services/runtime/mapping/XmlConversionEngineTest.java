package be.pxl.services.runtime.mapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.mapping.model.DataType;
import be.pxl.services.runtime.mapping.model.MappingExpression.ConcatExpression;
import be.pxl.services.runtime.mapping.model.MappingExpression.ConcatPart;
import be.pxl.services.runtime.mapping.model.MappingExpression.ConstantExpression;
import be.pxl.services.runtime.mapping.model.MappingExpression.FallbackCandidate;
import be.pxl.services.runtime.mapping.model.MappingExpression.FallbackExpression;
import be.pxl.services.runtime.mapping.model.MappingExpression.FieldExpression;
import be.pxl.services.runtime.mapping.model.MappingExpression.FormulaExpression;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import be.pxl.services.runtime.mapping.model.MappingRule;
import be.pxl.services.runtime.mapping.model.XmlPath;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class XmlConversionEngineTest {

    private final XmlDocumentSupport xmlSupport = new XmlDocumentSupport();
    private final XmlConversionEngine engine = new XmlConversionEngine();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void convert_mapsOneToOneConstantsAndOneToManyInDeterministicOrder() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>0080012345</VBELN>
                      <E1ADRM1>
                        <CITY1>  Hasselt  </CITY1>
                      </E1ADRM1>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/IDOC/E1SHP/E1BPADR1/CITY", "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1"),
                constRule("/SHP/IDOC/E1SHP/E1BPADR1/COUNTRY", "BE", DataType.STRING),
                constRule("/SHP/IDOC/E1SHP/E1BPOBDLVHDR/EMPLOYEES", "10", DataType.INTEGER),
                constRule("/SHP/IDOC/E1SHP/E1BPOBDLVHDR/TEMPERATURE", "7.5", DataType.FLOAT),
                fieldRule("/SHP/IDOC/E1SHP/E1BPOBDLVHDR/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/SHP/IDOC/E1SHP/E1BPDLVHDUNITM/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN")
        ));

        byte[] outputBytes = engine.convert(utf8(sourceXml), definition);
        String outputXml = new String(outputBytes, StandardCharsets.UTF_8);
        assertThat(outputXml).startsWith("<?xml");

        Document targetDoc = xmlSupport.parseXml(outputBytes);
        assertThat(xmlSupport.localName(targetDoc.getDocumentElement())).isEqualTo("SHP");
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPADR1", "CITY"))
                .containsExactly("Hasselt");
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPADR1", "COUNTRY"))
                .containsExactly("BE");
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPOBDLVHDR", "EMPLOYEES"))
                .containsExactly("10");
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPOBDLVHDR", "TEMPERATURE"))
                .containsExactly("7.5");
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPOBDLVHDR", "DELIV_NUMB"))
                .containsExactly("0080012345");
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPDLVHDUNITM", "DELIV_NUMB"))
                .containsExactly("0080012345");
    }

    @Test
    void convert_repeatsSiblingContainerSegmentsAndPreservesConstantsInsideEachGroup() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>DEL-99</VBELN>
                      <E1ADRM1><CITY1>Hasselt</CITY1></E1ADRM1>
                      <E1ADRM1><CITY1>Genk</CITY1></E1ADRM1>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>10</DOZEN_AANWEZIG>
                        <E1EDL26><UMVKZ>2</UMVKZ></E1EDL26>
                      </E1EDL24>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>20</DOZEN_AANWEZIG>
                        <E1EDL26><UMVKZ>3</UMVKZ></E1EDL26>
                      </E1EDL24>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>30</DOZEN_AANWEZIG>
                        <E1EDL26><UMVKZ>4</UMVKZ></E1EDL26>
                      </E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/IDOC/E1SHP/E1BPOBDLVHDR/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/SHP/IDOC/E1SHP/E1BPADR1/CITY", "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1"),
                constRule("/SHP/IDOC/E1SHP/E1BPADR1/COUNTRY", "BE", DataType.STRING),
                fieldRule("/SHP/IDOC/E1SHP/E1BPOBDLVITEM/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/SHP/IDOC/E1SHP/E1BPOBDLVITEM/QTY", "/DELVRY03/IDOC/E1EDL20/E1EDL24/DOZEN_AANWEZIG"),
                fieldRule("/SHP/IDOC/E1SHP/E1BPOBDLVITEM/FACTOR", "/DELVRY03/IDOC/E1EDL20/E1EDL24/E1EDL26/UMVKZ")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        assertThat(elements(targetDoc, "SHP", "IDOC")).hasSize(1);
        assertThat(elements(targetDoc, "SHP", "IDOC", "E1SHP")).hasSize(1);
        assertThat(elements(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPOBDLVHDR")).hasSize(1);

        List<Element> addresses = elements(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPADR1");
        assertThat(addresses).hasSize(2);
        assertAddress(addresses.get(0), "Hasselt", "BE");
        assertAddress(addresses.get(1), "Genk", "BE");

        List<Element> items = elements(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPOBDLVITEM");
        assertThat(items).hasSize(3);
        assertItem(items.get(0), "DEL-99", "10", "2");
        assertItem(items.get(1), "DEL-99", "20", "3");
        assertItem(items.get(2), "DEL-99", "30", "4");
    }

    private void assertAddress(Element address, String expectedCity, String expectedCountry) {
        assertThat(childText(address, "CITY")).isEqualTo(expectedCity);
        assertThat(childText(address, "COUNTRY")).isEqualTo(expectedCountry);
    }

    private void assertItem(Element item, String expectedDeliv, String expectedQty, String expectedFactor) {
        assertThat(childText(item, "DELIV_NUMB")).isEqualTo(expectedDeliv);
        assertThat(childText(item, "QTY")).isEqualTo(expectedQty);
        assertThat(childText(item, "FACTOR")).isEqualTo(expectedFactor);
    }

    @Test
    void convert_handlesNestedMultiLevelRepetitionsForMultipleIdocs() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>DOC-1</VBELN>
                      <E1ADRM1><CITY1>Hasselt</CITY1></E1ADRM1>
                      <E1ADRM1><CITY1>Antwerp</CITY1></E1ADRM1>
                    </E1EDL20>
                  </IDOC>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>DOC-2</VBELN>
                      <E1ADRM1><CITY1>Ghent</CITY1></E1ADRM1>
                      <E1ADRM1><CITY1>Bruges</CITY1></E1ADRM1>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/IDOC/E1SHP/E1BPOBDLVHDR/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/SHP/IDOC/E1SHP/E1BPADR1/CITY", "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        List<Element> idocs = elements(targetDoc, "SHP", "IDOC");
        assertThat(idocs).hasSize(2);

        List<Element> firstCities = xmlSupport.findElements(idocs.get(0), List.of("E1SHP", "E1BPADR1", "CITY"));
        List<Element> secondCities = xmlSupport.findElements(idocs.get(1), List.of("E1SHP", "E1BPADR1", "CITY"));
        assertThat(firstCities.stream().map(e -> e.getTextContent().trim()).toList())
                .containsExactly("Hasselt", "Antwerp");
        assertThat(secondCities.stream().map(e -> e.getTextContent().trim()).toList())
                .containsExactly("Ghent", "Bruges");

        assertThat(xmlSupport.findElements(idocs.get(0), List.of("E1SHP", "E1BPOBDLVHDR", "DELIV_NUMB"))
                .get(0).getTextContent().trim()).isEqualTo("DOC-1");
        assertThat(xmlSupport.findElements(idocs.get(1), List.of("E1SHP", "E1BPOBDLVHDR", "DELIV_NUMB"))
                .get(0).getTextContent().trim()).isEqualTo("DOC-2");
    }

    @Test
    void convert_singleChildWrapperChainRepeatsLowestContainerOnly() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <E1ADRM1><CITY1>Hasselt</CITY1></E1ADRM1>
                      <E1ADRM1><CITY1>Leuven</CITY1></E1ADRM1>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/IDOC/E1SHP/E1BPADR1/CITY", "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        assertThat(elements(targetDoc, "SHP", "IDOC")).hasSize(1);
        assertThat(elements(targetDoc, "SHP", "IDOC", "E1SHP")).hasSize(1);
        assertThat(texts(targetDoc, "SHP", "IDOC", "E1SHP", "E1BPADR1", "CITY"))
                .containsExactly("Hasselt", "Leuven");
    }

    @Test
    void convert_handlesRepeatingLeafElementInsideSingleParent() {
        String sourceXml = """
                <DELVRY03>
                  <NOTES>
                    <NOTE>Fragile</NOTE>
                    <NOTE>Keep dry</NOTE>
                  </NOTES>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/REMARKS/LINE", "/DELVRY03/NOTES/NOTE")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        assertThat(elements(targetDoc, "SHP", "REMARKS")).hasSize(1);
        assertThat(texts(targetDoc, "SHP", "REMARKS", "LINE"))
                .containsExactly("Fragile", "Keep dry");
    }

    @Test
    void convert_supportsNamespacesAndXmlAttributes() {
        String sourceXml = """
                <ns:DELVRY03 xmlns:ns="http://essers.com/edi/delvry">
                  <ns:IDOC BEGIN="1">
                    <ns:E1EDL20 ns:SEGMENT="E2EDL20">
                      <ns:CITY1>Genk</ns:CITY1>
                    </ns:E1EDL20>
                  </ns:IDOC>
                </ns:DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/IDOC/@BEGIN", "/DELVRY03/IDOC/@BEGIN"),
                fieldRule("/SHP/IDOC/HEADER/@SEG", "/DELVRY03/IDOC/E1EDL20/@SEGMENT"),
                fieldRule("/SHP/IDOC/HEADER/@MISSING_ATTR", "/DELVRY03/IDOC/E1EDL20/@DOES_NOT_EXIST"),
                fieldRule("/SHP/IDOC/HEADER/CITY", "/DELVRY03/IDOC/E1EDL20/CITY1")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        Element idoc = elements(targetDoc, "SHP", "IDOC").get(0);
        assertThat(idoc.getAttribute("BEGIN")).isEqualTo("1");

        Element header = elements(targetDoc, "SHP", "IDOC", "HEADER").get(0);
        assertThat(header.getAttribute("SEG")).isEqualTo("E2EDL20");
        assertThat(header.hasAttribute("MISSING_ATTR")).isTrue();
        assertThat(header.getAttribute("MISSING_ATTR")).isEmpty();
        assertThat(childText(header, "CITY")).isEqualTo("Genk");
    }

    @Test
    void convert_producesEmptyTargetFieldsWhenSourcePathsAreMissing() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>0080012345</VBELN>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/IDOC/HDR/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/SHP/IDOC/ADR/CITY", "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1"),
                fieldRule("/SHP/IDOC/ADR/OTHER_ROOT", "/COMPLETELY_DIFFERENT/FIELD")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        assertThat(texts(targetDoc, "SHP", "IDOC", "HDR", "DELIV_NUMB")).containsExactly("0080012345");
        assertThat(elements(targetDoc, "SHP", "IDOC", "ADR", "CITY")).hasSize(1);
        assertThat(texts(targetDoc, "SHP", "IDOC", "ADR", "CITY")).containsExactly("");
        assertThat(elements(targetDoc, "SHP", "IDOC", "ADR", "OTHER_ROOT")).hasSize(1);
        assertThat(texts(targetDoc, "SHP", "IDOC", "ADR", "OTHER_ROOT")).containsExactly("");
    }

    @Test
    void convert_evaluatesConcatFallbackFormulaAndJsonOverloadEndToEnd() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <E1ADRM1>
                        <STREET1>Kempische Steenweg</STREET1>
                        <HOUSE_SUPL>12</HOUSE_SUPL>
                        <TELF2>+3211223344</TELF2>
                      </E1ADRM1>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>10</DOZEN_AANWEZIG>
                        <DOZEN_WEG>3</DOZEN_WEG>
                        <DOZEN_BINNEN>5</DOZEN_BINNEN>
                      </E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                new MappingRule(
                        "CONCAT",
                        XmlPath.parse("/SHP/ADDR/STREET"),
                        DataType.STRING,
                        new ConcatExpression(List.of(
                                new ConcatPart(1, " ", new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/STREET1"))),
                                new ConcatPart(2, "", new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/HOUSE_SUPL")))
                        ))),
                new MappingRule(
                        "COND",
                        XmlPath.parse("/SHP/ADDR/PHONE"),
                        DataType.STRING,
                        new FallbackExpression(List.of(
                                new FallbackCandidate(1, new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/TELF1"))),
                                new FallbackCandidate(2, new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1ADRM1/TELF2")))
                        ))),
                new MappingRule(
                        "FORM",
                        XmlPath.parse("/SHP/ITEM/STOCK"),
                        DataType.INTEGER,
                        new FormulaExpression(
                                "DozenAanwezig - DozenWeg + DozenBinnen",
                                DataType.INTEGER,
                                Map.of(
                                        "DozenAanwezig", new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/DOZEN_AANWEZIG")),
                                        "DozenWeg", new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/DOZEN_WEG")),
                                        "DozenBinnen", new FieldExpression(XmlPath.parse("/DELVRY03/IDOC/E1EDL20/E1EDL24/DOZEN_BINNEN"))
                                )))
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));
        assertThat(texts(targetDoc, "SHP", "ADDR", "STREET")).containsExactly("Kempische Steenweg 12");
        assertThat(texts(targetDoc, "SHP", "ADDR", "PHONE")).containsExactly("+3211223344");
        assertThat(texts(targetDoc, "SHP", "ITEM", "STOCK")).containsExactly("12");

        String mappingJson = """
                {
                  "schema_version": "3.0",
                  "mappings": [
                    {
                      "mapping_type": "1:1",
                      "target_path": "/SHP/ADDR/STREET",
                      "data_type": "S",
                      "expression": { "type": "field", "path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/STREET1" }
                    },
                    {
                      "mapping_type": "1:0",
                      "target_path": null,
                      "data_type": null,
                      "expression": { "type": "field", "path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/HOUSE_SUPL" }
                    }
                  ]
                }
                """;
        JsonNode jsonNode = objectMapper.readTree(mappingJson);
        Document jsonTargetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), jsonNode));
        assertThat(texts(jsonTargetDoc, "SHP", "ADDR", "STREET")).containsExactly("Kempische Steenweg");
    }

    @Test
    void convert_rejectsEmptyMalformedAndXxeXmlPayloads() {
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/CITY", "/DELVRY03/CITY1")
        ));

        byte[] emptyPayload = new byte[0];
        byte[] malformedXml = utf8("<DELVRY03><CITY1>Unclosed</DELVRY03>");
        assertThatThrownBy(() -> engine.convert(null, definition))
                .isInstanceOf(InvalidXmlException.class);
        assertThatThrownBy(() -> engine.convert(emptyPayload, definition))
                .isInstanceOf(InvalidXmlException.class);
        assertThatThrownBy(() -> engine.convert(malformedXml, definition))
                .isInstanceOf(InvalidXmlException.class);

        byte[] xxeXml = utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <DELVRY03><CITY1>&xxe;</CITY1></DELVRY03>
                """);
        assertThatThrownBy(() -> engine.convert(xxeXml, definition))
                .isInstanceOf(InvalidXmlException.class);
    }

    @Test
    void convert_rejectsNullEmptyOrConflictingRootMappingDefinitions() {
        byte[] source = utf8("<DELVRY03><CITY1>Hasselt</CITY1></DELVRY03>");

        assertThatThrownBy(() -> engine.convert(source, (MappingPackageDefinition) null))
                .isInstanceOf(InvalidMappingPackageException.class);

        MappingPackageDefinition empty = new MappingPackageDefinition("3.0", List.of());
        assertThatThrownBy(() -> engine.convert(source, empty))
                .isInstanceOf(InvalidMappingPackageException.class);

        MappingPackageDefinition conflictingRoots = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/ROOT_A/CITY", "/DELVRY03/CITY1"),
                fieldRule("/ROOT_B/CITY", "/DELVRY03/CITY1")
        ));
        assertThatThrownBy(() -> engine.convert(source, conflictingRoots))
                .isInstanceOf(InvalidMappingPackageException.class);
    }

    @Test
    void supports_matchesExplicitInputFormatOrMagicByteDetectedType() {
        ClaimedInterface xmlFile = new ClaimedInterface("nouryon", "inbound", "order.XML", "/processing/order.XML");
        ClaimedInterface txtFile = new ClaimedInterface("nouryon", "inbound", "order.txt", "/processing/order.txt");
        ClaimedInterface pdfFile = new ClaimedInterface("nouryon", "inbound", "invoice.pdf", "/processing/invoice.pdf");
        MappingPackageDefinition autoPkg = new MappingPackageDefinition("3.0", List.of());
        MappingPackageDefinition xmlPkg = new MappingPackageDefinition("3.0", "xml", List.of());
        MappingPackageDefinition ediPkg = new MappingPackageDefinition("3.0", "edi", List.of());

        assertThat(engine.format()).isEqualTo("xml");
        assertThat(engine.supports(txtFile, "xml", autoPkg)).isTrue();
        assertThat(engine.supports(xmlFile, "unknown", autoPkg)).isTrue();
        assertThat(engine.supports(pdfFile, "pdf", autoPkg)).isFalse();
        assertThat(engine.supports(xmlFile, "pdf", autoPkg)).isFalse();
        assertThat(engine.supports(txtFile, "unknown", xmlPkg)).isTrue();
        assertThat(engine.supports(xmlFile, "xml", ediPkg)).isFalse();
    }

    @Test
    void convert_isThreadSafeAcrossConcurrentCalls() throws Exception {
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/SHP/CITY", "/DELVRY03/CITY1")
        ));

        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Callable<String>> tasks = List.of("Hasselt", "Genk", "Leuven", "Antwerp", "Ghent", "Bruges")
                    .stream()
                    .<Callable<String>>map(city -> () -> {
                        byte[] xml = utf8("<DELVRY03><CITY1>" + city + "</CITY1></DELVRY03>");
                        Document out = xmlSupport.parseXml(engine.convert(xml, definition));
                        return texts(out, "SHP", "CITY").get(0);
                    })
                    .toList();

            List<Future<String>> futures = executor.invokeAll(tasks);
            List<String> results = futures.stream().map(XmlConversionEngineTest::getUnchecked).toList();
            assertThat(results).containsExactly("Hasselt", "Genk", "Leuven", "Antwerp", "Ghent", "Bruges");
        }
    }

    @Test
    void convert_doesNotDuplicateWrapperWhenChildUnderRepeatingParentIsSingleton() {
        String sourceXml = """
                <IN>
                  <ORDER><HEADER><ID>1</ID></HEADER></ORDER>
                  <ORDER><HEADER><ID>2</ID></HEADER></ORDER>
                </IN>
                """;
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/OUT/ORDERS/ORDER_ROW/ORDER_ID", "/IN/ORDER/HEADER/ID")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        assertThat(elements(targetDoc, "OUT", "ORDERS")).hasSize(1);
        assertThat(elements(targetDoc, "OUT", "ORDERS", "ORDER_ROW")).hasSize(2);
        assertThat(texts(targetDoc, "OUT", "ORDERS", "ORDER_ROW", "ORDER_ID")).containsExactly("1", "2");
    }

    @Test
    void convert_preservesAttributesAndExpressionsOnRepeatingLeafElements() {
        String sourceXml = """
                <IN xmlns:code="http://example.com/code">
                  <TAG code="A">Alpha</TAG>
                  <TAG code="B">Beta</TAG>
                  <NOTE>First</NOTE>
                  <NOTE>Second</NOTE>
                </IN>
                """;
        MappingRule concatNote = new MappingRule(
                "CONCAT",
                XmlPath.parse("/OUT/NOTES/NOTE"),
                DataType.STRING,
                new ConcatExpression(List.of(
                        new ConcatPart(1, ": ", new ConstantExpression("Note", DataType.STRING)),
                        new ConcatPart(2, "", new FieldExpression(XmlPath.parse("/IN/NOTE")))
                )));
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/OUT/TAG", "/IN/TAG"),
                fieldRule("/OUT/TAG/@code", "/IN/TAG/@code"),
                fieldRule("/OUT/CODE_ONLY/@code", "/IN/TAG/@code"),
                concatNote
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        List<Element> tags = elements(targetDoc, "OUT", "TAG");
        assertThat(tags).hasSize(2);
        assertThat(tags.get(0).getTextContent()).isEqualTo("Alpha");
        assertThat(tags.get(0).getAttribute("code")).isEqualTo("A");
        assertThat(tags.get(1).getTextContent()).isEqualTo("Beta");
        assertThat(tags.get(1).getAttribute("code")).isEqualTo("B");

        List<Element> codeOnly = elements(targetDoc, "OUT", "CODE_ONLY");
        assertThat(codeOnly).hasSize(2);
        assertThat(codeOnly.get(0).getAttribute("code")).isEqualTo("A");
        assertThat(codeOnly.get(1).getAttribute("code")).isEqualTo("B");

        assertThat(texts(targetDoc, "OUT", "NOTES", "NOTE"))
                .containsExactly("Note: First", "Note: Second");
    }

    @Test
    void convert_repeatsWrapperWhenChildMixesSingletonHeaderAndRepeatingPaths() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <EDI_DC40><DOCNUM>DOC-99</DOCNUM></EDI_DC40>
                    <E1EDL20>
                      <VBELN>100</VBELN>
                      <E1EDL24><LFIMG>10</LFIMG></E1EDL24>
                      <E1EDL24><LFIMG>20</LFIMG></E1EDL24>
                    </E1EDL20>
                    <E1EDL20>
                      <VBELN>200</VBELN>
                      <E1EDL24><LFIMG>30</LFIMG></E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/OUT/DELIVERY/HEADER/DOC_NUM", "/DELVRY03/IDOC/EDI_DC40/DOCNUM"),
                fieldRule("/OUT/DELIVERY/HEADER/DELIV_NUMB", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/OUT/DELIVERY/ITEM/QTY", "/DELVRY03/IDOC/E1EDL20/E1EDL24/LFIMG")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        List<Element> deliveries = elements(targetDoc, "OUT", "DELIVERY");
        assertThat(deliveries).hasSize(2);
        assertThat(xmlSupport.findElements(deliveries.get(0), List.of("HEADER", "DOC_NUM")).get(0).getTextContent())
                .isEqualTo("DOC-99");
        assertThat(xmlSupport.findElements(deliveries.get(0), List.of("HEADER", "DELIV_NUMB")).get(0).getTextContent())
                .isEqualTo("100");
        assertThat(xmlSupport.findElements(deliveries.get(0), List.of("ITEM", "QTY"))
                .stream().map(Element::getTextContent).toList()).containsExactly("10", "20");
        assertThat(xmlSupport.findElements(deliveries.get(1), List.of("HEADER", "DELIV_NUMB")).get(0).getTextContent())
                .isEqualTo("200");
        assertThat(xmlSupport.findElements(deliveries.get(1), List.of("ITEM", "QTY"))
                .stream().map(Element::getTextContent).toList()).containsExactly("30");
    }

    @Test
    void convert_flattensNestedRepeatingDeliveriesAndPreservesParentScope() {
        String sourceXml = """
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>100</VBELN>
                      <E1EDL24><MATNR>SKU-1</MATNR></E1EDL24>
                      <E1EDL24><MATNR>SKU-2</MATNR></E1EDL24>
                    </E1EDL20>
                    <E1EDL20>
                      <VBELN>200</VBELN>
                      <E1EDL24><MATNR>SKU-3</MATNR></E1EDL24>
                      <E1EDL24><MATNR>SKU-4</MATNR></E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;
        MappingPackageDefinition definition = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/OUT/ITEM/DELIV", "/DELVRY03/IDOC/E1EDL20/VBELN"),
                fieldRule("/OUT/ITEM/SKU", "/DELVRY03/IDOC/E1EDL20/E1EDL24/MATNR")
        ));

        Document targetDoc = xmlSupport.parseXml(engine.convert(utf8(sourceXml), definition));

        List<Element> items = elements(targetDoc, "OUT", "ITEM");
        assertThat(items).hasSize(4);
        assertThat(items.stream().map(el -> childText(el, "DELIV")).toList())
                .containsExactly("100", "100", "200", "200");
        assertThat(items.stream().map(el -> childText(el, "SKU")).toList())
                .containsExactly("SKU-1", "SKU-2", "SKU-3", "SKU-4");
    }

    @Test
    void convert_ignoresXmlnsDeclarationsAndRejectsExtremeScientificFormulaInput() {
        String xmlnsXml = "<ns:IN xmlns:ns=\"http://example.com/ns\" xmlns:id=\"http://example.com/id\">"
                + "<ns:ITEM xmlns:id=\"http://example.com/id\"/></ns:IN>";
        MappingPackageDefinition attrDef = new MappingPackageDefinition("3.0", List.of(
                fieldRule("/OUT/ID", "/IN/ITEM/@id")
        ));
        Document attrOut = xmlSupport.parseXml(engine.convert(utf8(xmlnsXml), attrDef));
        assertThat(texts(attrOut, "OUT", "ID")).containsExactly("");

        String dosXml = "<IN><QTY>1e99999999</QTY></IN>";
        MappingPackageDefinition formulaDef = new MappingPackageDefinition("3.0", List.of(
                new MappingRule(
                        "FORM",
                        XmlPath.parse("/OUT/QTY"),
                        DataType.FLOAT,
                        new FormulaExpression("Q + 1", DataType.FLOAT,
                                Map.of("Q", new FieldExpression(XmlPath.parse("/IN/QTY")))))
        ));
        assertThatThrownBy(() -> engine.convert(utf8(dosXml), formulaDef))
                .isInstanceOf(be.pxl.services.runtime.exception.XmlConversionException.class);
    }

    private static MappingRule fieldRule(String targetPath, String sourcePath) {
        return new MappingRule(
                "1:1",
                XmlPath.parse(targetPath),
                DataType.STRING,
                new FieldExpression(XmlPath.parse(sourcePath)));
    }

    private static MappingRule constRule(String targetPath, String value, DataType dataType) {
        return new MappingRule(
                "0:1",
                XmlPath.parse(targetPath),
                dataType,
                new ConstantExpression(value, dataType));
    }

    private List<Element> elements(Document document, String... absoluteSegments) {
        if (document == null || document.getDocumentElement() == null || absoluteSegments.length == 0) {
            return List.of();
        }
        Element root = document.getDocumentElement();
        if (!absoluteSegments[0].equals(xmlSupport.localName(root))) {
            return List.of();
        }
        return xmlSupport.findElements(root, List.of(absoluteSegments).subList(1, absoluteSegments.length));
    }

    private List<String> texts(Document document, String... absoluteSegments) {
        return elements(document, absoluteSegments).stream()
                .map(el -> xmlSupport.readValue(el, Optional.empty()).orElse(""))
                .toList();
    }

    private String childText(Element parent, String childName) {
        List<Element> found = xmlSupport.findElements(parent, List.of(childName));
        assertThat(found).hasSize(1);
        return xmlSupport.readValue(found.get(0), Optional.empty()).orElse("");
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String getUnchecked(Future<String> future) {
        try {
            return future.get();
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }
}
