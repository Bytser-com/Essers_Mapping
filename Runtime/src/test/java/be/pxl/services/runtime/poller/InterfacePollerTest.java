package be.pxl.services.runtime.poller;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;

import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.domain.ClaimReadResult;
import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.InvalidXmlException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.RuntimeStorageException;
import be.pxl.services.runtime.exception.SharedStorageException;
import be.pxl.services.runtime.metrics.RuntimeMetrics;
import be.pxl.services.runtime.poller.InterfacePoller.DrainOutcome;
import be.pxl.services.runtime.processor.InterfaceProcessor;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InterfacePollerTest {

    private static final String CUSTOMER = "nouryon";
    private static final String MESSAGE_TYPE = "outbound";
    private static final String INCOMING_DIR = "/incoming/nouryon/outbound";
    private static final String PROCESSING_DIR = "/processing/nouryon/outbound";
    private static final String INSTANCE_ID = "pod-test-1";
    private static final byte[] SAMPLE_XML = "<order/>".getBytes(StandardCharsets.UTF_8);

    private RuntimeInterfaceStorage storage;
    private InterfaceProcessor processor;
    private TaskScheduler taskScheduler;
    private ExecutorService workerExecutor;
    private SimpleMeterRegistry meterRegistry;
    private RuntimeMetrics metrics;
    private MutableClock clock;
    private InterfacePoller poller;

    @BeforeEach
    void setUp() {
        storage = mock(RuntimeInterfaceStorage.class);
        processor = mock(InterfaceProcessor.class);
        taskScheduler = mock(TaskScheduler.class);
        workerExecutor = Executors.newSingleThreadExecutor();
        meterRegistry = new SimpleMeterRegistry();
        metrics = new RuntimeMetrics(meterRegistry);
        clock = new MutableClock(Instant.parse("2026-11-27T12:00:00Z"));
        poller = new InterfacePoller(
                storage, processor, defaultProperties(1_500L, 4), metrics, taskScheduler, workerExecutor, clock);
    }

    @AfterEach
    void tearDown() {
        poller.stop();
        workerExecutor.shutdownNow();
    }

    @Test
    @DisplayName("drainOnce claims, processes, moves file to processed/ and updates metrics without extra scan")
    void drainOnceProcessesClaimedFileAndUpdatesMetrics() {
        IncomingInterface incoming = incomingFile("order_1.xml");
        ClaimedInterface claimed = claimedFile("order_1.xml");

        when(storage.listReadyIncoming(Duration.ofMillis(3_000L))).thenReturn(List.of(incoming));
        when(storage.tryClaimAndRead(incoming, INSTANCE_ID)).thenReturn(ClaimReadResult.ready(claimed, SAMPLE_XML));

        DrainOutcome outcome = poller.drainOnce();
        poller.stop();

        assertEquals(DrainOutcome.IDLE, outcome);
        verify(processor).process(claimed, SAMPLE_XML);
        verify(storage).moveToProcessed(claimed);
        assertEquals(0, metrics.backlogCount());
        assertEquals(0, metrics.activeWorkers());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
        assertEquals(1L, meterRegistry.get(RuntimeMetrics.PROCESSING_DURATION_METRIC).timer().count());
    }

    @Test
    @DisplayName("drainOnce skips redundant moveToProcessed when processor already finalized converted output")
    void drainOnceSkipsMoveToProcessedWhenProcessorHandlesFinalization() {
        IncomingInterface incoming = incomingFile("order_converted.xml");
        ClaimedInterface claimed = claimedFile("order_converted.xml");

        when(processor.handlesProcessedFinalization()).thenReturn(true);
        when(storage.listReadyIncoming(Duration.ofMillis(3_000L))).thenReturn(List.of(incoming));
        when(storage.tryClaimAndRead(incoming, INSTANCE_ID)).thenReturn(ClaimReadResult.ready(claimed, SAMPLE_XML));

        DrainOutcome outcome = poller.drainOnce();
        poller.stop();

        assertEquals(DrainOutcome.IDLE, outcome);
        verify(processor).process(claimed, SAMPLE_XML);
        verify(storage, never()).moveToProcessed(any());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
    }

    @Test
    @DisplayName("WORKERS_BUSY skips SFTP scans immediately, but refreshes backlog gauge after baseIntervalMs")
    void workersBusySkipsImmediateScanAndRefreshesBacklogAfterBaseInterval() throws Exception {
        InterfacePoller singleWorkerPoller = new InterfacePoller(
                storage, processor, defaultProperties(0L, 1), metrics, taskScheduler, workerExecutor, clock);
        IncomingInterface incoming = incomingFile("slow.xml");
        ClaimedInterface claimed = claimedFile("slow.xml");

        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        when(storage.listReadyIncoming(any()))
                .thenReturn(List.of(incoming))
                .thenReturn(List.of(incomingFile("q1.xml"), incomingFile("q2.xml"), incomingFile("q3.xml")));
        when(storage.tryClaimAndRead(incoming, INSTANCE_ID)).thenReturn(ClaimReadResult.ready(claimed, SAMPLE_XML));
        doAnswer(inv -> {
            workerStarted.countDown();
            releaseWorker.await(5, TimeUnit.SECONDS);
            return null;
        }).when(processor).process(eq(claimed), any());

        try {
            assertEquals(DrainOutcome.WORKERS_BUSY, singleWorkerPoller.drainOnce());
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));

            // Within baseIntervalMs: zero extra SFTP scan!
            assertEquals(DrainOutcome.WORKERS_BUSY, singleWorkerPoller.drainOnce());
            verify(storage, times(1)).listReadyIncoming(any());

            // After baseIntervalMs (5s): refreshes backlog gauge so KEDA/HPA sees queued burst!
            clock.advance(Duration.ofSeconds(5));
            assertEquals(DrainOutcome.WORKERS_BUSY, singleWorkerPoller.drainOnce());
            verify(storage, times(2)).listReadyIncoming(any());
            assertEquals(3, metrics.backlogCount());
        } finally {
            releaseWorker.countDown();
            singleWorkerPoller.stop();
        }
    }

    @Test
    @DisplayName("drainOnce subtracts files already claimed by other pods from backlog metric")
    void drainOnceSkipsAlreadyClaimedFileAndUpdatesBacklog() {
        IncomingInterface incoming = incomingFile("order_1.xml");
        when(storage.listReadyIncoming(any())).thenReturn(List.of(incoming));
        when(storage.tryClaimAndRead(incoming, INSTANCE_ID)).thenReturn(ClaimReadResult.alreadyClaimed());

        DrainOutcome outcome = poller.drainOnce();
        poller.stop();

        assertEquals(DrainOutcome.IDLE, outcome);
        assertEquals(0, metrics.backlogCount());
        assertEquals(0L, meterRegistry.get(RuntimeMetrics.PROCESSING_DURATION_METRIC).timer().count());
        verify(storage, never()).readBytes(any());
        verify(processor, never()).process(any(), any());
    }

    @Test
    @DisplayName("drainOnce isolates processing errors, writes a readable reason and quarantines oversized files")
    void drainOnceIsolatesFailuresPerFile() {
        IncomingInterface badIncoming = incomingFile("bad.xml");
        IncomingInterface oversizedIncoming = incomingFile("huge.xml");
        IncomingInterface goodIncoming = incomingFile("good.xml");
        ClaimedInterface badClaimed = claimedFile("bad.xml");
        ClaimedInterface oversizedClaimed = claimedFile("huge.xml");
        ClaimedInterface goodClaimed = claimedFile("good.xml");

        when(storage.listReadyIncoming(any())).thenReturn(List.of(badIncoming, oversizedIncoming, goodIncoming));
        when(storage.tryClaimAndRead(badIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.ready(badClaimed, SAMPLE_XML));
        when(storage.tryClaimAndRead(oversizedIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.payloadTooLarge(
                        oversizedClaimed, new InterfacePayloadTooLargeException("Exceeds 25MB limit")));
        when(storage.tryClaimAndRead(goodIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.ready(goodClaimed, SAMPLE_XML));
        doThrow(new NullPointerException()).when(processor).process(eq(badClaimed), any());

        poller.drainOnce();
        poller.stop();

        verify(storage).moveToError(badClaimed, "Onverwachte fout bij het verwerken (NullPointerException)");
        verify(storage).moveToError(oversizedClaimed, "Interface is te groot om te verwerken (Exceeds 25MB limit)");
        verify(storage).moveToProcessed(goodClaimed);
        assertEquals(2.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
    }

    @Test
    @DisplayName("Transient readBytes or moveToProcessed SFTP errors record storage metric without moving to error/")
    void transientStorageErrorsRecordMetricWithoutQuarantine() {
        IncomingInterface readFailIncoming = incomingFile("read_blip.xml");
        IncomingInterface moveFailIncoming = incomingFile("move_blip.xml");
        ClaimedInterface readFailClaimed = claimedFile("read_blip.xml");
        ClaimedInterface moveFailClaimed = claimedFile("move_blip.xml");

        when(storage.listReadyIncoming(any())).thenReturn(List.of(readFailIncoming, moveFailIncoming));
        when(storage.tryClaimAndRead(readFailIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.transientReadFailure(
                        readFailClaimed, new RuntimeStorageException("SFTP timeout")));
        when(storage.tryClaimAndRead(moveFailIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.ready(moveFailClaimed, SAMPLE_XML));
        doThrow(new RuntimeStorageException("SFTP reset")).when(storage).moveToProcessed(moveFailClaimed);

        poller.drainOnce();
        poller.stop();

        verify(storage, never()).moveToError(any(), any());
        verify(processor, never()).process(eq(readFailClaimed), any());
        verify(processor).process(moveFailClaimed, SAMPLE_XML);
        assertEquals(2.0, meterRegistry.get(RuntimeMetrics.STORAGE_ERRORS_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
    }

    @Test
    @DisplayName("Transient SharedStorageException leaves file in processing/ while MappingPackageNotFoundException moves to error/")
    void sharedStorageErrorIsTransientWhileMissingPackageMovesToError() {
        IncomingInterface outageIncoming = incomingFile("shared_blip.xml");
        IncomingInterface missingPkgIncoming = incomingFile("no_package.xml");
        ClaimedInterface outageClaimed = claimedFile("shared_blip.xml");
        ClaimedInterface missingPkgClaimed = claimedFile("no_package.xml");

        when(storage.listReadyIncoming(any())).thenReturn(List.of(outageIncoming, missingPkgIncoming));
        when(storage.tryClaimAndRead(outageIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.ready(outageClaimed, SAMPLE_XML));
        when(storage.tryClaimAndRead(missingPkgIncoming, INSTANCE_ID))
                .thenReturn(ClaimReadResult.ready(missingPkgClaimed, SAMPLE_XML));
        doThrow(new SharedStorageException("sftp-shared restarted")).when(processor).process(eq(outageClaimed), any());
        doThrow(new MappingPackageNotFoundException("No outbound mapping package found"))
                .when(processor).process(eq(missingPkgClaimed), any());

        poller.drainOnce();
        poller.stop();

        verify(storage, never()).moveToError(eq(outageClaimed), any());
        verify(storage, never()).moveToProcessed(outageClaimed);
        verify(storage).moveToError(missingPkgClaimed,
                "Geen actief mapping package voor deze klant en dit type (No outbound mapping package found)");
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.STORAGE_ERRORS_METRIC).counter().count());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
    }

    @Test
    @DisplayName("claim exceptions, executor rejections and moveToError failures release worker slots cleanly")
    void errorPathsReleaseWorkerSlotsAndSurvive() {
        ExecutorService rejectingExecutor = mock(ExecutorService.class);
        doThrow(new RejectedExecutionException("shutting down")).when(rejectingExecutor).execute(any());

        InterfacePoller rejectingPoller = new InterfacePoller(
                storage, processor, defaultProperties(0L, 2), metrics, taskScheduler, rejectingExecutor, clock);
        IncomingInterface f1 = incomingFile("f1.xml");
        IncomingInterface f2 = incomingFile("f2.xml");
        when(storage.listReadyIncoming(any())).thenReturn(List.of(f1, f2));

        DrainOutcome outcome = rejectingPoller.drainOnce();
        rejectingPoller.stop();

        assertEquals(DrainOutcome.IDLE, outcome);
        assertEquals(0, metrics.activeWorkers());

        IncomingInterface claimErr = incomingFile("claim_err.xml");
        IncomingInterface bad = incomingFile("bad2.xml");
        ClaimedInterface badClaimed = claimedFile("bad2.xml");
        when(storage.listReadyIncoming(any())).thenReturn(List.of(claimErr, bad));
        when(storage.tryClaimAndRead(claimErr, INSTANCE_ID)).thenThrow(new RuntimeStorageException("claim error"));
        when(storage.tryClaimAndRead(bad, INSTANCE_ID)).thenReturn(ClaimReadResult.ready(badClaimed, SAMPLE_XML));
        doThrow(new IllegalStateException("invalid")).when(processor).process(eq(badClaimed), any());
        doThrow(new RuntimeStorageException("disk full")).when(storage).moveToError(eq(badClaimed), any());

        poller.drainOnce();
        poller.stop();
        assertEquals(0, metrics.activeWorkers());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
    }

    @Test
    @DisplayName("nextDelayMs drains immediately on full batch and applies jitter while idle")
    void nextDelayUsesDrainLoopAndIdleJitter() {
        assertEquals(0L, poller.nextDelayMs(DrainOutcome.DRAINED));
        assertEquals(InterfacePoller.BUSY_RETRY_DELAY_MS, poller.nextDelayMs(DrainOutcome.WORKERS_BUSY));

        for (int i = 0; i < 25; i++) {
            long idleDelay = poller.nextDelayMs(DrainOutcome.IDLE);
            assertTrue(idleDelay >= 5_000L && idleDelay <= 6_500L,
                    "Expected idle delay in [5000, 6500], got " + idleDelay);
        }

        InterfacePoller zeroJitterPoller = new InterfacePoller(
                storage, processor, defaultProperties(0L, 4), metrics, taskScheduler, workerExecutor, clock);
        assertEquals(5_000L, zeroJitterPoller.computeIdleDelayMs());
    }

    @Test
    @DisplayName("SmartLifecycle start/stop schedules, handles outages and records poll errors")
    void lifecycleSchedulesHandlesOutagesAndStopsCleanly() {
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        when(taskScheduler.schedule(any(Runnable.class), any(Instant.class))).thenAnswer(inv -> future);
        when(storage.listReadyIncoming(any())).thenThrow(new RuntimeStorageException("SFTP offline"));
        when(storage.recoverStaleClaims(any())).thenThrow(new RuntimeStorageException("SFTP offline"));

        assertFalse(poller.isRunning());
        assertEquals(Integer.MAX_VALUE, poller.getPhase());

        poller.start();
        assertTrue(poller.isRunning());
        poller.pollAndReschedule();
        poller.recoverStaleAndReschedule();
        poller.stop();

        assertFalse(poller.isRunning());
        assertEquals(2.0, meterRegistry.get(RuntimeMetrics.POLL_ERRORS_METRIC).counter().count());
        verify(taskScheduler, times(4)).schedule(any(Runnable.class), any(Instant.class));
        verify(future, times(2)).cancel(false);
    }

    @Test
    @DisplayName("recoverStaleOnce delegates timeout to storage")
    void recoverStaleOnceDelegatesToStorage() {
        when(storage.recoverStaleClaims(Duration.ofMillis(300_000L))).thenReturn(2);

        assertEquals(2, poller.recoverStaleOnce());
        verify(storage).recoverStaleClaims(Duration.ofMillis(300_000L));
    }

    @Test
    @DisplayName("Transient RuntimeStorageException during processing leaves file in processing/ for recovery")
    void transientRuntimeStorageErrorDuringProcessingLeavesFileInProcessing() {
        IncomingInterface incoming = incomingFile("order_downstream_glitch.xml");
        ClaimedInterface claimed = claimedFile("order_downstream_glitch.xml");
        when(storage.listReadyIncoming(any())).thenReturn(List.of(incoming));
        when(storage.tryClaimAndRead(incoming, INSTANCE_ID)).thenReturn(ClaimReadResult.ready(claimed, SAMPLE_XML));
        doThrow(new RuntimeStorageException("downstream SFTP temporarily unreachable"))
                .when(processor).process(eq(claimed), any());

        poller.drainOnce();
        poller.stop();

        verify(storage, never()).moveToProcessed(any());
        verify(storage, never()).moveToError(any(), any());
        assertEquals(1.0, meterRegistry.get(RuntimeMetrics.STORAGE_ERRORS_METRIC).counter().count());
        assertEquals(0.0, meterRegistry.get(RuntimeMetrics.FILES_FAILED_METRIC).counter().count());
    }

    @Test
    @DisplayName("Candidate buffer drains multiple worker waves from a single SFTP scan and refreshes after TTL")
    void candidateBufferAvoidsRedundantScansAndRefreshesAfterTtl() throws Exception {
        RuntimePollerProperties props = new RuntimePollerProperties(
                true, 5_000L, 0L, 3_000L, 2, 300_000L, 60_000L, 5, INSTANCE_ID, 500, 0, 10_000L
        );

        IncomingInterface f1 = incomingFile("f1.xml");
        IncomingInterface f2 = incomingFile("f2.xml");
        IncomingInterface f3 = incomingFile("f3.xml");
        IncomingInterface f4 = incomingFile("f4.xml");

        CountDownLatch wave1Started = new CountDownLatch(2);
        CountDownLatch releaseWave1 = new CountDownLatch(1);
        ExecutorService asyncExec = Executors.newFixedThreadPool(2);
        InterfacePoller asyncPoller = new InterfacePoller(
                storage, processor, props, metrics, taskScheduler, asyncExec, clock);

        when(storage.listReadyIncoming(any())).thenReturn(List.of(f1, f2, f3, f4));
        for (IncomingInterface f : List.of(f1, f2, f3, f4)) {
            ClaimedInterface c = claimedFile(f.filename());
            when(storage.tryClaimAndRead(f, INSTANCE_ID)).thenReturn(ClaimReadResult.ready(c, SAMPLE_XML));
        }
        doAnswer(inv -> {
            ClaimedInterface c = inv.getArgument(0);
            if ("f1.xml".equals(c.filename()) || "f2.xml".equals(c.filename())) {
                wave1Started.countDown();
                releaseWave1.await(5, TimeUnit.SECONDS);
            }
            return null;
        }).when(processor).process(any(), any());

        try {
            // Wave 1 scans SFTP once, claims f1+f2, buffers f3+f4
            assertEquals(DrainOutcome.WORKERS_BUSY, asyncPoller.drainOnce());
            assertTrue(wave1Started.await(5, TimeUnit.SECONDS));
            assertEquals(2, metrics.backlogCount());
            verify(storage, times(1)).listReadyIncoming(any());

            // Release wave 1 so slots free up; wave 2 pops f3+f4 from buffer with ZERO extra SFTP scan!
            releaseWave1.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (metrics.activeWorkers() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            asyncPoller.drainOnce();
            asyncPoller.stop();

            verify(storage, times(1)).listReadyIncoming(any());
            assertEquals(4.0, meterRegistry.get(RuntimeMetrics.FILES_PROCESSED_METRIC).counter().count());
        } finally {
            releaseWave1.countDown();
            asyncPoller.stop();
            asyncExec.shutdownNow();
        }
    }

    @Test
    @DisplayName("shuffleWithinWindows preserves FIFO window boundaries and respects disabled window size")
    void shuffleWithinWindowsPreservesWindowBoundaries() {
        List<IncomingInterface> ordered = List.of(
                incomingFile("w1_a.xml"), incomingFile("w1_b.xml"),
                incomingFile("w2_a.xml"), incomingFile("w2_b.xml")
        );

        assertEquals(ordered, InterfacePoller.shuffleWithinWindows(ordered, 0));
        assertEquals(ordered, InterfacePoller.shuffleWithinWindows(ordered, 1));

        List<IncomingInterface> shuffled = InterfacePoller.shuffleWithinWindows(ordered, 2);
        assertEquals(4, shuffled.size());
        assertTrue(shuffled.subList(0, 2).containsAll(ordered.subList(0, 2)),
                "First window must stay ahead of second window");
        assertTrue(shuffled.subList(2, 4).containsAll(ordered.subList(2, 4)),
                "Second window must stay behind first window");
    }

    @Test
    @DisplayName("Full batch claimed by peer pods returns DRAINED (not IDLE) and preserves overflow backlog gauge")
    void fullBatchClaimedByPeersReturnsDrainedAndReportsOverflowBacklog() {
        List<IncomingInterface> batch = List.of(
                incomingFile("b1.xml"), incomingFile("b2.xml"),
                incomingFile("b3.xml"), incomingFile("b4.xml")
        );
        ExecutorService directExecutor = mock(ExecutorService.class);
        doAnswer(inv -> {
            inv.getArgument(0, Runnable.class).run();
            return null;
        }).when(directExecutor).execute(any());
        InterfacePoller directPoller = new InterfacePoller(
                storage, processor, defaultProperties(0L, 4), metrics, taskScheduler, directExecutor, clock);
        when(storage.listReadyIncoming(any())).thenReturn(batch);
        when(storage.lastObservedBacklogCount()).thenReturn(2_500);
        when(storage.tryClaimAndRead(any(), eq(INSTANCE_ID))).thenReturn(ClaimReadResult.alreadyClaimed());

        DrainOutcome outcome = directPoller.drainOnce();

        assertEquals(DrainOutcome.DRAINED, outcome);
        assertEquals(2_496, metrics.backlogCount());
    }

    @Test
    @DisplayName("Structured logs emit INFO on success, WARN without stack trace on expected errors, and ERROR with stack trace on unexpected bugs")
    void structuredLogsDistinguishSuccessExpectedRejectionTransientAndUnexpectedError() {
        Logger pollerLogger = (Logger) LoggerFactory.getLogger(InterfacePoller.class);
        Level originalLevel = pollerLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        pollerLogger.setLevel(Level.INFO);
        pollerLogger.addAppender(appender);

        try {
            IncomingInterface okIncoming = incomingFile("ok.xml");
            IncomingInterface invalidXmlIncoming = incomingFile("bad_xml.xml");
            IncomingInterface transientIncoming = incomingFile("sftp_blip.xml");
            IncomingInterface bugIncoming = incomingFile("bug.xml");

            ClaimedInterface okClaimed = claimedFile("ok.xml");
            ClaimedInterface invalidXmlClaimed = claimedFile("bad_xml.xml");
            ClaimedInterface transientClaimed = claimedFile("sftp_blip.xml");
            ClaimedInterface bugClaimed = claimedFile("bug.xml");

            when(storage.listReadyIncoming(any()))
                    .thenReturn(List.of(okIncoming, invalidXmlIncoming, transientIncoming, bugIncoming));
            when(storage.tryClaimAndRead(okIncoming, INSTANCE_ID))
                    .thenReturn(ClaimReadResult.ready(okClaimed, SAMPLE_XML));
            when(storage.tryClaimAndRead(invalidXmlIncoming, INSTANCE_ID))
                    .thenReturn(ClaimReadResult.ready(invalidXmlClaimed, SAMPLE_XML));
            when(storage.tryClaimAndRead(transientIncoming, INSTANCE_ID))
                    .thenReturn(ClaimReadResult.transientReadFailure(
                            transientClaimed, new RuntimeStorageException("NFS glitch")));
            when(storage.tryClaimAndRead(bugIncoming, INSTANCE_ID))
                    .thenReturn(ClaimReadResult.ready(bugClaimed, SAMPLE_XML));

            doThrow(new InvalidXmlException("Premature end of file"))
                    .when(processor).process(eq(invalidXmlClaimed), any());
            doThrow(new NullPointerException("unexpected null"))
                    .when(processor).process(eq(bugClaimed), any());

            poller.drainOnce();
            poller.stop();

            ILoggingEvent okLog = findLogContaining(appender.list, "event=interface_processed");
            assertEquals(Level.INFO, okLog.getLevel());
            assertTrue(okLog.getFormattedMessage().contains("customer=nouryon type=outbound file=ok.xml"));
            assertTrue(okLog.getFormattedMessage().contains("destination=processed"));
            assertNull(okLog.getThrowableProxy(), "Success log must not attach a throwable");

            ILoggingEvent rejectedLog = findLogContaining(appender.list, "event=interface_rejected");
            assertEquals(Level.WARN, rejectedLog.getLevel());
            assertTrue(rejectedLog.getFormattedMessage().contains("file=bad_xml.xml"));
            assertTrue(rejectedLog.getFormattedMessage().contains("code=INVALID_XML"));
            assertTrue(rejectedLog.getFormattedMessage().contains("destination=error"));
            assertNull(rejectedLog.getThrowableProxy(), "Expected XML rejection must not dump a stack trace");

            ILoggingEvent deferredLog = findLogContaining(appender.list, "event=interface_deferred");
            assertEquals(Level.WARN, deferredLog.getLevel());
            assertTrue(deferredLog.getFormattedMessage().contains("file=sftp_blip.xml"));
            assertTrue(deferredLog.getFormattedMessage().contains("code=TRANSIENT_STORAGE_ERROR"));
            assertTrue(deferredLog.getFormattedMessage().contains("destination=processing"));
            assertNull(deferredLog.getThrowableProxy(), "Transient SFTP error must not dump a stack trace");

            ILoggingEvent errorLog = findLogContaining(appender.list, "event=interface_error");
            assertEquals(Level.ERROR, errorLog.getLevel());
            assertTrue(errorLog.getFormattedMessage().contains("file=bug.xml"));
            assertTrue(errorLog.getFormattedMessage().contains("code=UNEXPECTED_ERROR"));
            assertTrue(errorLog.getFormattedMessage().contains("exception=NullPointerException"));
            assertNotNull(errorLog.getThrowableProxy(), "Unexpected runtime bugs must preserve stack trace");
        } finally {
            pollerLogger.detachAppender(appender);
            pollerLogger.setLevel(originalLevel);
        }
    }

    private static ILoggingEvent findLogContaining(List<ILoggingEvent> events, String needle) {
        return events.stream()
                .filter(event -> event.getFormattedMessage().contains(needle))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected log containing: " + needle));
    }

    private RuntimePollerProperties defaultProperties(long maxJitterMs, int concurrency) {
        return new RuntimePollerProperties(
                true, 5_000L, maxJitterMs, 3_000L, concurrency, 300_000L, 60_000L, 5, INSTANCE_ID
        );
    }

    private IncomingInterface incomingFile(String name) {
        return new IncomingInterface(
                CUSTOMER, MESSAGE_TYPE, name, INCOMING_DIR + "/" + name, Instant.EPOCH
        );
    }

    private ClaimedInterface claimedFile(String name) {
        return new ClaimedInterface(
                CUSTOMER, MESSAGE_TYPE, name, PROCESSING_DIR + "/" + name + ".processing"
        );
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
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
            return current;
        }
    }
}
