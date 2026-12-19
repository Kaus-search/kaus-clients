package io.github.kaussearch;

import java.util.Map;

/**
 * What the server reports about an index's contents.
 *
 * @param numDocs documents in the inverted index
 * @param numDocStoreRecords records in the document store, which is a
 *        separate map and may hold documents the index has not committed yet
 * @param numCounterRecords documents that have at least one counter set
 * @param lastOffset the newest position in the write log
 * @param committedOffset the newest position the index has committed; the gap
 *        to {@code lastOffset} is what a search cannot see yet
 * @param docStoreHits document-store reads served from memory
 * @param docStoreMisses document-store reads that went to disk, because the
 *        store's byte budget had evicted the record
 */
public record IndexStats(
        long numDocs,
        long numDocStoreRecords,
        long numCounterRecords,
        long lastOffset,
        long committedOffset,
        long docStoreHits,
        long docStoreMisses) {

    static IndexStats from(Map<String, Object> m) {
        if (m == null) return new IndexStats(0, 0, 0, 0, 0, 0, 0);
        return new IndexStats(
                Json.asLong(m.get("num_docs")),
                Json.asLong(m.get("num_doc_store_records")),
                Json.asLong(m.get("num_counter_records")),
                Json.asLong(m.get("last_offset")),
                Json.asLong(m.get("committed_offset")),
                Json.asLong(m.get("doc_store_hits")),
                Json.asLong(m.get("doc_store_misses")));
    }

    /**
     * The share of document-store reads served from memory, or
     * {@link Double#NaN} when there have been none.
     */
    public double docStoreHitRate() {
        long total = docStoreHits + docStoreMisses;
        return total == 0 ? Double.NaN : (double) docStoreHits / total;
    }
}
