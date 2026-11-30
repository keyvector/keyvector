package dev.keyvector.connector.backfill;

import java.util.Map;
import java.util.function.Predicate;

/** The table as the one-off commands read it: every row in pages, or one row by its key. */
public interface TableRows {

    /** Every row until {@code rowConsumer} returns false; returns how many were read. */
    long scan(int pageSize, Predicate<Map<String, Object>> rowConsumer);

    /** The current row for a decoded vector key, or null if it no longer exists. */
    Map<String, Object> fetch(Map<String, String> key);

    /** The primary key columns of a row read from this table. */
    Map<String, Object> keyOf(Map<String, Object> row);
}
