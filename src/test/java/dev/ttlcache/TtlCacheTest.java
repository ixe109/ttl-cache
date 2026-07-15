package dev.ttlcache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-dependency test suite. Deliberately avoids JUnit so the whole project
 * compiles and runs with nothing but a JDK:
 *
 * <pre>
 *   javac -d out $(find src -name "*.java")
 *   java -cp out dev.ttlcache.TtlCacheTest
 * </pre>
 *
 * Time-dependent behaviour is tested with a fake ticker rather than
 * Thread.sleep(), so the suite is fast and deterministic.
 */
public final class TtlCacheTest {

    /** Controllable clock: tests advance time explicitly. */
    private static final class FakeTicker implements TtlCache.Ticker {
        private final AtomicLong nanos = new AtomicLong();

        @Override
        public long nanos() {
            return nanos.get();
        }

        void advance(Duration d) {
            nanos.addAndGet(d.toNanos());
        }
    }

    private static int passed = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        run("put then get returns value", TtlCacheTest::putThenGet);
        run("missing key returns empty", TtlCacheTest::missingKey);
        run("entry expires after ttl", TtlCacheTest::entryExpires);
        run("per-entry ttl overrides default", TtlCacheTest::perEntryTtl);
        run("lru evicts least recently used", TtlCacheTest::lruEviction);
        run("get refreshes recency", TtlCacheTest::getRefreshesRecency);
        run("getOrCompute loads once on hit", TtlCacheTest::getOrCompute);
        run("invalidate removes entry", TtlCacheTest::invalidate);
        run("purgeExpired removes only stale entries", TtlCacheTest::purgeExpired);
        run("stats track hits misses and expirations", TtlCacheTest::statsTracking);
        run("null key is rejected", TtlCacheTest::nullKeyRejected);
        run("builder rejects invalid maxSize", TtlCacheTest::builderValidation);
        run("cache is safe under concurrent access", TtlCacheTest::concurrentAccess);

