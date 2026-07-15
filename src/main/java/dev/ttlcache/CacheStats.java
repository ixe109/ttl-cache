package dev.ttlcache;

/**
 * Immutable snapshot of cache activity, useful for logging and monitoring.
 */
public final class CacheStats {

    private final long hits;
    private final long misses;
    private final long evictions;
    private final long expirations;
    private final int size;

    CacheStats(long hits, long misses, long evictions, long expirations, int size) {
        this.hits = hits;
        this.misses = misses;
        this.evictions = evictions;
        this.expirations = expirations;
        this.size = size;
    }

    public long hits() {
        return hits;
    }

    public long misses() {
        return misses;
    }

    /** Entries removed because the cache exceeded its maximum size. */
    public long evictions() {
        return evictions;
    }

    /** Entries removed because their TTL elapsed. */
    public long expirations() {
        return expirations;
    }

    public int size() {
        return size;
    }

    /** Hit ratio in the range [0.0, 1.0]; returns 0.0 when no requests were made. */
    public double hitRate() {
        long total = hits + misses;
        return total == 0 ? 0.0 : (double) hits / total;
    }

    @Override
    public String toString() {
        return String.format(
                "CacheStats{hits=%d, misses=%d, hitRate=%.2f, evictions=%d, expirations=%d, size=%d}",
                hits, misses, hitRate(), evictions, expirations, size);
    }
}
