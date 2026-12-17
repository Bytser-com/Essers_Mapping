package be.pxl.services.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import app.getxray.xray.junit.customjunitxml.annotations.XrayTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.context.annotation.Primary;
import org.springframework.integration.file.remote.session.CachingSessionFactory;
import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.config.RuntimeSftpProperties;
import be.pxl.services.runtime.config.SharedSftpProperties;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.RuntimeStorageException;
import be.pxl.services.runtime.mapping.ExpressionEvaluator;
import be.pxl.services.runtime.mapping.FormulaEvaluator;
import be.pxl.services.runtime.mapping.MappingPackageParser;
import be.pxl.services.runtime.mapping.XmlConversionEngine;
import be.pxl.services.runtime.mapping.XmlDocumentSupport;
import be.pxl.services.runtime.metrics.RuntimeMetrics;
import be.pxl.services.runtime.poller.InterfacePoller;
import be.pxl.services.runtime.processor.ConvertedInterfaceDispatcher;
import be.pxl.services.runtime.processor.InterfaceProcessor;
import be.pxl.services.runtime.processor.LoggingConvertedInterfaceDispatcher;
import be.pxl.services.runtime.processor.MappingInterfaceProcessor;
import be.pxl.services.runtime.processor.MappingPackageInterfaceProcessor;
import be.pxl.services.runtime.processor.SftpConvertedInterfaceDispatcher;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;
import be.pxl.services.runtime.storage.SftpMappingPackageStorage;
import be.pxl.services.runtime.storage.SftpRuntimeInterfaceStorage;
import tools.jackson.databind.ObjectMapper;

/**
 * End-to-end integration test exercising the full Runtime conversion pipeline across two
 * real embedded Apache MINA SSHD servers ({@code sftp-shared} and {@code sftp-runtime}),
 * plus Spring Boot bean wiring verification for primary and {@code @Fallback} beans.
 */
class RuntimeConversionPipelineIT {

