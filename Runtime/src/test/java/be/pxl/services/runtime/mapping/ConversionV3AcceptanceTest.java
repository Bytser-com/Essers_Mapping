package be.pxl.services.runtime.mapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.XmlConversionException;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Black-box acceptance tests for User Story IT2627T06-152 verifying the real
 * {@code docs/conversion-v3.json} specification, missing-path resilience, nested
 * repetitions, namespaces, XML attributes, legacy v1.0 compatibility, and error handling.
 */
class ConversionV3AcceptanceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final MappingPackageParser parser = new MappingPackageParser();
    private final XmlConversionEngine engine = new XmlConversionEngine();

    @Test
    @DisplayName("Acceptance 1: Real conversion-v3.json converts multi-address and multi-line DELVRY03 XML")
    void realConversionV3ConvertsMultiAddressAndMultiLineDelvry03() throws Exception {
        JsonNode conversionV3 = loadRealConversionV3Json();

        String sourceXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>0080045678</VBELN>
                      <E1ADRM1>
                        <STREET1>Kempische Steenweg 12</STREET1>
                        <HOUSE_SUPL>Bus A</HOUSE_SUPL>
                        <CITY1>Hasselt</CITY1>
                        <POSTL_COD1>3500</POSTL_COD1>
                        <TELF1>+3211000001</TELF1>
                        <TELF2>+3211999999</TELF2>
                        <E_MAIL>ignored1@nouryon.example</E_MAIL>
                        <PARTNER_ID>CUST001</PARTNER_ID>
                        <PARTNER_Q>WE</PARTNER_Q>
                        <REGION>LIMBURG-UNMAPPED</REGION>
                      </E1ADRM1>
                      <E1ADRM1>
                        <STREET1>Havenlaan 88</STREET1>
                        <CITY1>Antwerp</CITY1>
                        <POSTL_COD1>2000</POSTL_COD1>
                        <TELF2>+3230000002</TELF2>
                        <E_MAIL>ignored2@nouryon.example</E_MAIL>
                        <REGION>ANTWERP-UNMAPPED</REGION>
                      </E1ADRM1>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>50</DOZEN_AANWEZIG>
                        <DOZEN_WEG>12</DOZEN_WEG>
                        <DOZEN_BINNEN>7</DOZEN_BINNEN>
                        <NTGEW>10.5</NTGEW>
                        <BRGEW>99.9</BRGEW>
                        <CEONAME>CEO-LINE1-UNMAPPED</CEONAME>
                        <E1EDL26>
                          <UMVKZ>2</UMVKZ>
                        </E1EDL26>
                      </E1EDL24>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>20</DOZEN_AANWEZIG>
                        <DOZEN_BINNEN>5</DOZEN_BINNEN>
                        <BRGEW>4.5</BRGEW>
                        <CEONAME>CEO-LINE2-UNMAPPED</CEONAME>
                        <E1EDL26>
                          <UMVKZ>3</UMVKZ>
                        </E1EDL26>
                      </E1EDL24>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>8</DOZEN_AANWEZIG>
                        <DOZEN_WEG>3</DOZEN_WEG>
                        <CEONAME>CEO-LINE3-UNMAPPED</CEONAME>
                      </E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        byte[] outputBytes = engine.convert(utf8(sourceXml), conversionV3);
        String outputXml = new String(outputBytes, StandardCharsets.UTF_8);
        assertThat(outputXml).startsWith("<?xml");

        Document doc = parseOutputDom(outputBytes);
        Element root = doc.getDocumentElement();
        assertThat(root.getTagName()).isEqualTo("SHP_OBDLV_SAVE_REPLICA05");

        List<Element> idocs = directChildren(root, "IDOC");
        assertThat(idocs).hasSize(1);
        List<Element> replicas = directChildren(idocs.get(0), "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(replicas).hasSize(1);
        Element replica = replicas.get(0);

        // 2x E1BPADR1
        List<Element> addresses = directChildren(replica, "E1BPADR1");
        assertThat(addresses).hasSize(2);

        Element addr1 = addresses.get(0);
        assertThat(singleChildText(addr1, "CITY")).isEqualTo("Hasselt");
        assertThat(singleChildText(addr1, "COUNTRY")).isEqualTo("BE");
        assertThat(singleChildText(addr1, "STREET")).isEqualTo("Kempische Steenweg 12 Bus A,Hasselt 3500");
        assertThat(singleChildText(addr1, "TEL1_NUMBER")).isEqualTo("+3211000001");
        assertThat(singleChildText(addr1, "ADDR_NO")).isEqualTo("ID-CUST001_NOURYON");

        Element addr2 = addresses.get(1);
        assertThat(singleChildText(addr2, "CITY")).isEqualTo("Antwerp");
        assertThat(singleChildText(addr2, "COUNTRY")).isEqualTo("BE");
        assertThat(singleChildText(addr2, "STREET")).isEqualTo("Havenlaan 88 Antwerp 2000");
        assertThat(singleChildText(addr2, "TEL1_NUMBER")).isEqualTo("+3230000002");
        assertThat(singleChildText(addr2, "ADDR_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        // 2x E1BPDLVPARTNER matching ADDR_NO
        List<Element> partners = directChildren(replica, "E1BPDLVPARTNER");
        assertThat(partners).hasSize(2);
        assertThat(singleChildText(partners.get(0), "PARTNER_NO")).isEqualTo("ID-CUST001_NOURYON");
        assertThat(singleChildText(partners.get(1), "PARTNER_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        // 1:N DELIV_NUMB in all 3 target segments
        assertThat(singleChildText(singleChild(replica, "E1BPDLVHDUNITM"), "DELIV_NUMB")).isEqualTo("0080045678");
        assertThat(singleChildText(singleChild(replica, "E1BPDLVITEMRPO"), "DELIV_NUMB")).isEqualTo("0080045678");
        Element header = singleChild(replica, "E1BPOBDLVHDR");
        assertThat(singleChildText(header, "DELIV_NUMB")).isEqualTo("0080045678");

        // 0:1 constants in E1BPOBDLVHDR
        assertThat(singleChildText(header, "EMPLOYEES")).isEqualTo("10");
        assertThat(singleChildText(header, "TEMPERATURE")).isEqualTo("7.5");

        // 3x E1BPOBDLVITEM with exact DLV_QTY_STOCK and NET_WEIGHT_CALC
        List<Element> items = directChildren(replica, "E1BPOBDLVITEM");
        assertThat(items).hasSize(3);

        assertThat(singleChildText(items.get(0), "DLV_QTY_STOCK")).isEqualTo("45");
        assertThat(singleChildText(items.get(0), "NET_WEIGHT_CALC")).isEqualTo("22.25");

        assertThat(singleChildText(items.get(1), "DLV_QTY_STOCK")).isEqualTo("25");
        assertThat(singleChildText(items.get(1), "NET_WEIGHT_CALC")).isEqualTo("14.75");

        assertThat(singleChildText(items.get(2), "DLV_QTY_STOCK")).isEqualTo("5");
        assertThat(singleChildText(items.get(2), "NET_WEIGHT_CALC")).isEqualTo("1.25");

        // 1:0 fields REGION and CEONAME must NOT appear anywhere in output XML
        assertThat(doc.getElementsByTagName("REGION").getLength()).isZero();
        assertThat(doc.getElementsByTagName("CEONAME").getLength()).isZero();
        assertThat(outputXml)
                .doesNotContain("REGION")
                .doesNotContain("CEONAME")
                .doesNotContain("LIMBURG-UNMAPPED")
                .doesNotContain("ANTWERP-UNMAPPED")
                .doesNotContain("CEO-LINE");
    }

    @Test
    @DisplayName("Acceptance 2 (Fit Criterion 3): Missing source paths never crash and yield empty fields, intact constants, and zero-filled formulas")
    void missingSourcePathsProduceValidXmlWithoutCrash() throws Exception {
        JsonNode conversionV3 = loadRealConversionV3Json();
        byte[] minimalXml = utf8("<DELVRY03><IDOC/></DELVRY03>");

        byte[] outputBytes = engine.convert(minimalXml, conversionV3);
        Document doc = parseOutputDom(outputBytes);

        Element root = doc.getDocumentElement();
        assertThat(root.getTagName()).isEqualTo("SHP_OBDLV_SAVE_REPLICA05");
        Element replica = singleChild(singleChild(root, "IDOC"), "E1SHP_OBDLV_SAVE_REPLICA");

        // 1:1, CONCAT, and COND produce empty elements; 0:1 constants retain their values
        Element addr = singleChild(replica, "E1BPADR1");
        assertThat(singleChildText(addr, "CITY")).isEmpty();
        assertThat(singleChildText(addr, "COUNTRY")).isEqualTo("BE");
        assertThat(singleChildText(addr, "STREET")).isEmpty();
        assertThat(singleChildText(addr, "TEL1_NUMBER")).isEmpty();
        assertThat(singleChildText(addr, "ADDR_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        Element partner = singleChild(replica, "E1BPDLVPARTNER");
        assertThat(singleChildText(partner, "PARTNER_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        // 1:N missing fields produce empty elements in all 3 segments; constants stay intact
        assertThat(singleChildText(singleChild(replica, "E1BPDLVHDUNITM"), "DELIV_NUMB")).isEmpty();
        assertThat(singleChildText(singleChild(replica, "E1BPDLVITEMRPO"), "DELIV_NUMB")).isEmpty();
        Element header = singleChild(replica, "E1BPOBDLVHDR");
        assertThat(singleChildText(header, "DELIV_NUMB")).isEmpty();
        assertThat(singleChildText(header, "EMPLOYEES")).isEqualTo("10");
        assertThat(singleChildText(header, "TEMPERATURE")).isEqualTo("7.5");

        // FORM targets evaluate cleanly with missing vars treated as 0
        Element item = singleChild(replica, "E1BPOBDLVITEM");
        assertThat(singleChildText(item, "DLV_QTY_STOCK")).isEqualTo("0");
        assertThat(singleChildText(item, "NET_WEIGHT_CALC")).isEqualTo("1.25");
    }

    @Test
    @DisplayName("Acceptance 3a: Nested repetitions across 2x IDOC with varying segment counts and namespaced XML")
    void nestedRepetitionsAcrossMultipleNamespacedIdocsWithDifferentCounts() throws Exception {
        JsonNode conversionV3 = loadRealConversionV3Json();

        String namespacedMultiIdocXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <ns0:DELVRY03 xmlns:ns0="urn:sap">
                  <ns0:IDOC BEGIN="1">
                    <ns0:E1EDL20 SEGMENT="1">
                      <ns0:VBELN>DEL-100</ns0:VBELN>
                      <ns0:E1ADRM1>
                        <ns0:STREET1>Main 1</ns0:STREET1>
                        <ns0:CITY1>Hasselt</ns0:CITY1>
                        <ns0:POSTL_COD1>3500</ns0:POSTL_COD1>
                        <ns0:PARTNER_ID>P100</ns0:PARTNER_ID>
                      </ns0:E1ADRM1>
                      <ns0:E1ADRM1>
                        <ns0:STREET1>Side 2</ns0:STREET1>
                        <ns0:HOUSE_SUPL>B</ns0:HOUSE_SUPL>
                        <ns0:CITY1>Genk</ns0:CITY1>
                        <ns0:POSTL_COD1>3600</ns0:POSTL_COD1>
                        <ns0:PARTNER_Q>AG</ns0:PARTNER_Q>
                      </ns0:E1ADRM1>
                      <ns0:E1EDL24>
                        <ns0:DOZEN_AANWEZIG>10</ns0:DOZEN_AANWEZIG>
                        <ns0:DOZEN_WEG>2</ns0:DOZEN_WEG>
                        <ns0:DOZEN_BINNEN>1</ns0:DOZEN_BINNEN>
                        <ns0:NTGEW>5</ns0:NTGEW>
                        <ns0:E1EDL26><ns0:UMVKZ>2</ns0:UMVKZ></ns0:E1EDL26>
                      </ns0:E1EDL24>
                      <ns0:E1EDL24>
                        <ns0:DOZEN_AANWEZIG>30</ns0:DOZEN_AANWEZIG>
                        <ns0:DOZEN_WEG>5</ns0:DOZEN_WEG>
                        <ns0:NTGEW>8</ns0:NTGEW>
                        <ns0:E1EDL26><ns0:UMVKZ>1.5</ns0:UMVKZ></ns0:E1EDL26>
                      </ns0:E1EDL24>
                      <ns0:E1EDL24>
                        <ns0:DOZEN_AANWEZIG>4</ns0:DOZEN_AANWEZIG>
                        <ns0:BRGEW>2</ns0:BRGEW>
                        <ns0:E1EDL26><ns0:UMVKZ>4</ns0:UMVKZ></ns0:E1EDL26>
                      </ns0:E1EDL24>
                    </ns0:E1EDL20>
                  </ns0:IDOC>
                  <ns0:IDOC BEGIN="2">
                    <ns0:E1EDL20 SEGMENT="1">
                      <ns0:VBELN>DEL-200</ns0:VBELN>
                      <ns0:E1ADRM1>
                        <ns0:STREET1>Stationstraat 9</ns0:STREET1>
                        <ns0:CITY1>Leuven</ns0:CITY1>
                        <ns0:POSTL_COD1>3000</ns0:POSTL_COD1>
                        <ns0:E_MAIL>dispatch@leuven.example</ns0:E_MAIL>
                      </ns0:E1ADRM1>
                      <ns0:E1EDL24>
                        <ns0:DOZEN_AANWEZIG>100</ns0:DOZEN_AANWEZIG>
                        <ns0:DOZEN_WEG>40</ns0:DOZEN_WEG>
                        <ns0:DOZEN_BINNEN>10</ns0:DOZEN_BINNEN>
                        <ns0:NTGEW>20</ns0:NTGEW>
                        <ns0:E1EDL26><ns0:UMVKZ>0.5</ns0:UMVKZ></ns0:E1EDL26>
                      </ns0:E1EDL24>
                      <ns0:E1EDL24>
                        <ns0:DOZEN_AANWEZIG>15</ns0:DOZEN_AANWEZIG>
                        <ns0:DOZEN_BINNEN>5</ns0:DOZEN_BINNEN>
                      </ns0:E1EDL24>
                    </ns0:E1EDL20>
                  </ns0:IDOC>
                </ns0:DELVRY03>
                """;

        Document doc = parseOutputDom(engine.convert(utf8(namespacedMultiIdocXml), conversionV3));
        List<Element> idocs = directChildren(doc.getDocumentElement(), "IDOC");
        assertThat(idocs).hasSize(2);

        // First IDOC: 2 addresses, 3 items
        Element replica1 = singleChild(idocs.get(0), "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(singleChildText(singleChild(replica1, "E1BPOBDLVHDR"), "DELIV_NUMB")).isEqualTo("DEL-100");
        assertThat(singleChildText(singleChild(replica1, "E1BPDLVHDUNITM"), "DELIV_NUMB")).isEqualTo("DEL-100");
        assertThat(singleChildText(singleChild(replica1, "E1BPDLVITEMRPO"), "DELIV_NUMB")).isEqualTo("DEL-100");

        List<Element> addrList1 = directChildren(replica1, "E1BPADR1");
        assertThat(addrList1).hasSize(2);
        assertThat(singleChildText(addrList1.get(0), "CITY")).isEqualTo("Hasselt");
        assertThat(singleChildText(addrList1.get(0), "ADDR_NO")).isEqualTo("ID-P100_NOURYON");
        assertThat(singleChildText(addrList1.get(1), "CITY")).isEqualTo("Genk");
        assertThat(singleChildText(addrList1.get(1), "STREET")).isEqualTo("Side 2 B,Genk 3600");
        assertThat(singleChildText(addrList1.get(1), "ADDR_NO")).isEqualTo("ID-AG_NOURYON");

        List<Element> items1 = directChildren(replica1, "E1BPOBDLVITEM");
        assertThat(items1).hasSize(3);
        assertThat(items1.stream().map(el -> singleChildText(el, "DLV_QTY_STOCK")).toList())
                .containsExactly("9", "25", "4");
        assertThat(items1.stream().map(el -> singleChildText(el, "NET_WEIGHT_CALC")).toList())
                .containsExactly("11.25", "13.25", "9.25");

        // Second IDOC: 1 address, 2 items
        Element replica2 = singleChild(idocs.get(1), "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(singleChildText(singleChild(replica2, "E1BPOBDLVHDR"), "DELIV_NUMB")).isEqualTo("DEL-200");
        assertThat(singleChildText(singleChild(replica2, "E1BPDLVHDUNITM"), "DELIV_NUMB")).isEqualTo("DEL-200");
        assertThat(singleChildText(singleChild(replica2, "E1BPDLVITEMRPO"), "DELIV_NUMB")).isEqualTo("DEL-200");

        List<Element> addrList2 = directChildren(replica2, "E1BPADR1");
        assertThat(addrList2).hasSize(1);
        assertThat(singleChildText(addrList2.get(0), "CITY")).isEqualTo("Leuven");
        assertThat(singleChildText(addrList2.get(0), "TEL1_NUMBER")).isEqualTo("dispatch@leuven.example");
        assertThat(singleChildText(addrList2.get(0), "ADDR_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        List<Element> items2 = directChildren(replica2, "E1BPOBDLVITEM");
        assertThat(items2).hasSize(2);
        assertThat(items2.stream().map(el -> singleChildText(el, "DLV_QTY_STOCK")).toList())
                .containsExactly("70", "20");
        assertThat(items2.stream().map(el -> singleChildText(el, "NET_WEIGHT_CALC")).toList())
                .containsExactly("11.25", "1.25");
    }

    @Test
    @DisplayName("Acceptance 3b: Namespaced XML with @BEGIN and @SEGMENT attribute mappings across nested repetitions")
    void namespacedXmlWithAttributeMappingsAcrossNestedRepetitions() throws Exception {
        ObjectNode augmentedV3 = (ObjectNode) loadRealConversionV3Json().deepCopy();
        ArrayNode mappings = (ArrayNode) augmentedV3.get("mappings");
        mappings.add(fieldMappingRule(
                "/SHP_OBDLV_SAVE_REPLICA05/IDOC/@BEGIN",
                "/DELVRY03/IDOC/@BEGIN"));
        mappings.add(fieldMappingRule(
                "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/@SEGMENT",
                "/DELVRY03/IDOC/E1EDL20/@SEGMENT"));
        mappings.add(fieldMappingRule(
                "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/@SEGMENT",
                "/DELVRY03/IDOC/E1EDL20/E1ADRM1/@SEGMENT"));

        String namespacedXml = """
                <ns0:DELVRY03 xmlns:ns0="urn:sap">
                  <ns0:IDOC BEGIN="1">
                    <ns0:E1EDL20 ns0:SEGMENT="SEG-HDR-1">
                      <ns0:VBELN>DEL-A</ns0:VBELN>
                      <ns0:E1ADRM1 SEGMENT="SEG-ADR-1A"><ns0:CITY1>Hasselt</ns0:CITY1></ns0:E1ADRM1>
                      <ns0:E1ADRM1 ns0:SEGMENT="SEG-ADR-1B"><ns0:CITY1>Genk</ns0:CITY1></ns0:E1ADRM1>
                    </ns0:E1EDL20>
                  </ns0:IDOC>
                  <ns0:IDOC BEGIN="2">
                    <ns0:E1EDL20 SEGMENT="SEG-HDR-2">
                      <ns0:VBELN>DEL-B</ns0:VBELN>
                      <ns0:E1ADRM1 SEGMENT="SEG-ADR-2A"><ns0:CITY1>Bruges</ns0:CITY1></ns0:E1ADRM1>
                    </ns0:E1EDL20>
                  </ns0:IDOC>
                </ns0:DELVRY03>
                """;

        Document doc = parseOutputDom(engine.convert(utf8(namespacedXml), augmentedV3));
        List<Element> idocs = directChildren(doc.getDocumentElement(), "IDOC");
        assertThat(idocs).hasSize(2);

        assertThat(idocs.get(0).getAttribute("BEGIN")).isEqualTo("1");
        Element replica1 = singleChild(idocs.get(0), "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(replica1.getAttribute("SEGMENT")).isEqualTo("SEG-HDR-1");
        List<Element> addr1 = directChildren(replica1, "E1BPADR1");
        assertThat(addr1).hasSize(2);
        assertThat(addr1.get(0).getAttribute("SEGMENT")).isEqualTo("SEG-ADR-1A");
        assertThat(singleChildText(addr1.get(0), "CITY")).isEqualTo("Hasselt");
        assertThat(addr1.get(1).getAttribute("SEGMENT")).isEqualTo("SEG-ADR-1B");
        assertThat(singleChildText(addr1.get(1), "CITY")).isEqualTo("Genk");

        assertThat(idocs.get(1).getAttribute("BEGIN")).isEqualTo("2");
        Element replica2 = singleChild(idocs.get(1), "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(replica2.getAttribute("SEGMENT")).isEqualTo("SEG-HDR-2");
        List<Element> addr2 = directChildren(replica2, "E1BPADR1");
        assertThat(addr2).hasSize(1);
        assertThat(addr2.get(0).getAttribute("SEGMENT")).isEqualTo("SEG-ADR-2A");
        assertThat(singleChildText(addr2.get(0), "CITY")).isEqualTo("Bruges");
    }

    @Test
    @DisplayName("Acceptance 4: Legacy schema_version 1.0 compatibility (source_path/target_path, @attributes, null source_path)")
    void legacySchemaVersion1CompatibilityMatchesSeedFormat() throws Exception {
        String legacyV1Json = """
                {
                  "schema_version": "1.0",
                  "meta": {
                    "client_name": "nouryon",
                    "package_version": "1.0.0",
                    "package_type": "inbound",
                    "date_created": "2024-06-19T12:00:00Z",
                    "user_created": "analist_a",
                    "description": "Legacy v1.0 mapping matching Scripts/seed.py"
                  },
                  "mappings": [
                    {"source_path": "/DELVRY03/IDOC/@BEGIN", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/@BEGIN"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/@SEGMENT"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/@SEGMENT"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/PARTNER_ID", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/ADDR_NO"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/CITY"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/COUNTRY1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/COUNTRY"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/E1ADRE1/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/@SEGMENT"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/COUNTRY1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/COUNTRYISO"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/E_MAIL", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/E_MAIL"},
                    {"source_path": null, "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/NAME_3"},
                    {"source_path": null, "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/TEL1_NUMBER"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/@SEGMENT"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/NTANF", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/TIMESTAMP_UTC"},
                    {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/QUALF", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/TIMETYPE"}
                  ]
                }
                """;

        JsonNode legacyNode = objectMapper.readTree(legacyV1Json);
        MappingPackageDefinition definition = parser.parse(legacyNode);
        assertThat(definition.schemaVersion()).isEqualTo("1.0");
        assertThat(definition.rules()).hasSize(14);

        String sourceXml = """
                <DELVRY03>
                  <IDOC BEGIN="1">
                    <E1EDL20 SEGMENT="1">
                      <E1ADRM1 SEGMENT="10">
                        <PARTNER_ID>P-001</PARTNER_ID>
                        <CITY1>Hasselt</CITY1>
                        <COUNTRY1>BE</COUNTRY1>
                        <E_MAIL>orders@essers.example</E_MAIL>
                        <E1ADRE1 SEGMENT="100"/>
                      </E1ADRM1>
                      <E1ADRM1 SEGMENT="20">
                        <PARTNER_ID>P-002</PARTNER_ID>
                        <CITY1>Genk</CITY1>
                        <COUNTRY1>NL</COUNTRY1>
                        <E_MAIL>depot@essers.example</E_MAIL>
                        <E1ADRE1 SEGMENT="200"/>
                      </E1ADRM1>
                      <E1EDT13 SEGMENT="30">
                        <NTANF>20261201</NTANF>
                        <QUALF>006</QUALF>
                      </E1EDT13>
                      <E1EDT13 SEGMENT="31">
                        <NTANF>20261205</NTANF>
                        <QUALF>007</QUALF>
                      </E1EDT13>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;

        Document doc = parseOutputDom(engine.convert(utf8(sourceXml), definition));
        Element idoc = singleChild(doc.getDocumentElement(), "IDOC");
        assertThat(idoc.getAttribute("BEGIN")).isEqualTo("1");

        Element replica = singleChild(idoc, "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(replica.getAttribute("SEGMENT")).isEqualTo("1");

        List<Element> addresses = directChildren(replica, "E1BPADR1");
        assertThat(addresses).hasSize(2);

        Element addr1 = addresses.get(0);
        assertThat(addr1.getAttribute("SEGMENT")).isEqualTo("10");
        assertThat(singleChildText(addr1, "ADDR_NO")).isEqualTo("P-001");
        assertThat(singleChildText(addr1, "CITY")).isEqualTo("Hasselt");
        assertThat(singleChildText(addr1, "COUNTRY")).isEqualTo("BE");
        assertThat(singleChildText(addr1, "NAME_3")).isEmpty();
        assertThat(singleChildText(addr1, "TEL1_NUMBER")).isEmpty();

        Element addr1Sub = singleChild(addr1, "E1BPADR11");
        assertThat(addr1Sub.getAttribute("SEGMENT")).isEqualTo("100");
        assertThat(singleChildText(addr1Sub, "COUNTRYISO")).isEqualTo("BE");
        assertThat(singleChildText(addr1Sub, "E_MAIL")).isEqualTo("orders@essers.example");

        Element addr2 = addresses.get(1);
        assertThat(addr2.getAttribute("SEGMENT")).isEqualTo("20");
        assertThat(singleChildText(addr2, "ADDR_NO")).isEqualTo("P-002");
        assertThat(singleChildText(addr2, "CITY")).isEqualTo("Genk");
        assertThat(singleChildText(addr2, "COUNTRY")).isEqualTo("NL");
        assertThat(singleChildText(addr2, "NAME_3")).isEmpty();
        assertThat(singleChildText(addr2, "TEL1_NUMBER")).isEmpty();

        List<Element> deadlines = directChildren(replica, "E1BPDLVDEADLN");
        assertThat(deadlines).hasSize(2);
        assertThat(deadlines.get(0).getAttribute("SEGMENT")).isEqualTo("30");
        assertThat(singleChildText(deadlines.get(0), "TIMESTAMP_UTC")).isEqualTo("20261201");
        assertThat(singleChildText(deadlines.get(0), "TIMETYPE")).isEqualTo("006");
        assertThat(deadlines.get(1).getAttribute("SEGMENT")).isEqualTo("31");
        assertThat(singleChildText(deadlines.get(1), "TIMESTAMP_UTC")).isEqualTo("20261205");
        assertThat(singleChildText(deadlines.get(1), "TIMETYPE")).isEqualTo("007");
    }

    @Test
    @DisplayName("Acceptance 5: Malformed XML, XXE DOCTYPE, division by zero, and non-numeric formula values throw typed exceptions")
    void errorHandlingRejectsMalformedXxeDivisionByZeroAndNonNumericFormulaValues() throws Exception {
        JsonNode conversionV3 = loadRealConversionV3Json();

        // Malformed XML -> InvalidXmlException
        byte[] malformedXml = utf8("<DELVRY03><IDOC><E1EDL20><VBELN>123</IDOC></DELVRY03>");
        assertThatThrownBy(() -> engine.convert(malformedXml, conversionV3))
                .isInstanceOf(InvalidXmlException.class);

        // XXE DOCTYPE -> InvalidXmlException
        byte[] xxeXml = utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE delvry [
                  <!ENTITY secret SYSTEM "file:///etc/passwd">
                ]>
                <DELVRY03><IDOC><E1EDL20><VBELN>&secret;</VBELN></E1EDL20></IDOC></DELVRY03>
                """);
        assertThatThrownBy(() -> engine.convert(xxeXml, conversionV3))
                .isInstanceOf(InvalidXmlException.class);

        // Division by zero (both explicit 0 and missing variable defaulting to 0) -> XmlConversionException
        JsonNode divisionPackage = objectMapper.readTree("""
                {
                  "schema_version": "3.0",
                  "mappings": [
                    {
                      "mapping_type": "FORM",
                      "target_path": "/SHP/ITEM/UNIT_WEIGHT",
                      "data_type": "F",
                      "expression": {
                        "type": "formula",
                        "formula": "Total / Count",
                        "data_type": "F",
                        "variables": {
                          "Total": { "type": "field", "path": "/DELVRY03/TOTAL" },
                          "Count": { "type": "field", "path": "/DELVRY03/COUNT" }
                        }
                      }
                    }
                  ]
                }
                """);
        byte[] explicitZeroDivisor = utf8("<DELVRY03><TOTAL>100</TOTAL><COUNT>0</COUNT></DELVRY03>");
        assertThatThrownBy(() -> engine.convert(explicitZeroDivisor, divisionPackage))
                .isInstanceOf(XmlConversionException.class)
                .hasMessageContaining("Division by zero");

        byte[] missingZeroDivisor = utf8("<DELVRY03><TOTAL>100</TOTAL></DELVRY03>");
        assertThatThrownBy(() -> engine.convert(missingZeroDivisor, divisionPackage))
                .isInstanceOf(XmlConversionException.class)
                .hasMessageContaining("Division by zero");

        // Non-numeric formula value against real conversion-v3.json -> XmlConversionException
        byte[] nonNumericXml = utf8("""
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>TWELVE</DOZEN_AANWEZIG>
                      </E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """);
        assertThatThrownBy(() -> engine.convert(nonNumericXml, conversionV3))
                .isInstanceOf(XmlConversionException.class)
                .hasMessageContaining("non-numeric");
    }

    private JsonNode loadRealConversionV3Json() throws IOException {
        try (var stream = ConversionV3AcceptanceTest.class.getResourceAsStream("/conversion-v3.json")) {
            if (stream != null) {
                return objectMapper.readTree(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        Path path = resolveConversionV3Path();
        return objectMapper.readTree(Files.readString(path, StandardCharsets.UTF_8));
    }

    static Path resolveConversionV3Path() {
        Path fromRuntimeDir = Path.of("..", "docs", "conversion-v3.json");
        if (Files.isRegularFile(fromRuntimeDir)) {
            return fromRuntimeDir;
        }
        Path fromRepoRoot = Path.of("docs", "conversion-v3.json");
        assertThat(Files.isRegularFile(fromRepoRoot))
                .as("Real docs/conversion-v3.json must exist either at ../docs/conversion-v3.json or docs/conversion-v3.json")
                .isTrue();
        return fromRepoRoot;
    }

    private ObjectNode fieldMappingRule(String targetPath, String sourcePath) {
        ObjectNode rule = objectMapper.createObjectNode();
        rule.put("mapping_type", "1:1");
        rule.put("target_path", targetPath);
        rule.put("data_type", "S");
        ObjectNode expression = objectMapper.createObjectNode();
        expression.put("type", "field");
        expression.put("path", sourcePath);
        rule.set("expression", expression);
        return rule;
    }

    /**
     * Independent black-box DOM parser (does not reuse production XmlDocumentSupport).
     */
    private static Document parseOutputDom(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setNamespaceAware(true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xmlBytes));
    }

    private static List<Element> directChildren(Element parent, String tagName) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element && tagName.equals(element.getTagName())) {
                result.add(element);
            }
        }
        return result;
    }

    private static Element singleChild(Element parent, String tagName) {
        List<Element> matches = directChildren(parent, tagName);
        assertThat(matches)
                .as("Expected exactly 1 <%s> child under <%s>", tagName, parent.getTagName())
                .hasSize(1);
        return matches.get(0);
    }

    private static String singleChildText(Element parent, String tagName) {
        String text = singleChild(parent, tagName).getTextContent();
        return text == null ? "" : text.trim();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
