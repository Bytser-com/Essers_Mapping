package be.pxl.services.runtime.storage;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Bounded in-memory TTL cache with LRU eviction and single-flight stampede protection.
 * Concurrent cache misses for the same key share a single upstream load.
 */
final class SingleFlightTtlCache<K, V> {

    private final Clock clock;
    private final long ttlMs;
    private final int maxEntries;
    private final Function<K, RuntimeException> interruptedExceptionFactory;
    private final Function<Throwable, RuntimeException> unexpectedCauseWrapper;

    private final ConcurrentHashMap<K, CacheEntry<V>> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<K, CompletableFuture<V>> inFlight = new ConcurrentHashMap<>();
    private final AtomicLong accessSequence = new AtomicLong(0);

    SingleFlightTtlCache(
            Clock clock,
            long ttlMs,
            int maxEntries,
            Function<K, RuntimeException> interruptedExceptionFactory,
            Function<Throwable, RuntimeException> unexpectedCauseWrapper
    ) {
        this.clock = clock;
        this.ttlMs = ttlMs;
        this.maxEntries = maxEntries;
        this.interruptedExceptionFactory = interruptedExceptionFactory;
        this.unexpectedCauseWrapper = unexpectedCauseWrapper;
    }

    V getOrLoad(K key, Supplier<V> loader) {
        if (ttlMs <= 0) {
            return loader.get();
        }
        CacheEntry<V> cached = entries.get(key);
        if (cached != null && cached.isValid(clock.instant())) {
            cached.touch(accessSequence.incrementAndGet());
            return cached.value();
        }
        return loadWithSingleFlight(key, loader);
    }

    // Coalesces concurrent cache misses for the same key onto one CompletableFuture so a burst of
    // worker threads triggers only a single SFTP lookup ("single-flight").
    private V loadWithSingleFlight(K key, Supplier<V> loader) {
        CompletableFuture<V> ownFuture = new CompletableFuture<>();
        CompletableFuture<V> existing = inFlight.putIfAbsent(key, ownFuture);
        if (existing != null) {
            return awaitInFlight(existing);
        }
        boolean completed = false;
        try {
            V loaded = loader.get();
            store(key, loaded);
            ownFuture.complete(loaded);
            completed = true;
            return loaded;
        } catch (RuntimeException ex) {
            ownFuture.completeExceptionally(ex);
            completed = true;
            throw ex;
        } finally {
            // Also complete exceptionally on Error/interruption so waiting callers never hang forever.
            if (!completed) {
                ownFuture.completeExceptionally(interruptedExceptionFactory.apply(key));
            }
            inFlight.remove(key, ownFuture);
        }
    }

    private V awaitInFlight(CompletableFuture<V> future) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw unexpectedCauseWrapper.apply(cause);
        }
    }

    // Keeps the cache bounded: first purge expired entries, then evict the oldest 25% by LRU
    // access sequence to avoid running an eviction pass on every single insert.
    private void store(K key, V value) {
        Instant now = clock.instant();
        if (entries.size() >= maxEntries && !entries.containsKey(key)) {
            entries.entrySet().removeIf(entry -> !entry.getValue().isValid(now));
            if (entries.size() >= maxEntries) {
                evictLeastRecentlyUsed(Math.max(1, maxEntries / 4));
            }
        }
        entries.put(key, new CacheEntry<>(value, now.plusMillis(ttlMs), accessSequence.incrementAndGet()));
    }

    private void evictLeastRecentlyUsed(int countToEvict) {
        entries.entrySet().stream()
                .sorted(Comparator.comparingLong(e -> e.getValue().lastAccessSeq()))
                .limit(countToEvict)
                .map(Map.Entry::getKey)
                .toList()
                .forEach(entries::remove);
    }

    private static final class CacheEntry<V> {

        private final V value;
        private final Instant expiresAt;
        private final AtomicLong lastAccessSeq;

        CacheEntry(V value, Instant expiresAt, long initialSeq) {
            this.value = value;
            this.expiresAt = expiresAt;
            this.lastAccessSeq = new AtomicLong(initialSeq);
        }

        V value() {
            return value;
        }

        boolean isValid(Instant now) {
            return now.isBefore(expiresAt);
        }

        void touch(long seq) {
            lastAccessSeq.set(seq);
        }

        long lastAccessSeq() {
            return lastAccessSeq.get();
        }
    }
}