    private static final String SHARED_SFTP_USER = "shared-it-user";
    private static final String RUNTIME_SFTP_USER = "runtime-it-user";

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        Exception firstFailure = null;
        for (int i = closeables.size() - 1; i >= 0; i--) {
            try {
                closeables.get(i).close();
            } catch (Exception ex) {
                if (firstFailure == null) {
                    firstFailure = ex;
                } else {
                    firstFailure.addSuppressed(ex);
                }
            }
        }
        closeables.clear();
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    @Test
    @DisplayName("E2E Pipeline: Poller claims from sftp-runtime, loads active v3 package from sftp-shared, converts, dispatches, and isolates errors")
    void endToEndPipelineConvertsValidOrderAndRoutesBrokenAndUnknownToError() throws Exception {
        // 1. Start embedded sftp-shared with real docs/conversion-v3.json as active v3 (+ decoy v4)
        EmbeddedSftpServer sharedServer = startSftpServer("sftp-shared", SHARED_SFTP_USER);
        seedActiveNouryonV3Package(sharedServer, true);

        // 2. Start embedded sftp-runtime with valid, malformed, and unknown-customer incoming XML files
        EmbeddedSftpServer runtimeServer = startSftpServer("sftp-runtime", RUNTIME_SFTP_USER);
        Path nouryonIncoming = Files.createDirectories(runtimeServer.home.resolve("incoming/nouryon/inbound"));
        Path unknownIncoming = Files.createDirectories(runtimeServer.home.resolve("incoming/unknown_client/inbound"));

        Instant readyTimestamp = Instant.now().minus(Duration.ofSeconds(30));

        Path validOrderFile = nouryonIncoming.resolve("order_valid.xml");
        Files.writeString(validOrderFile, validMultiLineDelvry03Xml(), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(validOrderFile, FileTime.from(readyTimestamp));

        Path brokenOrderFile = nouryonIncoming.resolve("order_broken.xml");
        Files.writeString(brokenOrderFile, "<DELVRY03><IDOC><E1EDL20><VBELN>BROKEN</IDOC></DELVRY03>", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(brokenOrderFile, FileTime.from(readyTimestamp));

        Path unknownClientFile = unknownIncoming.resolve("order_no_pkg.xml");
        Files.writeString(unknownClientFile, "<DELVRY03><IDOC><E1EDL20><VBELN>0099999999</VBELN></E1EDL20></IDOC></DELVRY03>", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(unknownClientFile, FileTime.from(readyTimestamp));

        // 3. Wire real Runtime production components
        CopyOnWriteArrayList<ConvertedInterface> dispatched = new CopyOnWriteArrayList<>();
        PipelineHarness harness = buildPipelineHarness(
                sharedServer, runtimeServer, "it", Clock.systemUTC(),
                Function.identity(), ignored -> dispatched::add);

        // 4. Start poller and wait for all 3 incoming files to complete their lifecycle
        Path nouryonProcessedDir = runtimeServer.home.resolve("processed/nouryon/inbound");
        Path nouryonErrorDir = runtimeServer.home.resolve("error/nouryon/inbound");
        Path unknownErrorDir = runtimeServer.home.resolve("error/unknown_client/inbound");

        harness.poller().start();

        awaitCondition(Duration.ofSeconds(15), () ->
                Files.isRegularFile(TimestampedFiles.processedFile(nouryonProcessedDir, "order_valid.xml"))
                        && Files.isRegularFile(TimestampedFiles.failedFile(nouryonErrorDir, "order_broken.xml"))
                        && Files.isRegularFile(TimestampedFiles.failedFile(nouryonErrorDir, "order_broken.xml.error.txt"))
                        && Files.isRegularFile(TimestampedFiles.failedFile(unknownErrorDir, "order_no_pkg.xml"))
                        && Files.isRegularFile(TimestampedFiles.failedFile(unknownErrorDir, "order_no_pkg.xml.error.txt"))
                        && harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count() >= 1.0
                        && harness.meterRegistry().counter(RuntimeMetrics.FILES_FAILED_METRIC).count() >= 2.0);

        harness.poller().stop();

        // 5. Verify order_valid.xml was converted with v3 package and delivered to dispatcher
        assertThat(dispatched).hasSize(1);
        ConvertedInterface converted = dispatched.get(0);
        assertThat(converted.source().customer()).isEqualTo("nouryon");
        assertThat(converted.source().messageType()).isEqualTo("inbound");
        assertThat(converted.source().filename()).isEqualTo("order_valid.xml");
        assertThat(converted.packageVersion()).isEqualTo("v3");

        String convertedXmlText = new String(converted.convertedXml(), StandardCharsets.UTF_8);
        assertThat(convertedXmlText).startsWith("<?xml");

        Document outputDoc = parseOutputDom(converted.convertedXml());
        Element root = outputDoc.getDocumentElement();
        assertThat(root.getTagName()).isEqualTo("SHP_OBDLV_SAVE_REPLICA05");
        Element replica = singleChild(singleChild(root, "IDOC"), "E1SHP_OBDLV_SAVE_REPLICA");

        // Verify addresses
        List<Element> addresses = directChildren(replica, "E1BPADR1");
        assertThat(addresses).hasSize(2);
        assertThat(singleChildText(addresses.get(0), "CITY")).isEqualTo("Hasselt");
        assertThat(singleChildText(addresses.get(0), "COUNTRY")).isEqualTo("BE");
        assertThat(singleChildText(addresses.get(0), "STREET")).isEqualTo("Transportlaan 4 Bus 2,Hasselt 3500");
        assertThat(singleChildText(addresses.get(0), "TEL1_NUMBER")).isEqualTo("+3211445566");
        assertThat(singleChildText(addresses.get(0), "ADDR_NO")).isEqualTo("ID-NRY01_NOURYON");

        assertThat(singleChildText(addresses.get(1), "CITY")).isEqualTo("Genk");
        assertThat(singleChildText(addresses.get(1), "COUNTRY")).isEqualTo("BE");
        assertThat(singleChildText(addresses.get(1), "STREET")).isEqualTo("Havenweg 9 Genk 3600");
        assertThat(singleChildText(addresses.get(1), "TEL1_NUMBER")).isEqualTo("+3289778899");
        assertThat(singleChildText(addresses.get(1), "ADDR_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        // Verify matching partners
        List<Element> partners = directChildren(replica, "E1BPDLVPARTNER");
        assertThat(partners).hasSize(2);
        assertThat(singleChildText(partners.get(0), "PARTNER_NO")).isEqualTo("ID-NRY01_NOURYON");
        assertThat(singleChildText(partners.get(1), "PARTNER_NO")).isEqualTo("ID-UNKNOWN_NOURYON");

        // Verify 1:N DELIV_NUMB + 0:1 constants
        assertThat(singleChildText(singleChild(replica, "E1BPDLVHDUNITM"), "DELIV_NUMB")).isEqualTo("0080077777");
        assertThat(singleChildText(singleChild(replica, "E1BPDLVITEMRPO"), "DELIV_NUMB")).isEqualTo("0080077777");
        Element header = singleChild(replica, "E1BPOBDLVHDR");
        assertThat(singleChildText(header, "DELIV_NUMB")).isEqualTo("0080077777");
        assertThat(singleChildText(header, "EMPLOYEES")).isEqualTo("10");
        assertThat(singleChildText(header, "TEMPERATURE")).isEqualTo("7.5");

        // Verify all 3 order lines
        List<Element> items = directChildren(replica, "E1BPOBDLVITEM");
        assertThat(items).hasSize(3);
        assertThat(singleChildText(items.get(0), "DLV_QTY_STOCK")).isEqualTo("35");
        assertThat(singleChildText(items.get(0), "NET_WEIGHT_CALC")).isEqualTo("25.25");
        assertThat(singleChildText(items.get(1), "DLV_QTY_STOCK")).isEqualTo("18");
        assertThat(singleChildText(items.get(1), "NET_WEIGHT_CALC")).isEqualTo("19.25");
        assertThat(singleChildText(items.get(2), "DLV_QTY_STOCK")).isEqualTo("6");
        assertThat(singleChildText(items.get(2), "NET_WEIGHT_CALC")).isEqualTo("1.25");

        // Verify 1:0 fields omitted
        assertThat(convertedXmlText).doesNotContain("REGION").doesNotContain("CEONAME");

        // 6. Verify SFTP state on sftp-runtime
        assertThat(Files.exists(validOrderFile)).isFalse();
        assertThat(Files.exists(brokenOrderFile)).isFalse();
        assertThat(Files.exists(unknownClientFile)).isFalse();
        assertThat(Files.isRegularFile(TimestampedFiles.processedFile(nouryonProcessedDir, "order_valid.xml"))).isTrue();

        assertDirectoryEmpty(runtimeServer.home.resolve("processing/nouryon/inbound"));
        assertDirectoryEmpty(runtimeServer.home.resolve("processing/unknown_client/inbound"));

        String brokenNote = Files.readString(
                TimestampedFiles.failedFile(nouryonErrorDir, "order_broken.xml.error.txt"), StandardCharsets.UTF_8);
        assertThat(brokenNote)
                .contains("reason=Interface is geen geldige XML")
                .doesNotContain("InvalidXmlException");

        String unknownNote = Files.readString(
                TimestampedFiles.failedFile(unknownErrorDir, "order_no_pkg.xml.error.txt"), StandardCharsets.UTF_8);
        assertThat(unknownNote)
                .contains("reason=Geen actief mapping package voor deze klant en dit type")
                .contains("unknown_client");

        // 7. Verify metrics
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count()).isEqualTo(1.0);
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_FAILED_METRIC).count()).isEqualTo(2.0);
        assertThat(harness.metrics().activeWorkers()).isZero();
    }

    @Test
    @DisplayName("E2E Production Delivery (US 55): SftpConvertedInterfaceDispatcher writes converted XML into processed/ and preserves duplicates")
    void endToEndPipelineWithSftpDispatcherWritesConvertedXmlIntoProcessedAndHandlesDuplicates() throws Exception {
        EmbeddedSftpServer sharedServer = startSftpServer("sftp-shared-us55", SHARED_SFTP_USER);
        seedActiveNouryonV3Package(sharedServer, false);

        EmbeddedSftpServer runtimeServer = startSftpServer("sftp-runtime-us55", RUNTIME_SFTP_USER);
        Path nouryonIncoming = Files.createDirectories(runtimeServer.home.resolve("incoming/nouryon/inbound"));
        Instant readyTimestamp = Instant.now().minus(Duration.ofSeconds(30));

        Path incomingOrder = nouryonIncoming.resolve("order_valid.xml");
        Files.writeString(incomingOrder, validMultiLineDelvry03Xml(), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(incomingOrder, FileTime.from(readyTimestamp));

        // Real production dispatcher (US 55) — writes converted XML into processed/ and cleans up processing/
        PipelineHarness harness = buildPipelineHarness(
                sharedServer, runtimeServer, "it-us55", Clock.systemUTC(),
                Function.identity(), SftpConvertedInterfaceDispatcher::new);

        Path processedDir = runtimeServer.home.resolve("processed/nouryon/inbound");
        harness.poller().start();
        awaitCondition(Duration.ofSeconds(15), () ->
                Files.isRegularFile(TimestampedFiles.processedFile(processedDir, "order_valid.xml"))
                        && harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count() >= 1.0);

        // Verify processed/order_valid.xml contains the CONVERTED H. Essers XML, not raw DELVRY03
        byte[] deliveredBytes = Files.readAllBytes(TimestampedFiles.processedFile(processedDir, "order_valid.xml"));
        Document deliveredDoc = parseOutputDom(deliveredBytes);
        Element root = deliveredDoc.getDocumentElement();
        assertThat(root.getTagName()).isEqualTo("SHP_OBDLV_SAVE_REPLICA05");
        Element replica = singleChild(singleChild(root, "IDOC"), "E1SHP_OBDLV_SAVE_REPLICA");
        assertThat(directChildren(replica, "E1BPADR1")).hasSize(2);
        assertThat(directChildren(replica, "E1BPOBDLVITEM")).hasSize(3);
        assertThat(singleChildText(singleChild(replica, "E1BPOBDLVHDR"), "DELIV_NUMB")).isEqualTo("0080077777");
        assertDirectoryEmpty(runtimeServer.home.resolve("processing/nouryon/inbound"));

        // Drop a second order with the exact same filename and verify collision-free preservation.
        // It is a new upload (other upload time), so it is kept next to the first one; only a second
        // delivery of the same upload (same name, upload time and content) is skipped as a duplicate.
        Files.writeString(incomingOrder, validMultiLineDelvry03Xml(), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(incomingOrder, FileTime.from(readyTimestamp.minusSeconds(1)));

        awaitCondition(Duration.ofSeconds(15), () ->
                harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count() >= 2.0);
        harness.poller().stop();

        try (var entries = Files.list(processedDir)) {
            List<Path> processedFiles = entries.toList();
            assertThat(processedFiles).hasSize(2);
            for (Path delivered : processedFiles) {
                Document doc = parseOutputDom(Files.readAllBytes(delivered));
                assertThat(doc.getDocumentElement().getTagName()).isEqualTo("SHP_OBDLV_SAVE_REPLICA05");
            }
        }
        assertDirectoryEmpty(runtimeServer.home.resolve("processing/nouryon/inbound"));
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_FAILED_METRIC).count()).isZero();
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.STORAGE_ERRORS_METRIC).count()).isZero();
    }

