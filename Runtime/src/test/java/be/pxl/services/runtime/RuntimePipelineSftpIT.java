package be.pxl.services.runtime;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import app.getxray.xray.junit.customjunitxml.annotations.XrayTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.file.remote.session.CachingSessionFactory;
import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import tools.jackson.databind.ObjectMapper;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.config.RuntimeSftpProperties;
import be.pxl.services.runtime.config.SharedSftpProperties;
import be.pxl.services.runtime.mapping.MappingPackageParser;
import be.pxl.services.runtime.mapping.XmlConversionEngine;
import be.pxl.services.runtime.metrics.RuntimeMetrics;
import be.pxl.services.runtime.poller.InterfacePoller;
import be.pxl.services.runtime.processor.MappingInterfaceProcessor;
import be.pxl.services.runtime.processor.SftpConvertedInterfaceDispatcher;
import be.pxl.services.runtime.storage.SftpMappingPackageStorage;
import be.pxl.services.runtime.storage.SftpRuntimeInterfaceStorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration test proving that {@link InterfacePoller}, {@link SftpRuntimeInterfaceStorage},
 * {@link MappingPackageInterfaceProcessor}, and {@link SftpMappingPackageStorage} collaborate cleanly
 * across real embedded SFTP servers, including package caching across a batch and error quarantine
 * when a customer has no active mapping package.
 */
class RuntimePipelineSftpIT {

    private static final int HIGH_VOLUME_REPETITIONS = 3;

    private static final String RUNTIME_USER = "runtime-it-user";
    private static final String SHARED_USER = "shared-it-user";

    @TempDir
    Path tempDir;

    private Path runtimeHome;
    private Path sharedHome;
    private SshServer runtimeSshServer;
    private SshServer sharedSshServer;
    private DefaultSftpSessionFactory runtimeDelegate;
    private DefaultSftpSessionFactory sharedDelegate;
    private CachingSessionFactory<SftpClient.DirEntry> runtimeFactory;
    private CachingSessionFactory<SftpClient.DirEntry> sharedFactory;
    private ThreadPoolTaskScheduler scheduler;
    private ExecutorService workerExecutor;
    private AtomicInteger sharedSftpExecutions;
    private SimpleMeterRegistry meterRegistry;
    private CountDownLatch filesCompletedLatch;
    private InterfacePoller poller;

    @BeforeEach
    void setUp() throws Exception {
        runtimeHome = Files.createDirectories(tempDir.resolve("sftp-runtime"));
        sharedHome = Files.createDirectories(tempDir.resolve("sftp-shared"));
        String runtimePass = UUID.randomUUID().toString();
        String sharedPass = UUID.randomUUID().toString();

        runtimeSshServer = startSftpServer(runtimeHome, tempDir.resolve("runtime-hostkey.ser"), RUNTIME_USER, runtimePass);
        sharedSshServer = startSftpServer(sharedHome, tempDir.resolve("shared-hostkey.ser"), SHARED_USER, sharedPass);

        runtimeDelegate = createSessionFactory(runtimeSshServer.getPort(), RUNTIME_USER, runtimePass);
        sharedDelegate = createSessionFactory(sharedSshServer.getPort(), SHARED_USER, sharedPass);

        runtimeFactory = new CachingSessionFactory<>(runtimeDelegate, 6);
        runtimeFactory.setTestSession(true);
        sharedFactory = new CachingSessionFactory<>(sharedDelegate, 6);
        sharedFactory.setTestSession(true);

        sharedSftpExecutions = new AtomicInteger();
        SftpRemoteFileTemplate countingSharedTemplate = new SftpRemoteFileTemplate(sharedFactory) {
            @Override
            public <T> T execute(SessionCallback<SftpClient.DirEntry, T> callback) {
                sharedSftpExecutions.incrementAndGet();
                return super.execute(callback);
            }
        };

        Clock clock = Clock.systemUTC();
        RuntimePollerProperties pollerProps = new RuntimePollerProperties(
                true, 100L, 0L, 0L, 4, 300_000L, 60_000L, 10, "it-pod-1"
        );
        SftpRuntimeInterfaceStorage runtimeStorage = new SftpRuntimeInterfaceStorage(
                new SftpRemoteFileTemplate(runtimeFactory),
                new RuntimeSftpProperties(
                        "127.0.0.1", runtimeSshServer.getPort(), RUNTIME_USER, runtimePass,
                        null, null, null, "/", true, 5_000L, 5_000, 1_048_576L),
                pollerProps,
                clock
        );
        SftpMappingPackageStorage packageStorage = new SftpMappingPackageStorage(
                countingSharedTemplate,
                new SharedSftpProperties("127.0.0.1", sharedSshServer.getPort(), SHARED_USER, sharedPass,
                        null, "/Packages", true, 5_000, 6, 30_000L),
                new ObjectMapper(),
                clock
        );

        meterRegistry = new SimpleMeterRegistry();
        filesCompletedLatch = new CountDownLatch(6);
        RuntimeMetrics metrics = new RuntimeMetrics(meterRegistry) {
            @Override
            public void recordProcessed() {
                super.recordProcessed();
                filesCompletedLatch.countDown();
            }

            @Override
            public void recordFailed() {
                super.recordFailed();
                filesCompletedLatch.countDown();
            }
        };
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.initialize();
        workerExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("it-worker-", 0).factory());

