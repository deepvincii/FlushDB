package com.flushdb.store;

import java.io.IOException;
import java.util.TreeMap;

public class MemTableLimit {

    // flush once the keys and values in the memtable add up to this many bytes.
    // counting bytes, not entries, keeps memory use steady whatever the value sizes are
    static int MAX_BYTES = 64 * 1024;

    public static void limitReached(TreeMap<String, String> memTable) throws IOException {

        if (LogManager.memTableBytes < MAX_BYTES) {
            return;
        }

        flush(memTable);
    }

    static void flush(TreeMap<String, String> memTable) throws IOException {

        if (memTable.isEmpty()) {
            return;
        }

        int newIndex = SSTable.nextFileNumber();
        SSTable.Writer writer = new SSTable.Writer(newIndex, memTable.size());

        // the memtable is a TreeMap, so this loop hands over the keys in sorted order
        for (var entry : memTable.entrySet()) {
            writer.add(entry.getKey(), entry.getValue());
        }

        writer.finish();

        System.out.println("Flushed MemTable to: " + SSTable.datFile(newIndex));

        // the data is safe in the SSTable, so now the log can go.
        // if we crash before this line, the next start replays the log
        // and the same data gets flushed a second time, which is harmless
        memTable.clear();
        LogManager.memTableBytes = 0;
        LogManager.clean();

        // a flush is the only thing that adds an SSTable, so this is the place to check
        Compaction.compactIfNeeded();
    }
}