    @Test
    @DisplayName("E2E Transient Delivery Failure: retains claim in processing/, increments storage errors, and delivers on recovery")
    @XrayTest(key = "IT2627T06-353")
    void endToEndPipelineRetainsClaimOnTransientDeliveryFailureAndRecoversAfterStaleRecovery() throws Exception {
        EmbeddedSftpServer sharedServer = startSftpServer("sftp-shared-transient", SHARED_SFTP_USER);
        seedActiveNouryonV3Package(sharedServer, false);

        EmbeddedSftpServer runtimeServer = startSftpServer("sftp-runtime-transient", RUNTIME_SFTP_USER);
        Path nouryonIncoming = Files.createDirectories(runtimeServer.home.resolve("incoming/nouryon/inbound"));

        AdjustableClock adjustableClock = new AdjustableClock(Instant.now().minus(Duration.ofMinutes(6)));
        Path incomingOrder = nouryonIncoming.resolve("order_transient.xml");
        Files.writeString(incomingOrder, validMultiLineDelvry03Xml(), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(incomingOrder, FileTime.from(adjustableClock.instant().minus(Duration.ofSeconds(30))));

        AtomicBoolean failFirstDelivery = new AtomicBoolean(true);
        PipelineHarness harness = buildPipelineHarness(
                sharedServer, runtimeServer, "it-transient", adjustableClock,
                realStorage -> new FailFirstDeliveryStorage(realStorage, failFirstDelivery),
                SftpConvertedInterfaceDispatcher::new);

        Path processingDir = runtimeServer.home.resolve("processing/nouryon/inbound");
        Path processedDir = runtimeServer.home.resolve("processed/nouryon/inbound");
        Path errorDir = runtimeServer.home.resolve("error/nouryon/inbound");

        harness.poller().start();

        // 1. First delivery attempt hits transient RuntimeStorageException -> stays in processing/, not error/
        awaitCondition(Duration.ofSeconds(15), () ->
                harness.meterRegistry().counter(RuntimeMetrics.STORAGE_ERRORS_METRIC).count() >= 1.0
                        && harness.metrics().activeWorkers() == 0);
        harness.poller().stop();

        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_FAILED_METRIC).count()).isZero();
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count()).isZero();
        assertThat(Files.exists(errorDir)).isFalse();
        assertThat(Files.exists(TimestampedFiles.processedFile(processedDir, "order_transient.xml"))).isFalse();
        try (var claimedEntries = Files.list(processingDir)) {
            List<Path> claimedFiles = claimedEntries.toList();
            assertThat(claimedFiles).hasSize(1);
            assertThat(claimedFiles.get(0).getFileName().toString())
                    .startsWith("order_transient.xml.")
                    .endsWith(".processing");
        }

        // 2. Advance clock past stale-claim timeout, run recovery, and restart poller -> delivers cleanly
        adjustableClock.advance(Duration.ofMinutes(6));
        assertThat(harness.storage().recoverStaleClaims(Duration.ofMinutes(5))).isEqualTo(1);
        harness.poller().start();

        awaitCondition(Duration.ofSeconds(15), () ->
                Files.isRegularFile(TimestampedFiles.processedFile(processedDir, "order_transient.xml"))
                        && harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count() >= 1.0);
        harness.poller().stop();

        Document deliveredDoc = parseOutputDom(
                Files.readAllBytes(TimestampedFiles.processedFile(processedDir, "order_transient.xml")));
        assertThat(deliveredDoc.getDocumentElement().getTagName()).isEqualTo("SHP_OBDLV_SAVE_REPLICA05");
        assertDirectoryEmpty(processingDir);
        assertThat(Files.exists(errorDir)).isFalse();
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_PROCESSED_METRIC).count()).isEqualTo(1.0);
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.FILES_FAILED_METRIC).count()).isZero();
        assertThat(harness.meterRegistry().counter(RuntimeMetrics.STORAGE_ERRORS_METRIC).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Spring wiring: MappingInterfaceProcessor and SftpConvertedInterfaceDispatcher are primary while fallbacks stay @Fallback")
    void springWiresMappingInterfaceProcessorAndSftpDispatcherAsPrimary() {
        assertThat(MappingPackageInterfaceProcessor.class.isAnnotationPresent(Fallback.class)).isTrue();
        assertThat(LoggingConvertedInterfaceDispatcher.class.isAnnotationPresent(Fallback.class)).isTrue();

        try (ConfigurableApplicationContext defaultContext = new SpringApplicationBuilder(RuntimeApplication.class)
                .web(WebApplicationType.NONE)
                .properties("runtime.poller.enabled=false")
                .run()) {

            InterfaceProcessor processor = defaultContext.getBean(InterfaceProcessor.class);
            assertThat(processor).isInstanceOf(MappingInterfaceProcessor.class);
            assertThat(processor.handlesProcessedFinalization()).isTrue();

            ConvertedInterfaceDispatcher dispatcher = defaultContext.getBean(ConvertedInterfaceDispatcher.class);
            assertThat(dispatcher).isInstanceOf(SftpConvertedInterfaceDispatcher.class);
            assertThat(dispatcher.handlesProcessedFinalization()).isTrue();
        }

        // Verify a @Primary custom ConvertedInterfaceDispatcher overrides cleanly when needed
        try (ConfigurableApplicationContext overrideContext = new SpringApplicationBuilder(
                RuntimeApplication.class, CustomDispatcherTestConfig.class)
                .web(WebApplicationType.NONE)
                .properties("runtime.poller.enabled=false")
                .run()) {

            ConvertedInterfaceDispatcher dispatcher = overrideContext.getBean(ConvertedInterfaceDispatcher.class);
            assertThat(dispatcher).isInstanceOf(CustomConvertedInterfaceDispatcher.class);
            assertThat(overrideContext.getBean(InterfaceProcessor.class)).isInstanceOf(MappingInterfaceProcessor.class);
        }
    }

    @Configuration
    static class CustomDispatcherTestConfig {

        @Bean
        @Primary
        ConvertedInterfaceDispatcher customConvertedInterfaceDispatcher() {
            return new CustomConvertedInterfaceDispatcher();
        }
    }

    static final class CustomConvertedInterfaceDispatcher implements ConvertedInterfaceDispatcher {

        @Override
        public void dispatch(ConvertedInterface convertedInterface) {
            // No-op test stub to verify @Fallback override resolution
        }
    }

    private void seedActiveNouryonV3Package(EmbeddedSftpServer sharedServer, boolean includeDecoyV4) throws IOException {
        Path nouryonV3Dir = Files.createDirectories(sharedServer.home.resolve("Packages/nouryon/v3/inbound"));
        Files.writeString(nouryonV3Dir.resolve("MPackage.json"), loadConversionV3Json(), StandardCharsets.UTF_8);

        if (includeDecoyV4) {
            Path nouryonV4Dir = Files.createDirectories(sharedServer.home.resolve("Packages/nouryon/v4/inbound"));
            Files.writeString(nouryonV4Dir.resolve("MPackage.json"), """
                    {
                      "schema_version": "3.0",
                      "meta": { "client_name": "nouryon", "package_version": "4.0.0", "package_type": "inbound" },
                      "mappings": [
                        {
                          "mapping_type": "0:1",
                          "target_path": "/WRONG_V4_ROOT/STATUS",
                          "data_type": "S",
                          "expression": { "type": "constant", "value": "SHOULD_NOT_BE_USED", "data_type": "S" }
                        }
                      ]
                    }
                    """, StandardCharsets.UTF_8);
        }

        Files.writeString(sharedServer.home.resolve("Packages/nouryon/active.json"), """
                {
                  "inbound": {
                    "version": "v3",
                    "updated_at": "2026-11-27T14:00:00Z",
                    "updated_by": "qa_lead"
                  }
                }
                """, StandardCharsets.UTF_8);
    }

    private PipelineHarness buildPipelineHarness(
            EmbeddedSftpServer sharedServer,
            EmbeddedSftpServer runtimeServer,
            String threadPrefix,
            Clock clock,
            Function<RuntimeInterfaceStorage, RuntimeInterfaceStorage> storageDecorator,
            Function<RuntimeInterfaceStorage, ConvertedInterfaceDispatcher> dispatcherFactory
    ) {
        SharedSftpProperties sharedProps = new SharedSftpProperties(
                "127.0.0.1", sharedServer.port(), SHARED_SFTP_USER, sharedServer.password, "/Packages", true, 5_000, 4);
        SftpMappingPackageStorage packageStorage = new SftpMappingPackageStorage(
                sharedServer.template, sharedProps, new ObjectMapper(), clock);

        RuntimeSftpProperties runtimeProps = new RuntimeSftpProperties(
                "127.0.0.1", runtimeServer.port(), RUNTIME_SFTP_USER, runtimeServer.password,
                null, null, null, "/", true, 5_000L, 5_000, 5 * 1024 * 1024L);
        SftpRuntimeInterfaceStorage realStorage = new SftpRuntimeInterfaceStorage(
                runtimeServer.template, runtimeProps, clock);
        RuntimeInterfaceStorage storage = storageDecorator.apply(realStorage);

        MappingPackageParser packageParser = new MappingPackageParser();
        XmlConversionEngine conversionEngine = new XmlConversionEngine(
                new XmlDocumentSupport(),
                new ExpressionEvaluator(new FormulaEvaluator()),
                packageParser);

        ConvertedInterfaceDispatcher dispatcher = dispatcherFactory.apply(storage);
        MappingInterfaceProcessor processor = new MappingInterfaceProcessor(
                packageStorage, packageParser, conversionEngine, dispatcher);

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RuntimeMetrics metrics = new RuntimeMetrics(meterRegistry);

        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix(threadPrefix + "-poller-");
        scheduler.initialize();
        closeables.add(scheduler::shutdown);

        ExecutorService workerExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name(threadPrefix + "-worker-", 0).factory());
        closeables.add(() -> {
            workerExecutor.shutdown();
            workerExecutor.awaitTermination(5, TimeUnit.SECONDS);
        });

        RuntimePollerProperties pollerProperties = new RuntimePollerProperties(
                true, 50L, 0L, 1_000L, 2, 300_000L, 60_000L, 10, threadPrefix + "-pod-1");
        InterfacePoller poller = new InterfacePoller(
                storage, processor, pollerProperties, metrics, scheduler, workerExecutor, Clock.systemUTC());
        closeables.add(poller::stop);

        return new PipelineHarness(storage, poller, meterRegistry, metrics);
    }

    private record PipelineHarness(
            RuntimeInterfaceStorage storage,
            InterfacePoller poller,
            SimpleMeterRegistry meterRegistry,
            RuntimeMetrics metrics
    ) {
    }

    private static final class FailFirstDeliveryStorage implements RuntimeInterfaceStorage {

        private final RuntimeInterfaceStorage delegate;
        private final AtomicBoolean failNextDelivery;

        FailFirstDeliveryStorage(RuntimeInterfaceStorage delegate, AtomicBoolean failNextDelivery) {
            this.delegate = delegate;
            this.failNextDelivery = failNextDelivery;
        }

        @Override
        public List<IncomingInterface> listReadyIncoming(Duration minFileAge) {
            return delegate.listReadyIncoming(minFileAge);
        }

        @Override
        public Optional<ClaimedInterface> tryClaim(IncomingInterface candidate, String instanceId) {
            return delegate.tryClaim(candidate, instanceId);
        }

        @Override
        public byte[] readBytes(ClaimedInterface claimed) {
            return delegate.readBytes(claimed);
        }

        @Override
        public void moveToProcessed(ClaimedInterface claimed) {
            delegate.moveToProcessed(claimed);
        }

        @Override
        public String deliverConvertedToProcessed(ClaimedInterface claimed, byte[] convertedXml) {
            if (failNextDelivery.compareAndSet(true, false)) {
                throw new RuntimeStorageException("Simulated transient SFTP delivery outage");
            }
            return delegate.deliverConvertedToProcessed(claimed, convertedXml);
        }

        @Override
        public void moveToError(ClaimedInterface claimed, String reason) {
            delegate.moveToError(claimed, reason);
        }

        @Override
        public int recoverStaleClaims(Duration maxAge) {
            return delegate.recoverStaleClaims(maxAge);
        }

        @Override
        public int lastObservedBacklogCount() {
            return delegate.lastObservedBacklogCount();
        }
    }

    private static final class AdjustableClock extends Clock {

        private final AtomicReference<Instant> current;

        AdjustableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private EmbeddedSftpServer startSftpServer(String name, String username) throws IOException {
        Path home = Files.createDirectories(tempDir.resolve(name + "-home"));
        Path hostKey = tempDir.resolve(name + "-hostkey.ser");
        String ephemeralPassword = UUID.randomUUID().toString();

        SshServer server = SshServer.setUpDefaultServer();
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(hostKey));
        server.setPasswordAuthenticator((user, pass, session) ->
                username.equals(user) && ephemeralPassword.equals(pass));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(home));
        server.start();
        closeables.add(() -> server.stop(true));

        DefaultSftpSessionFactory delegateFactory = new DefaultSftpSessionFactory(false);
        delegateFactory.setHost("127.0.0.1");
        delegateFactory.setPort(server.getPort());
        delegateFactory.setUser(username);
        delegateFactory.setPassword(ephemeralPassword);
        delegateFactory.setTimeout(5_000);
        delegateFactory.setAllowUnknownKeys(true);
        closeables.add(delegateFactory::destroy);

        CachingSessionFactory<SftpClient.DirEntry> cachingFactory = new CachingSessionFactory<>(delegateFactory, 4);
        cachingFactory.setTestSession(true);
        closeables.add(cachingFactory::destroy);

        SftpRemoteFileTemplate template = new SftpRemoteFileTemplate(cachingFactory);
        return new EmbeddedSftpServer(home, server, ephemeralPassword, template);
    }

    private record EmbeddedSftpServer(
            Path home,
            SshServer server,
            String password,
            SftpRemoteFileTemplate template
    ) {
        int port() {
            return server.getPort();
        }
    }

    private static String validMultiLineDelvry03Xml() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <DELVRY03>
                  <IDOC>
                    <E1EDL20>
                      <VBELN>0080077777</VBELN>
                      <E1ADRM1>
                        <STREET1>Transportlaan 4</STREET1>
                        <HOUSE_SUPL>Bus 2</HOUSE_SUPL>
                        <CITY1>Hasselt</CITY1>
                        <POSTL_COD1>3500</POSTL_COD1>
                        <TELF1>+3211445566</TELF1>
                        <PARTNER_ID>NRY01</PARTNER_ID>
                        <REGION>UNMAPPED-REGION-1</REGION>
                      </E1ADRM1>
                      <E1ADRM1>
                        <STREET1>Havenweg 9</STREET1>
                        <CITY1>Genk</CITY1>
                        <POSTL_COD1>3600</POSTL_COD1>
                        <TELF2>+3289778899</TELF2>
                        <REGION>UNMAPPED-REGION-2</REGION>
                      </E1ADRM1>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>40</DOZEN_AANWEZIG>
                        <DOZEN_WEG>10</DOZEN_WEG>
                        <DOZEN_BINNEN>5</DOZEN_BINNEN>
                        <NTGEW>12</NTGEW>
                        <CEONAME>UNMAPPED-CEO-1</CEONAME>
                        <E1EDL26><UMVKZ>2</UMVKZ></E1EDL26>
                      </E1EDL24>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>15</DOZEN_AANWEZIG>
                        <DOZEN_BINNEN>3</DOZEN_BINNEN>
                        <BRGEW>6</BRGEW>
                        <CEONAME>UNMAPPED-CEO-2</CEONAME>
                        <E1EDL26><UMVKZ>3</UMVKZ></E1EDL26>
                      </E1EDL24>
                      <E1EDL24>
                        <DOZEN_AANWEZIG>9</DOZEN_AANWEZIG>
                        <DOZEN_WEG>3</DOZEN_WEG>
                        <CEONAME>UNMAPPED-CEO-3</CEONAME>
                      </E1EDL24>
                    </E1EDL20>
                  </IDOC>
                </DELVRY03>
                """;
    }

    private static String loadConversionV3Json() throws IOException {
        try (var stream = RuntimeConversionPipelineIT.class.getResourceAsStream("/conversion-v3.json")) {
            if (stream != null) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Path fromRuntimeDir = Path.of("..", "docs", "conversion-v3.json");
        if (Files.isRegularFile(fromRuntimeDir)) {
            return Files.readString(fromRuntimeDir, StandardCharsets.UTF_8);
        }
        Path fromRepoRoot = Path.of("docs", "conversion-v3.json");
        assertThat(Files.isRegularFile(fromRepoRoot))
                .as("Real docs/conversion-v3.json must exist")
                .isTrue();
        return Files.readString(fromRepoRoot, StandardCharsets.UTF_8);
    }

    private static void awaitCondition(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNanos) {
            if (condition.getAsBoolean()) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(condition.getAsBoolean())
                .as("Timed out after %s waiting for end-to-end conversion pipeline to complete", timeout)
                .isTrue();
    }

    private static void assertDirectoryEmpty(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var entries = Files.list(directory)) {
            assertThat(entries.toList())
                    .as("Expected directory %s to be empty", directory)
                    .isEmpty();
        }
    }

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
}
