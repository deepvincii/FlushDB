package com.flushdb.store;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;

// plain java tests, no libraries. run them with: ./run.sh test
// every test gets its own empty temp folder, so the real data folder is never touched
public class FlushDBTest {

    static PrintStream console = System.out;
    static int failed = 0;
    static int checks = 0;
    static Path folder;

    interface Test {
        void run() throws Exception;
    }

    public static void main(String[] args) {
        // the database prints as it works ("Flushed MemTable to ..."). keep that out of the test output
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));

        run("set and get", FlushDBTest::testSetGet);
        run("restart replays the log", FlushDBTest::testRestart);
        run("delete", FlushDBTest::testDelete);
        run("flush moves data from the log to an sstable", FlushDBTest::testFlush);
        run("text values with colons, spaces and unicode", FlushDBTest::testTextValues);
        run("newest value wins across files", FlushDBTest::testNewestWins);
        run("tombstone hides a value in an older file", FlushDBTest::testTombstone);
        run("flush starts on its own at the size limit", FlushDBTest::testSizeLimit);
        run("sparse index finds every key", FlushDBTest::testSparseIndex);
        run("reads work without bloom and index files", FlushDBTest::testMissingSideFiles);
        run("scan", FlushDBTest::testScan);
        run("compaction", FlushDBTest::testCompaction);
        run("compaction starts on its own", FlushDBTest::testAutoCompaction);
        run("compaction with every key deleted", FlushDBTest::testCompactAllDeleted);
        run("crash in the middle of a flush", FlushDBTest::testCrashDuringFlush);
        run("crash in the middle of a compaction", FlushDBTest::testCrashDuringCompaction);
        run("log with a write cut short", FlushDBTest::testTornLog);
        run("damaged sstable line", FlushDBTest::testDamagedSSTable);
        run("line format", FlushDBTest::testLineFormat);
        run("bloom filter", FlushDBTest::testBloomFilter);
        run("kill -9 keeps every confirmed write", FlushDBTest::testKill);

        console.println();
        console.println(checks + " checks, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void run(String name, Test test) {
        int before = failed;
        try {
            freshDb();
            test.run();
            deleteFolder(folder);
        } catch (Exception e) {
            failed++;
            console.println("  FAIL: threw " + e);
        }
        console.println((failed == before ? "ok      " : "FAILED  ") + name);
    }

    static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failed++;
            console.println("  FAIL: " + what);
        }
    }

    static void checkGet(String key, String expected) throws IOException {
        String actual = LogManager.get(key);
        boolean same = expected == null ? actual == null : expected.equals(actual);
        check("get " + key + " should be " + expected + " but was " + actual, same);
    }

    // an empty database in a new temp folder, with the default limits
    static void freshDb() throws IOException {
        folder = Files.createTempDirectory("flushdb-test");
        Utils.walPath = folder.resolve("data/wal.log");
        Utils.dbFolder = folder.resolve("data/db");
        MemTableLimit.MAX_BYTES = 64 * 1024;
        Compaction.MAX_SSTABLES = 4;
        LogManager.start();
    }

    // what a restart looks like from the inside: memory is gone, the files are still there
    static void restart() throws IOException {
        LogManager.start();
    }

    static void flush() throws IOException {
        MemTableLimit.flush(LogManager.memTable);
    }

    static void deleteFolder(Path path) throws IOException {
        try (Stream<Path> files = Files.walk(path)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    // ---- the basics ----

    static void testSetGet() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "2");
        checkGet("a", "1");
        checkGet("b", "2");
        checkGet("missing", null);

        LogManager.set("a", "changed");
        checkGet("a", "changed");
    }

    static void testRestart() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "2");
        LogManager.set("a", "3");

        restart();
        checkGet("a", "3");
        checkGet("b", "2");
        check("byte count is rebuilt too", LogManager.memTableBytes == 4);
    }

    static void testDelete() throws IOException {
        LogManager.set("a", "1");
        LogManager.delete("a");
        checkGet("a", null);

        restart();
        checkGet("a", null);

        LogManager.set("a", "back");
        checkGet("a", "back");
    }

    static void testFlush() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "2");
        flush();

        check("memtable is empty", LogManager.memTable.isEmpty());
        check("byte count is back to 0", LogManager.memTableBytes == 0);
        check("log is empty", Files.size(Utils.walPath) == 0);
        check("one sstable", SSTable.files.equals(List.of(1)));
        check(".dat file exists", Files.exists(SSTable.datFile(1)));
        check(".bloom file exists", Files.exists(SSTable.bloomFile(1)));
        check(".index file exists", Files.exists(SSTable.indexFile(1)));
        check("no temp files are left", !Files.exists(Utils.dbFolder.resolve("sstable_1.dat.tmp")));
        checkGet("a", "1");
        checkGet("b", "2");

        restart();
        checkGet("a", "1");
        checkGet("b", "2");
        checkGet("missing", null);
    }

    static void testTextValues() throws IOException {
        LogManager.set("url", "http://example.com:8080/a:b");
        LogManager.set("msg", "hello   big world");
        LogManager.set("word", "värde € 日本");
        LogManager.set("number", "42");

        restart();
        checkGet("url", "http://example.com:8080/a:b");
        checkGet("msg", "hello   big world");

        flush();
        restart();
        checkGet("url", "http://example.com:8080/a:b");
        checkGet("msg", "hello   big world");
        checkGet("word", "värde € 日本");
        checkGet("number", "42");
    }

    // ---- more than one file ----

    static void testNewestWins() throws IOException {
        LogManager.set("a", "1");
        flush();
        LogManager.set("a", "2");
        flush();
        checkGet("a", "2");

        LogManager.set("a", "3");
        checkGet("a", "3");

        restart();
        checkGet("a", "3");
    }

    static void testTombstone() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "1");
        flush();
        LogManager.delete("a");
        checkGet("a", null);

        flush();
        checkGet("a", null);
        checkGet("b", "1");

        restart();
        checkGet("a", null);
    }

    static void testSizeLimit() throws IOException {
        MemTableLimit.MAX_BYTES = 200;

        // 4 bytes of key + 10 bytes of value = 14 bytes, so every 15th write crosses 200
        for (int i = 100; i < 150; i++) {
            LogManager.set("k" + i, "value-" + i + "x");
        }

        check("3 flushes happened, got " + SSTable.files, SSTable.files.size() == 3);
        check("5 keys are still in the memtable", LogManager.memTable.size() == 5);
        for (int i = 100; i < 150; i++) {
            checkGet("k" + i, "value-" + i + "x");
        }
    }

    static void testSparseIndex() throws IOException {
        // 2 bytes per character in the value, so byte offsets and character offsets differ
        for (int i = 1000; i < 1500; i++) {
            LogManager.set("key" + i, "é" + i);
        }
        flush();

        TreeMap<String, Long> index = SSTable.indexes.get(1);
        check("500 keys make 32 index entries, got " + index.size(), index.size() == 32);
        check("first key sits at offset 0", index.firstEntry().getValue() == 0);

        for (int i = 1000; i < 1500; i++) {
            checkGet("key" + i, "é" + i);
        }

        // keys that are not there: before the file, after it, and in between two keys
        checkGet("a", null);
        checkGet("zzz", null);
        checkGet("key1200x", null);
        checkGet("key0999", null);

        restart();
        check("index is loaded again after a restart", SSTable.indexes.get(1).equals(index));
        for (int i = 1000; i < 1500; i++) {
            checkGet("key" + i, "é" + i);
        }
    }

    static void testMissingSideFiles() throws IOException {
        for (int i = 100; i < 200; i++) {
            LogManager.set("key" + i, "v" + i);
        }
        flush();

        Files.delete(SSTable.bloomFile(1));
        Files.writeString(SSTable.indexFile(1), "this is not an index\n");
        restart();

        check("no bloom filter loaded", SSTable.blooms.get(1) == null);
        check("broken index is not used", SSTable.indexes.get(1) == null);
        for (int i = 100; i < 200; i++) {
            checkGet("key" + i, "v" + i);
        }
        checkGet("key150x", null);
    }

    static void testScan() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "2");
        LogManager.set("c", "3");
        LogManager.set("d", "4");
        flush();
        LogManager.set("c", "30");
        LogManager.set("e", "5");
        flush();
        LogManager.delete("b");
        LogManager.set("f", "6");

        TreeMap<String, String> all = LogManager.scan("a", "z");
        check("keys come back sorted, deleted one is gone: " + all.keySet(),
            List.copyOf(all.keySet()).equals(List.of("a", "c", "d", "e", "f")));
        check("newest value of c", "30".equals(all.get("c")));

        check("both ends are included",
            List.copyOf(LogManager.scan("c", "e").keySet()).equals(List.of("c", "d", "e")));
        check("range with nothing in it", LogManager.scan("x", "z").isEmpty());
        check("range that is backwards", LogManager.scan("e", "a").isEmpty());
        check("only a deleted key", LogManager.scan("b", "b").isEmpty());

        // a bigger file, so the scan has to seek with the index
        for (int i = 1000; i < 1300; i++) {
            LogManager.set("key" + i, "v" + i);
        }
        flush();
        TreeMap<String, String> middle = LogManager.scan("key1148", "key1152");
        check("5 keys from the middle of a file: " + middle.keySet(), middle.size() == 5);
        check("right first key", "key1148".equals(middle.firstKey()));
        check("right last value", "v1152".equals(middle.lastEntry().getValue()));
    }

    // ---- compaction ----

    static void testCompaction() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "1");
        LogManager.set("c", "1");
        flush();
        LogManager.set("a", "2");
        LogManager.delete("b");
        flush();
        LogManager.set("d", "1");
        flush();
        check("3 files before", SSTable.files.equals(List.of(1, 2, 3)));

        Compaction.compact();

        check("1 file after, got " + SSTable.files, SSTable.files.equals(List.of(4)));
        check("old files are gone from disk",
            !Files.exists(SSTable.datFile(1)) && !Files.exists(SSTable.bloomFile(2)) && !Files.exists(SSTable.indexFile(3)));

        String merged = Files.readString(SSTable.datFile(4));
        check("3 live keys in the new file", merged.lines().count() == 3);
        check("tombstone was dropped", !merged.contains(Utils.TOMBSTONE));
        check("old value of a was dropped", !merged.contains("a:1:"));

        checkGet("a", "2");
        checkGet("b", null);
        checkGet("c", "1");
        checkGet("d", "1");

        restart();
        checkGet("a", "2");
        checkGet("b", null);
        checkGet("d", "1");
    }

    static void testAutoCompaction() throws IOException {
        Compaction.MAX_SSTABLES = 3;

        LogManager.set("a", "1");
        flush();
        LogManager.set("b", "1");
        flush();
        check("2 files, no merge yet", SSTable.files.size() == 2);

        LogManager.set("c", "1");
        flush();
        check("third flush merged them into 1, got " + SSTable.files, SSTable.files.size() == 1);
        checkGet("a", "1");
        checkGet("b", "1");
        checkGet("c", "1");
    }

    static void testCompactAllDeleted() throws IOException {
        LogManager.set("a", "1");
        flush();
        LogManager.delete("a");
        flush();

        Compaction.compact();
        check("no file is left", SSTable.files.isEmpty());
        try (Stream<Path> files = Files.list(Utils.dbFolder)) {
            check("db folder is empty", files.findAny().isEmpty());
        }
        checkGet("a", null);

        LogManager.set("a", "again");
        flush();
        checkGet("a", "again");
    }

    // ---- crashes ----

    static void testCrashDuringFlush() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "2");

        // the state a crash leaves when it hits after the bloom file was written
        // but before the .dat file got its real name. the log was not cleared yet
        Files.writeString(Utils.dbFolder.resolve("sstable_1.dat.tmp"), "a:1:");
        Files.writeString(SSTable.bloomFile(1), "half a bloom file");

        restart();
        check("temp file is cleaned up", !Files.exists(Utils.dbFolder.resolve("sstable_1.dat.tmp")));
        check("bloom file with no .dat is cleaned up", !Files.exists(SSTable.bloomFile(1)));
        check("the half-made sstable is not used", SSTable.files.isEmpty());
        checkGet("a", "1");
        checkGet("b", "2");

        flush();
        checkGet("a", "1");
    }

    static void testCrashDuringCompaction() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "1");
        flush();                      // file 1: a, b
        LogManager.delete("a");
        flush();                      // file 2: a is deleted
        LogManager.set("c", "1");
        flush();                      // file 3: c

        byte[] file2 = Files.readAllBytes(SSTable.datFile(2));
        byte[] file3 = Files.readAllBytes(SSTable.datFile(3));
        Compaction.compact();         // file 4: b, c

        // put files 2 and 3 back. this is the state after a crash that came when
        // the merged file was done but only the oldest input (file 1) had been deleted
        Files.write(SSTable.datFile(2), file2);
        Files.write(SSTable.datFile(3), file3);
        restart();

        check("leftover files are picked up: " + SSTable.files, SSTable.files.equals(List.of(2, 3, 4)));
        checkGet("a", null);
        checkGet("b", "1");
        checkGet("c", "1");

        Compaction.compact();
        check("next compaction cleans up", SSTable.files.size() == 1);
        checkGet("a", null);
        checkGet("b", "1");
        checkGet("c", "1");
    }

    static void testTornLog() throws IOException {
        LogManager.set("a", "1");
        LogManager.set("b", "2");

        // a third write that a crash cut off halfway: wrong checksum, no newline
        Files.writeString(Utils.walPath, "c:3:12", StandardOpenOption.APPEND);

        restart();
        checkGet("a", "1");
        checkGet("b", "2");
        checkGet("c", null);

        // a write made after the recovery must survive the next restart.
        // it would be lost if the broken line were still in the log in front of it
        LogManager.set("d", "4");
        restart();
        checkGet("d", "4");
        checkGet("a", "1");
        check("log holds 3 good lines", Files.readAllLines(Utils.walPath).size() == 3);

        // half of a 3-byte character at the end must not stop the start either
        Files.write(Utils.walPath, new byte[] { 'e', ':', (byte) 0xE2, (byte) 0x82 }, StandardOpenOption.APPEND);
        restart();
        checkGet("d", "4");
        checkGet("e", null);
    }

    static void testDamagedSSTable() throws IOException {
        LogManager.set("a", "100");
        LogManager.set("b", "200");
        LogManager.set("c", "300");
        flush();

        // change a value on disk without fixing its checksum, as a bad disk would
        String text = Files.readString(SSTable.datFile(1));
        Files.writeString(SSTable.datFile(1), text.replace("b:200:", "b:999:"));
        restart();

        checkGet("b", null);          // a missing key is better than a wrong value
        checkGet("a", "100");
        checkGet("c", "300");
    }

    // ---- small parts ----

    static void testLineFormat() {
        String line = Utils.makeLine("key", "a:b:c").trim();
        String[] kv = Utils.parseLine(line);
        check("value with colons survives", kv != null && kv[0].equals("key") && kv[1].equals("a:b:c"));

        check("empty value is fine", Utils.parseLine(Utils.makeLine("key", "").trim())[1].isEmpty());
        check("changed value is caught", Utils.parseLine(line.replace("a:b:c", "a:b:d")) == null);
        check("cut line is caught", Utils.parseLine(line.substring(0, line.length() - 2)) == null);
        check("empty line is caught", Utils.parseLine("") == null);
        check("line with no colon is caught", Utils.parseLine("hello") == null);
    }

    static void testBloomFilter() throws IOException {
        BloomFilter bloom = new BloomFilter(1000, 0.01d);
        for (int i = 0; i < 1000; i++) {
            bloom.add("key" + i);
        }

        // the one promise of a bloom filter: it never says no for a key it has
        boolean missedOne = false;
        for (int i = 0; i < 1000; i++) {
            if (!bloom.mightContain("key" + i)) missedOne = true;
        }
        check("no wrong 'no'", !missedOne);

        // it may say "maybe" for a key it does not have. asked for 1%, allow some room
        int wrongMaybe = 0;
        for (int i = 0; i < 10000; i++) {
            if (bloom.mightContain("other" + i)) wrongMaybe++;
        }
        check("wrong 'maybe' under 3%, got " + wrongMaybe + " of 10000", wrongMaybe < 300);

        Path file = folder.resolve("test.bloom");
        bloom.writeToFile(file);
        BloomFilter loaded = BloomFilter.readFromFile(file);
        boolean same = true;
        for (int i = 0; i < 2000; i++) {
            if (bloom.mightContain("key" + i) != loaded.mightContain("key" + i)) same = false;
        }
        check("same answers after saving and loading", same);
    }

    // ---- the real thing: run the database as its own process and kill it ----

    static void testKill() throws Exception {
        // the child runs in the temp folder, so it needs the full path to the classes
        String java = ProcessHandle.current().info().command().orElse("java");
        String classes = Path.of(System.getProperty("java.class.path")).toAbsolutePath().toString();
        Process db = new ProcessBuilder(
            java, "-cp", classes, "com.flushdb.store.LogManager"
        ).directory(folder.toFile()).redirectErrorStream(true).start();

        // safety net, so a stuck process can't hang the tests forever
        Thread timeout = new Thread(() -> {
            try {
                Thread.sleep(30000);
                db.destroyForcibly();
            } catch (InterruptedException e) {
                // the test finished in time
            }
        });
        timeout.setDaemon(true);
        timeout.start();

        BufferedWriter toDb = new BufferedWriter(new OutputStreamWriter(db.getOutputStream(), StandardCharsets.UTF_8));
        BufferedReader fromDb = new BufferedReader(new InputStreamReader(db.getInputStream(), StandardCharsets.UTF_8));

        int confirmed = 0;
        for (int i = 0; i < 300; i++) {
            toDb.write("set key" + i + " value" + i + "\n");
            // a few flushes on the way, so the data ends up spread over sstables and the log
            if (i % 70 == 69) toDb.write("flush\n");
            toDb.flush();

            // wait for the OK. only then has the database promised to keep the write
            String line;
            while ((line = fromDb.readLine()) != null && !line.endsWith("OK")) {
                // skip lines like "Flushed MemTable to ..."
            }
            if (line == null) break;
            confirmed++;
        }

        // kill -9: the process gets no chance to save anything or say goodbye
        db.destroyForcibly().waitFor();
        timeout.interrupt();
        check("all 300 writes were confirmed, got " + confirmed, confirmed == 300);

        // open the files it left behind
        restart();
        int found = 0;
        for (int i = 0; i < 300; i++) {
            if (("value" + i).equals(LogManager.get("key" + i))) found++;
        }
        check("all 300 confirmed writes are still there, found " + found, found == 300);
    }
}