        MappingPackageParser parser = new MappingPackageParser();
        XmlConversionEngine conversionEngine = new XmlConversionEngine();
        MappingInterfaceProcessor mappingProcessor = new MappingInterfaceProcessor(
                packageStorage, parser, conversionEngine, new SftpConvertedInterfaceDispatcher(runtimeStorage));
        poller = new InterfacePoller(
                runtimeStorage,
                mappingProcessor,
                pollerProps,
                metrics,
                scheduler,
                workerExecutor,
                clock
        );
    }

    @AfterEach
    void tearDown() throws Exception {
        if (poller != null) {
            poller.stop();
        }
        if (workerExecutor != null) {
            workerExecutor.shutdownNow();
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
        if (runtimeFactory != null) {
            runtimeFactory.destroy();
        }
        if (sharedFactory != null) {
            sharedFactory.destroy();
        }
        if (runtimeDelegate != null) {
            runtimeDelegate.destroy();
        }
        if (sharedDelegate != null) {
            sharedDelegate.destroy();
        }
        if (runtimeSshServer != null) {
            runtimeSshServer.stop(true);
        }
        if (sharedSshServer != null) {
            sharedSshServer.stop(true);
        }
    }

    @Test
    @DisplayName("Batch of customer XMLs resolves active mapping package once via cache and quarantines unknown customers")
    void processesCustomerBatchUsingCachedActivePackageAndQuarantinesMissingPackages() throws Exception {
        // Seed sftp-shared with active package v2 for nouryon/inbound
        Path nouryonPkgDir = Files.createDirectories(sharedHome.resolve("Packages/nouryon/v2/inbound"));
        Files.writeString(sharedHome.resolve("Packages/nouryon/active.json"), """
                { "inbound": { "version": "v2", "updated_at": "2026-11-20T10:00:00Z", "updated_by": "lead_analyst" } }
                """);
        Files.writeString(nouryonPkgDir.resolve("MPackage.json"), """
                {
                  "schema_version": "3.0",
                  "meta": { "client_name": "nouryon", "package_version": "v2", "package_type": "inbound" },
                  "mappings": [
                    {
                      "mapping_type": "1:1",
                      "target_path": "/Order/Id",
                      "expression": { "type": "field", "path": "/order/@id" }
                    }
                  ]
                }
                """);

        // Seed sftp-runtime with 5 XMLs for nouryon/inbound + 1 XML for an unknown customer
        Path nouryonIncoming = Files.createDirectories(runtimeHome.resolve("incoming/nouryon/inbound"));
        Instant oldTime = Instant.now().minus(Duration.ofSeconds(30));
        for (int i = 1; i <= 5; i++) {
            Path xml = nouryonIncoming.resolve("order_" + i + ".xml");
            Files.writeString(xml, "<order id=\"" + i + "\"/>");
            Files.setLastModifiedTime(xml, FileTime.from(oldTime));
        }

        Path unknownIncoming = Files.createDirectories(runtimeHome.resolve("incoming/unknown-client/inbound"));
        Path orphanXml = unknownIncoming.resolve("orphan.xml");
        Files.writeString(orphanXml, "<order id=\"99\"/>");
        Files.setLastModifiedTime(orphanXml, FileTime.from(oldTime));

        // Drain until all 6 files have been dispatched and completed (concurrency=4 needs 2 drains for 6 files)
        poller.start();
        assertTrue(filesCompletedLatch.await(10, TimeUnit.SECONDS),
                "Timed out waiting for all 6 files to finish processing");
        poller.stop();

        assertEquals(5.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.STORAGE_ERRORS_METRIC).counter().count());

        // 1 cached lookup for all 5 nouryon files + 1 lookup for unknown-client (not cached) = 2 total sftp-shared calls!
        assertEquals(2, sharedSftpExecutions.get(),
                "Expected 1 cached sftp-shared lookup for the 5 nouryon XMLs + 1 for unknown-client");

        Path nouryonProcessed = runtimeHome.resolve("processed/nouryon/inbound");
        try (var processedFiles = Files.list(nouryonProcessed)) {
            assertEquals(5L, processedFiles.count());
        }

        Path unknownError = runtimeHome.resolve("error/unknown-client/inbound");
        assertTrue(Files.exists(TimestampedFiles.failedFile(unknownError, "orphan.xml")));
        String errorNote = Files.readString(
                TimestampedFiles.failedFile(unknownError, "orphan.xml.error.txt"), StandardCharsets.UTF_8);
        assertTrue(errorNote.contains("reason=Geen actief mapping package voor deze klant en dit type"));
    }

    /*
     * Linux only: on Windows the embedded SFTP server serves a local NTFS folder, where a rename
     * racing with a list or read of the same file can fail or be reported twice. Production
     * runs SFTPGo on Linux with atomic POSIX renames; CI (ubuntu) and Docker run this test.
     */
    @Test
    @XrayTest(key = "IT2627T06-356")
    @EnabledOnOs(value = OS.LINUX, disabledReason = "Needs atomic POSIX renames like SFTPGo on Linux; run in CI or Docker")
    @DisplayName("3 pods x 8 workers drain 120 XMLs across 3 customers on real SFTP with zero duplicates, cached packages and date partitioning")
    void multiPodHighVolumeRealSftpBurstProcessesEveryFileExactlyOnce() throws Exception {
        drainHighVolumeBurstWithThreePods();
    }

    /**
     * The same burst a few times in a row: race conditions between the pods only show up now and then,
     * so a single green run proves little. Every repetition starts with fresh SFTP servers (setUp).
     */
    @RepeatedTest(value = HIGH_VOLUME_REPETITIONS, name = "{displayName} ({currentRepetition}/{totalRepetitions})")
    @XrayTest(key = "IT2627T06-357")
    @EnabledOnOs(value = OS.LINUX, disabledReason = "Needs atomic POSIX renames like SFTPGo on Linux; run in CI or Docker")
    @DisplayName("Repeated 120-file burst over 3 pods shows no timing problems")
    void repeatedHighVolumeBurstHasNoTimingProblems() throws Exception {
        drainHighVolumeBurstWithThreePods();
    }

    private void drainHighVolumeBurstWithThreePods() throws Exception {
        List<String> customers = List.of("nouryon", "brunos", "brevalis");
        int filesPerCustomer = 40;
        int totalFiles = customers.size() * filesPerCustomer;
        Instant oldTime = Instant.now().minus(Duration.ofSeconds(30));

        // Seed sftp-shared with active mapping packages for all 3 customers
        for (String customer : customers) {
            Path pkgDir = Files.createDirectories(sharedHome.resolve("Packages/" + customer + "/v1/inbound"));
            Files.writeString(sharedHome.resolve("Packages/" + customer + "/active.json"), """
                    { "inbound": { "version": "v1", "updated_at": "2026-11-20T10:00:00Z", "updated_by": "qa" } }
                    """);
            Files.writeString(pkgDir.resolve("MPackage.json"), """
                    {
                      "schema_version": "3.0",
                      "meta": { "client_name": "%s", "package_version": "v1", "package_type": "inbound" },
                      "mappings": [
                        {
                          "mapping_type": "1:1",
                          "target_path": "/Order/Id",
                          "expression": { "type": "field", "path": "/order/@id" }
                        }
                      ]
                    }
                    """.formatted(customer));

            Path incomingDir = Files.createDirectories(runtimeHome.resolve("incoming/" + customer + "/inbound"));
            for (int i = 1; i <= filesPerCustomer; i++) {
                Path xml = incomingDir.resolve(String.format("order_%03d.xml", i));
                Files.writeString(xml, "<order customer=\"" + customer + "\" id=\"" + i + "\"/>");
                Files.setLastModifiedTime(xml, FileTime.from(oldTime.plusMillis(i)));
            }
        }

        // Reset shared execution counter and spin up 3 independent simulated K8s pods (8 virtual-thread workers each)
        sharedSftpExecutions.set(0);
        Clock clock = Clock.systemUTC();
        CountDownLatch allDone = new CountDownLatch(totalFiles);
        AtomicInteger totalInvocations = new AtomicInteger(0);
        AtomicInteger totalStorageErrors = new AtomicInteger(0);
        Set<String> processedKeys = ConcurrentHashMap.newKeySet();

        List<CachingSessionFactory<SftpClient.DirEntry>> podFactories = new ArrayList<>();
        List<ThreadPoolTaskScheduler> podSchedulers = new ArrayList<>();
        List<ExecutorService> podExecutors = new ArrayList<>();
        List<InterfacePoller> podPollers = new ArrayList<>();

        SftpMappingPackageStorage sharedPkgCache = new SftpMappingPackageStorage(
                new SftpRemoteFileTemplate(sharedFactory) {
                    @Override
                    public <T> T execute(SessionCallback<SftpClient.DirEntry, T> callback) {
                        sharedSftpExecutions.incrementAndGet();
                        return super.execute(callback);
                    }
                },
                new SharedSftpProperties("127.0.0.1", sharedSshServer.getPort(), SHARED_USER,
                        "", null, "/Packages", true, 5_000, 10, 30_000L),
                new ObjectMapper(),
                clock
        );
        MappingPackageParser parser = new MappingPackageParser();
        XmlConversionEngine conversionEngine = new XmlConversionEngine();

        try {
            for (int p = 1; p <= 3; p++) {
                CachingSessionFactory<SftpClient.DirEntry> podFactory = new CachingSessionFactory<>(runtimeDelegate, 10);
                podFactory.setTestSession(false);
                podFactories.add(podFactory);

                SftpRuntimeInterfaceStorage podStorage = new SftpRuntimeInterfaceStorage(
                        new SftpRemoteFileTemplate(podFactory),
                        new RuntimeSftpProperties(
                                "127.0.0.1", runtimeSshServer.getPort(), RUNTIME_USER, "",
                                null, null, null, "/", true, 5_000L, 5_000, 1_048_576L, true),
                        new RuntimePollerProperties(true, 100L, 25L, 0L, 8, 300_000L, 60_000L, 10, "pod-" + p, 60, 16, 15_000L),
                        clock
                );
                MappingInterfaceProcessor podProcessor = new MappingInterfaceProcessor(
                        sharedPkgCache, parser, conversionEngine, new SftpConvertedInterfaceDispatcher(podStorage));

                RuntimeMetrics podMetrics = new RuntimeMetrics(new SimpleMeterRegistry()) {
                    @Override
                    public void recordProcessed() {
                        super.recordProcessed();
                        allDone.countDown();
                    }

                    @Override
                    public void recordStorageError() {
                        super.recordStorageError();
                        totalStorageErrors.incrementAndGet();
                    }
                };

                ThreadPoolTaskScheduler podScheduler = new ThreadPoolTaskScheduler();
                podScheduler.setPoolSize(2);
                podScheduler.setThreadNamePrefix("pod-" + p + "-poller-");
                podScheduler.initialize();
                podSchedulers.add(podScheduler);

                ExecutorService podExec = Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name("pod-" + p + "-worker-", 0).factory());
                podExecutors.add(podExec);

                InterfacePoller podPoller = new InterfacePoller(
                        podStorage,
                        (claimed, xml) -> {
                            podProcessor.process(claimed, xml);
                            totalInvocations.incrementAndGet();
                            processedKeys.add(claimed.customer() + "/" + claimed.filename());
                        },
                        new RuntimePollerProperties(true, 100L, 25L, 0L, 8, 300_000L, 60_000L, 10, "pod-" + p, 60, 16, 15_000L),
                        podMetrics,
                        podScheduler,
                        podExec,
                        clock
                );
                podPollers.add(podPoller);
            }

            podPollers.forEach(InterfacePoller::start);
            assertTrue(allDone.await(30, TimeUnit.SECONDS),
                    "Timed out waiting for 3 pods to drain 120 files; remaining=" + allDone.getCount());
            podPollers.forEach(InterfacePoller::stop);
        } finally {
            podPollers.forEach(InterfacePoller::stop);
            podExecutors.forEach(ExecutorService::shutdownNow);
            podSchedulers.forEach(ThreadPoolTaskScheduler::shutdown);
            podFactories.forEach(CachingSessionFactory::destroy);
        }

        assertEquals(totalFiles, totalInvocations.get(), "All 120 XML files must be processed exactly once");
        assertEquals(totalFiles, processedKeys.size(), "Zero duplicate or missing files across 3 racing pods");
        assertEquals(0, totalStorageErrors.get(), "Zero transient storage errors expected");
        assertEquals(customers.size(), sharedSftpExecutions.get(),
                "Expected exactly 1 cached sftp-shared lookup per customer across all 120 XMLs");

        String uploadDate = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(oldTime);
        for (String customer : customers) {
            Path dateProcessedDir = runtimeHome.resolve("processed/" + customer + "/inbound/" + uploadDate);
            try (var files = Files.list(dateProcessedDir)) {
                assertEquals(filesPerCustomer, files.count(),
                        "All 40 processed files for " + customer + " must be archived in processed/" + uploadDate);
            }
        }
    }

    private static SshServer startSftpServer(Path homeDir, Path hostKeyPath, String user, String password)
            throws Exception {
        SshServer server = SshServer.setUpDefaultServer();
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(hostKeyPath));
        server.setPasswordAuthenticator((username, pass, session) -> user.equals(username) && password.equals(pass));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(homeDir));
        server.start();
        return server;
    }

    private static DefaultSftpSessionFactory createSessionFactory(int port, String user, String password) {
        DefaultSftpSessionFactory factory = new DefaultSftpSessionFactory(false);
        factory.setHost("127.0.0.1");
        factory.setPort(port);
        factory.setUser(user);
        factory.setPassword(password);
        factory.setTimeout(5_000);
        factory.setAllowUnknownKeys(true);
        return factory;
    }
}