        System.out.printf("%n%d passed, %d failed%n", passed, failures.size());
        if (!failures.isEmpty()) {
            failures.forEach(f -> System.out.println("  FAILED: " + f));
            System.exit(1);
        }
    }

    // ---- tests -------------------------------------------------------------

    private static void putThenGet() {
        TtlCache<String, Integer> cache = TtlCache.builder().build();
        cache.put("a", 1);
        assertEquals(1, (int) cache.get("a").orElseThrow(), "value round-trips");
    }

    private static void missingKey() {
        TtlCache<String, Integer> cache = TtlCache.builder().build();
        assertTrue(cache.get("nope").isEmpty(), "absent key is empty");
    }

    private static void entryExpires() {
        FakeTicker ticker = new FakeTicker();
        TtlCache<String, String> cache = TtlCache.builder()
                .defaultTtl(Duration.ofSeconds(10))
                .ticker(ticker)
                .build();
        cache.put("k", "v");
        ticker.advance(Duration.ofSeconds(9));
        assertTrue(cache.get("k").isPresent(), "alive just before ttl");
        ticker.advance(Duration.ofSeconds(2));
        assertTrue(cache.get("k").isEmpty(), "expired just after ttl");
    }

    private static void perEntryTtl() {
        FakeTicker ticker = new FakeTicker();
        TtlCache<String, String> cache = TtlCache.builder()
                .defaultTtl(Duration.ofSeconds(5))
                .ticker(ticker)
                .build();
        cache.put("short", "v");                       // default 5s
        cache.put("long", "v", Duration.ofSeconds(60)); // override
        ticker.advance(Duration.ofSeconds(10));
        assertTrue(cache.get("short").isEmpty(), "default-ttl entry expired");
        assertTrue(cache.get("long").isPresent(), "overridden-ttl entry alive");
    }

    private static void lruEviction() {
        TtlCache<Integer, Integer> cache = TtlCache.builder().maxSize(3).build();
        cache.put(1, 1);
        cache.put(2, 2);
        cache.put(3, 3);
        cache.put(4, 4); // should evict key 1
        assertTrue(cache.get(1).isEmpty(), "oldest entry evicted");
        assertTrue(cache.get(4).isPresent(), "newest entry retained");
        assertEquals(3, cache.size(), "size capped at maxSize");
    }

    private static void getRefreshesRecency() {
        TtlCache<Integer, Integer> cache = TtlCache.builder().maxSize(3).build();
        cache.put(1, 1);
        cache.put(2, 2);
        cache.put(3, 3);
        cache.get(1);    // touch 1 so 2 becomes least recently used
        cache.put(4, 4); // should evict key 2, not 1
        assertTrue(cache.get(1).isPresent(), "recently read entry survives");
        assertTrue(cache.get(2).isEmpty(), "true LRU entry evicted");
    }

    private static void getOrCompute() {
        TtlCache<String, String> cache = TtlCache.builder().build();
        AtomicLong loads = new AtomicLong();
        for (int i = 0; i < 3; i++) {
            cache.getOrCompute("k", key -> {
                loads.incrementAndGet();
                return "computed";
            });
        }
        assertEquals(1, loads.get(), "loader runs only on the first miss");
    }

    private static void invalidate() {
        TtlCache<String, Integer> cache = TtlCache.builder().build();
        cache.put("a", 1);
        assertTrue(cache.invalidate("a"), "invalidate reports removal");
        assertTrue(cache.get("a").isEmpty(), "entry gone after invalidate");
        assertTrue(!cache.invalidate("a"), "second invalidate reports absence");
    }

    private static void purgeExpired() {
        FakeTicker ticker = new FakeTicker();
        TtlCache<String, String> cache = TtlCache.builder().ticker(ticker).build();
        cache.put("stale", "v", Duration.ofSeconds(1));
        cache.put("fresh", "v", Duration.ofHours(1));
        ticker.advance(Duration.ofSeconds(5));
        assertEquals(1, cache.purgeExpired(), "one entry purged");
        assertEquals(1, cache.size(), "fresh entry remains");
    }

    private static void statsTracking() {
        FakeTicker ticker = new FakeTicker();
        TtlCache<String, String> cache = TtlCache.builder().ticker(ticker).build();
        cache.put("k", "v", Duration.ofSeconds(1));
        cache.get("k");        // hit
        cache.get("missing");  // miss
        ticker.advance(Duration.ofSeconds(2));
        cache.get("k");        // expiration counts as a miss
        CacheStats stats = cache.stats();
        assertEquals(1, stats.hits(), "hits counted");
        assertEquals(2, stats.misses(), "misses counted");
        assertEquals(1, stats.expirations(), "expirations counted");
    }

    private static void nullKeyRejected() {
        TtlCache<String, String> cache = TtlCache.builder().build();
        try {
            cache.put(null, "v");
            fail("expected NullPointerException for null key");
        } catch (NullPointerException expected) {
            // pass
        }
    }

    private static void builderValidation() {
        try {
            TtlCache.builder().maxSize(0);
            fail("expected IllegalArgumentException for maxSize=0");
        } catch (IllegalArgumentException expected) {
            // pass
        }
    }

    private static void concurrentAccess() throws Exception {
        TtlCache<Integer, Integer> cache = TtlCache.builder().maxSize(100).build();
        int threads = 8;
        int opsPerThread = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int seed = t;
            pool.submit(() -> {
                try {
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = (seed * 31 + i) % 200;
                        cache.put(key, key);
                        cache.get(key);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(done.await(30, TimeUnit.SECONDS), "workers finished in time");
        pool.shutdown();
        assertTrue(cache.size() <= 100, "size never exceeds maxSize under contention");
    }

    // ---- tiny assertion helpers -------------------------------------------

    private interface Test {
        void run() throws Exception;
    }

    private static void run(String name, Test test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS  " + name);
        } catch (Throwable t) {
            failures.add(name + " -> " + t.getMessage());
            System.out.println("FAIL  " + name + " (" + t.getMessage() + ")");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(long expected, long actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + " (expected " + expected + ", got " + actual + ")");
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!expected.equals(actual)) {
            throw new AssertionError(message + " (expected " + expected + ", got " + actual + ")");
        }
    }

    private static void fail(String message) {
        throw new AssertionError(message);
    }
}
