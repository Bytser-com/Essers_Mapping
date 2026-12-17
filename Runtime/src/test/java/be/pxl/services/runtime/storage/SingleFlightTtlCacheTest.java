package be.pxl.services.runtime.storage;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SingleFlightTtlCacheTest {

    @Test
    @DisplayName("Caches values until TTL expires and reloads once expired")
    void cachesUntilTtlExpires() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        SingleFlightTtlCache<String, String> cache = new SingleFlightTtlCache<>(
                clock, 10_000L, 16, IllegalStateException::new, RuntimeException::new);
        AtomicInteger loads = new AtomicInteger();

        assertEquals("v1", cache.getOrLoad("k1", () -> "v" + loads.incrementAndGet()));
        clock.advance(Duration.ofSeconds(9));
        assertEquals("v1", cache.getOrLoad("k1", () -> "v" + loads.incrementAndGet()));
        assertEquals(1, loads.get());

        clock.advance(Duration.ofSeconds(1));
        assertEquals("v2", cache.getOrLoad("k1", () -> "v" + loads.incrementAndGet()));
        assertEquals(2, loads.get());
    }

    @Test
    @DisplayName("Bypasses cache completely when ttlMs <= 0")
    void bypassesCacheWhenDisabled() {
        SingleFlightTtlCache<String, Integer> cache = new SingleFlightTtlCache<>(
                Clock.systemUTC(), 0L, 16, IllegalStateException::new, RuntimeException::new);
        AtomicInteger loads = new AtomicInteger();

        assertEquals(1, cache.getOrLoad("k", loads::incrementAndGet));
        assertEquals(2, cache.getOrLoad("k", loads::incrementAndGet));
    }

    @Test
    @DisplayName("Coalesces concurrent misses for the same key into a single loader call")
    void coalescesConcurrentMisses() throws Exception {
        SingleFlightTtlCache<String, String> cache = new SingleFlightTtlCache<>(
                Clock.systemUTC(), 30_000L, 16, IllegalStateException::new, RuntimeException::new);
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> cache.getOrLoad("shared", () -> {
                    loads.incrementAndGet();
                    loaderEntered.countDown();
                    try {
                        assertTrue(releaseLoader.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return "loaded-once";
                })));
            }
            assertTrue(loaderEntered.await(5, TimeUnit.SECONDS));
            releaseLoader.countDown();

            for (Future<String> future : futures) {
                assertEquals("loaded-once", future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loads.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Evicts least-recently-used entries when capacity is reached")
    void evictsLeastRecentlyUsedEntriesAtCapacity() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        SingleFlightTtlCache<String, String> cache = new SingleFlightTtlCache<>(
                clock, 60_000L, 4, IllegalStateException::new, RuntimeException::new);
        AtomicInteger loads = new AtomicInteger();

        cache.getOrLoad("a", () -> "a-" + loads.incrementAndGet());
        cache.getOrLoad("b", () -> "b-" + loads.incrementAndGet());
        cache.getOrLoad("c", () -> "c-" + loads.incrementAndGet());
        cache.getOrLoad("d", () -> "d-" + loads.incrementAndGet());

        // Touch 'a' so 'b' becomes the oldest unused entry
        assertEquals("a-1", cache.getOrLoad("a", () -> "unexpected"));
        // Inserting 'e' triggers eviction of 1 LRU entry ('b')
        cache.getOrLoad("e", () -> "e-" + loads.incrementAndGet());

        assertEquals("a-1", cache.getOrLoad("a", () -> "unexpected"));
        assertEquals("b-6", cache.getOrLoad("b", () -> "b-" + loads.incrementAndGet()));
    }

    @Test
    @DisplayName("Propagates loader exceptions without caching failed lookups")
    void propagatesExceptionsWithoutCaching() {
        SingleFlightTtlCache<String, String> cache = new SingleFlightTtlCache<>(
                Clock.systemUTC(), 30_000L, 16, IllegalStateException::new, RuntimeException::new);

        assertThrows(IllegalArgumentException.class,
                () -> cache.getOrLoad("bad", () -> {
                    throw new IllegalArgumentException("boom");
                }));
        assertEquals("recovered", cache.getOrLoad("bad", () -> "recovered"));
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
