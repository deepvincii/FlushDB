package com.flushdb.store;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

// measures what the bloom filter, the sparse index and compaction each buy.
// run it with: ./run.sh bench
public class Benchmark {

    static final int KEYS = 20000;
    static final int READS = 2000;
    static PrintStream console = System.out;

    public static void main(String[] args) throws IOException {
        Path folder = Files.createTempDirectory("flushdb-bench");
        Utils.walPath = folder.resolve("data/wal.log");
        Utils.dbFolder = folder.resolve("data/db");
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));

        // a bigger memtable than the default, and no merging while loading,
        // so the reads below have several files to look through
        MemTableLimit.MAX_BYTES = 256 * 1024;
        Compaction.MAX_SSTABLES = Integer.MAX_VALUE;
        LogManager.start();

        // keys go in at random, so every file covers the whole key range.
        // that is the hard case for reads: any file could hold any key
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < KEYS; i++) order.add(i);
        Collections.shuffle(order, new Random(42));
        String value = "x".repeat(100);

        long start = System.nanoTime();
        for (int i : order) {
            LogManager.set(key(i), value + i);
        }
        double seconds = (System.nanoTime() - start) / 1e9;

        console.println("writes");
        console.printf("  %d keys in %.2f s = %.0f writes per second, each one synced to the log%n",
            KEYS, seconds, KEYS / seconds);
        console.println();

        // the same keys for every run. the missing ones sort in between real keys,
        // so the index alone can't rule them out
        Random random = new Random(7);
        List<String> present = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (int i = 0; i < READS; i++) {
            int n = random.nextInt(KEYS);
            present.add(key(n));
            missing.add(key(n) + "x");
        }

        console.println("reads with " + SSTable.files.size() + " sstables, microseconds per get");
        measureAll(present, missing);

        start = System.nanoTime();
        Compaction.compact();
        console.printf("%ncompaction took %.2f s%n%n", (System.nanoTime() - start) / 1e9);

        console.println("reads with " + SSTable.files.size() + " sstable, microseconds per get");
        measureAll(present, missing);

        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    static String key(int i) {
        return String.format("key%07d", i);
    }

    static void measureAll(List<String> present, List<String> missing) throws IOException {
        console.println("                        key exists   key missing");
        measure("bloom + index       ", true, true, present, missing);
        measure("index only          ", false, true, present, missing);
        measure("bloom only          ", true, false, present, missing);
        measure("neither (full scan) ", false, false, present, missing);
    }

    static void measure(String name, boolean bloom, boolean index, List<String> present, List<String> missing)
        throws IOException {
        SSTable.useBloom = bloom;
        SSTable.useIndex = index;

        // one untimed pass first, so the JIT compiler has done its work before the clock starts
        time(present.subList(0, 200), true);
        time(missing.subList(0, 200), false);

        console.printf("  %s %10.1f %13.1f%n", name, time(present, true), time(missing, false));
    }

    // returns microseconds per get, and stops if a read gives the wrong answer
    static double time(List<String> keys, boolean shouldExist) throws IOException {
        long start = System.nanoTime();
        for (String key : keys) {
            boolean found = LogManager.get(key) != null;
            if (found != shouldExist) {
                throw new IllegalStateException("wrong answer for " + key);
            }
        }
        return (System.nanoTime() - start) / 1000.0 / keys.size();
    }
}
