package dev.ttlcache;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * A thread-safe, in-memory cache with per-entry time-to-live (TTL) and
 * least-recently-used (LRU) eviction.
 *
 * <p>Design notes:
 * <ul>
 *   <li>Backed by a {@link LinkedHashMap} in access-order mode, which gives
 *       O(1) LRU tracking without a separate linked list.</li>
 *   <li>Expiry is enforced lazily on read (no background thread required),
 *       with an optional {@link #purgeExpired()} for proactive cleanup.</li>
 *   <li>All public methods are guarded by intrinsic locking on the map.
 *       For a graduate-level utility this favours correctness and
 *       readability over lock-free complexity.</li>
 * </ul>
 *
 * <p>Example:
 * <pre>{@code
 * TtlCache<String, User> cache = TtlCache.builder()
 *         .maxSize(1_000)
 *         .defaultTtl(Duration.ofMinutes(5))
 *         .build();
 *
 * User u = cache.getOrCompute("user:42", key -> userRepository.load(key));
 * }</pre>
 *
 * @param <K> key type
 * @param <V> value type
 */
public final class TtlCache<K, V> {

    /** Internal wrapper pairing a value with its expiry timestamp. */
    private static final class Entry<V> {
        final V value;
        final long expiresAtNanos; // Long.MAX_VALUE means "never expires"

        Entry(V value, long expiresAtNanos) {
            this.value = value;
            this.expiresAtNanos = expiresAtNanos;
        }

        boolean isExpired(long nowNanos) {
            return nowNanos >= expiresAtNanos;
        }
    }

    private final LinkedHashMap<K, Entry<V>> map;
    private final int maxSize;
    private final long defaultTtlNanos;
    private final Ticker ticker;

    private long hits;
    private long misses;
    private long evictions;
    private long expirations;

    private TtlCache(Builder builder) {
        this.maxSize = builder.maxSize;
        this.defaultTtlNanos = builder.defaultTtl == null
                ? Long.MAX_VALUE
                : builder.defaultTtl.toNanos();
        this.ticker = builder.ticker;

        // accessOrder = true turns the LinkedHashMap into an LRU structure:
        // every get/put moves the entry to the tail, so the head is always
        // the least recently used entry.
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, TtlCache.Entry<V>> eldest) {
                boolean evict = size() > TtlCache.this.maxSize;
                if (evict) {
                    evictions++;
                }
                return evict;
            }
        };
    }

    /** Creates a new builder with sensible defaults. */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Associates {@code value} with {@code key} using the cache's default TTL.
     */
    public void put(K key, V value) {
        put(key, value, null);
    }

    /**
     * Associates {@code value} with {@code key} using an entry-specific TTL,
     * overriding the cache default. A null {@code ttl} falls back to the default.
     */
    public void put(K key, V value, Duration ttl) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(value, "value must not be null");
        long ttlNanos = ttl == null ? defaultTtlNanos : ttl.toNanos();
        long expiresAt = ttlNanos == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : safeAdd(ticker.nanos(), ttlNanos);
        synchronized (map) {
            map.put(key, new Entry<>(value, expiresAt));
        }
    }

    /**
     * Returns the value for {@code key}, or an empty Optional if absent or expired.
     * Expired entries are removed as a side effect.
     */
    public Optional<V> get(K key) {
        Objects.requireNonNull(key, "key must not be null");
        synchronized (map) {
            Entry<V> entry = map.get(key);
            if (entry == null) {
                misses++;
                return Optional.empty();
            }
            if (entry.isExpired(ticker.nanos())) {
                map.remove(key);
                expirations++;
                misses++;
                return Optional.empty();
            }
            hits++;
            return Optional.of(entry.value);
        }
    }

    /**
     * Returns the cached value for {@code key}, computing and caching it via
     * {@code loader} on a miss. The loader must not return null.
     *
     * <p>Note: the loader is invoked outside the cache lock to avoid blocking
     * other readers during a slow load (e.g. a database call). This means two
     * threads missing simultaneously may both compute; last write wins. That
     * trade-off (briefly duplicated work over lock contention) is the same one
     * made by many production caches.
     */
    public V getOrCompute(K key, Function<? super K, ? extends V> loader) {
        Objects.requireNonNull(loader, "loader must not be null");
        Optional<V> existing = get(key);
        if (existing.isPresent()) {
            return existing.get();
        }
        V computed = Objects.requireNonNull(loader.apply(key),
                "loader must not return null");
        put(key, computed);
        return computed;
    }

    /** Removes {@code key} if present. Returns true if an entry was removed. */
    public boolean invalidate(K key) {
        Objects.requireNonNull(key, "key must not be null");
        synchronized (map) {
            return map.remove(key) != null;
        }
    }

    /** Removes all entries. */
    public void clear() {
        synchronized (map) {
            map.clear();
        }
    }

    /**
     * Proactively removes every expired entry and returns how many were removed.
     * Useful to call periodically if the cache holds large values and lazy
     * expiry-on-read is not enough to bound memory.
     */
    public int purgeExpired() {
        long now = ticker.nanos();
        synchronized (map) {
            int before = map.size();
            map.values().removeIf(e -> e.isExpired(now));
            int removed = before - map.size();
            expirations += removed;
            return removed;
        }
    }

    /** Current number of entries, including any not-yet-purged expired ones. */
    public int size() {
        synchronized (map) {
            return map.size();
        }
    }

    /** Returns an immutable snapshot of cache statistics. */
    public CacheStats stats() {
        synchronized (map) {
            return new CacheStats(hits, misses, evictions, expirations, map.size());
        }
    }

    /** Overflow-safe addition for expiry timestamps. */
    private static long safeAdd(long a, long b) {
        long r = a + b;
        return ((a ^ r) & (b ^ r)) < 0 ? Long.MAX_VALUE : r;
    }

    /**
     * Abstraction over the clock so tests can simulate the passage of time
     * deterministically instead of calling Thread.sleep().
     */
    @FunctionalInterface
    public interface Ticker {
        long nanos();
    }

    /** Fluent builder for {@link TtlCache}. */
    public static final class Builder {
        private int maxSize = 1_000;
        private Duration defaultTtl = null; // null = entries never expire by default
        private Ticker ticker = System::nanoTime;

        private Builder() {
        }

        /** Maximum number of entries before LRU eviction kicks in. Must be positive. */
        public Builder maxSize(int maxSize) {
            if (maxSize <= 0) {
                throw new IllegalArgumentException("maxSize must be positive, got " + maxSize);
            }
            this.maxSize = maxSize;
            return this;
        }

        /** Default TTL applied to entries inserted without an explicit TTL. */
        public Builder defaultTtl(Duration defaultTtl) {
            Objects.requireNonNull(defaultTtl, "defaultTtl must not be null");
            if (defaultTtl.isNegative() || defaultTtl.isZero()) {
                throw new IllegalArgumentException("defaultTtl must be positive, got " + defaultTtl);
            }
            this.defaultTtl = defaultTtl;
            return this;
        }

        /** Injects a custom time source. Intended for deterministic tests. */
        public Builder ticker(Ticker ticker) {
            this.ticker = Objects.requireNonNull(ticker, "ticker must not be null");
            return this;
        }

        public <K, V> TtlCache<K, V> build() {
            return new TtlCache<>(this);
        }
    }
}
