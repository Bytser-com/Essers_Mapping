package be.pxl.services.runtime.poller;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import be.pxl.services.runtime.RuntimeTestProperties;
import be.pxl.services.runtime.config.RuntimePollerProperties;
import be.pxl.services.runtime.domain.IncomingInterface;
import be.pxl.services.runtime.metrics.RuntimeMetrics;
import be.pxl.services.runtime.storage.RuntimeInterfaceStorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CandidateBufferTest {

    @Test
    @DisplayName("ensureFresh reuses buffered entries within TTL and refills once expired")
    void ensureFreshRefillsAfterTtl() {
        RuntimeInterfaceStorage storage = mock(RuntimeInterfaceStorage.class);
        RuntimeMetrics metrics = new RuntimeMetrics(new SimpleMeterRegistry());
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        RuntimePollerProperties props = new RuntimePollerProperties(
                true, 5_000L, 0L, 3_000L, 2, 300_000L, 60_000L, 5, "pod-1", 500, 0, 10_000L);
        CandidateBuffer buffer = new CandidateBuffer(storage, props, metrics, clock);

        IncomingInterface f1 = incoming("f1.xml");
        IncomingInterface f2 = incoming("f2.xml");
        IncomingInterface f3 = incoming("f3.xml");
        when(storage.listReadyIncoming(Duration.ofMillis(3_000L)))
                .thenReturn(List.of(f1, f2))
                .thenReturn(List.of(f3));

        buffer.ensureFresh();
        assertEquals(f1, buffer.pollFirst());
        buffer.updateBacklogMetric();
        assertEquals(1, metrics.backlogCount());

        // Still within 10s TTL: does not re-scan SFTP
        clock.advance(Duration.ofSeconds(5));
        buffer.ensureFresh();
        verify(storage, times(1)).listReadyIncoming(any());

        // Past 10s TTL: refills buffer
        clock.advance(Duration.ofSeconds(6));
        buffer.ensureFresh();
        verify(storage, times(2)).listReadyIncoming(any());
        assertEquals(f3, buffer.pollFirst());
        assertTrue(buffer.isEmpty());
    }

    @Test
    @DisplayName("tracks overflow backlog beyond fetched batch and resets cleanly on clear")
    void tracksOverflowBacklogAndClears() {
        RuntimeInterfaceStorage storage = mock(RuntimeInterfaceStorage.class);
        RuntimeMetrics metrics = new RuntimeMetrics(new SimpleMeterRegistry());
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
        RuntimePollerProperties props = RuntimeTestProperties.poller(5_000L, 0L, 0L, 4, 5, "pod-1");
        CandidateBuffer buffer = new CandidateBuffer(storage, props, metrics, clock);

        when(storage.listReadyIncoming(any())).thenReturn(List.of(incoming("a.xml"), incoming("b.xml")));
        when(storage.lastObservedBacklogCount()).thenReturn(100);

        buffer.ensureFresh();
        assertEquals(100, metrics.backlogCount());
        assertTrue(buffer.hasMoreWorkAfterEmptyBuffer());

        buffer.pollFirst();
        buffer.updateBacklogMetric();
        assertEquals(99, metrics.backlogCount());

        buffer.clear();
        assertTrue(buffer.isEmpty());
        assertFalse(buffer.hasMoreWorkAfterEmptyBuffer());
    }

    private static IncomingInterface incoming(String filename) {
        return new IncomingInterface(
                "nouryon", "inbound", filename, "/incoming/nouryon/inbound/" + filename, Instant.EPOCH);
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
