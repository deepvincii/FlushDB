package com.flushdb.store;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.TreeMap;

public class SSTable {

    // numbers of the SSTable files on disk, oldest first
    static List<Integer> files = new ArrayList<>();

    // one bloom filter per file, read from disk once and kept here.
    // the point of a bloom filter is to skip disk reads, so it has to live in memory
    static HashMap<Integer, BloomFilter> blooms = new HashMap<>();

    // the index of a file holds every 16th key and the byte where that key's line starts.
    // it is "sparse": small enough for memory, and a read still only scans 16 lines at most
    static final int INDEX_EVERY = 16;
    static HashMap<Integer, TreeMap<String, Long>> indexes = new HashMap<>();

    // the benchmark turns these off to measure what each one buys
    static boolean useBloom = true;
    static boolean useIndex = true;

    static Path datFile(int i) {
        return Utils.dbFolder.resolve("sstable_" + i + ".dat");
    }

    static Path bloomFile(int i) {
        return Utils.dbFolder.resolve("sstable_" + i + ".bloom");
    }

    static Path indexFile(int i) {
        return Utils.dbFolder.resolve("sstable_" + i + ".index");
    }

    // runs once at startup: find the files and load their bloom filters and indexes
    static void load() throws IOException {
        files = Utils.sstableNumbers(Utils.dbFolder);
        blooms.clear();
        indexes.clear();

        for (int i : files) {
            try {
                blooms.put(i, BloomFilter.readFromFile(bloomFile(i)));
            } catch (IOException e) {
                // no usable bloom file. reads still work, they just can't skip this SSTable
            }

            TreeMap<String, Long> index = readIndex(indexFile(i));
            if (index != null) {
                indexes.put(i, index);
            }
        }
    }

    // index lines use the same format as data lines: key:offset:checksum
    static void writeIndex(Path path, TreeMap<String, Long> index) throws IOException {
        StringBuilder sb = new StringBuilder();

        for (var entry : index.entrySet()) {
            sb.append(Utils.makeLine(entry.getKey(), String.valueOf(entry.getValue())));
        }

        Utils.writeFileSafely(path, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    // returns null when the file is missing or has a bad line.
    // a wrong offset would make reads miss keys, so a damaged index is not used at all
    static TreeMap<String, Long> readIndex(Path path) {
        TreeMap<String, Long> index = new TreeMap<>();

        try {
            for (String line : Files.readAllLines(path)) {
                String[] kv = Utils.parseLine(line);
                if (kv == null) return null;
                index.put(kv[0], Long.parseLong(kv[1]));
            }
        } catch (IOException | NumberFormatException e) {
            return null;
        }

        return index;
    }

    // writes one SSTable: the .dat file with its .bloom and .index files.
    // keys must be added in sorted order. lines go straight to disk, so the
    // file can be much bigger than memory
    static class Writer {

        int fileNumber;
        Path tmp;
        FileOutputStream file;
        BufferedOutputStream out;
        BloomFilter bloom;
        TreeMap<String, Long> index = new TreeMap<>();
        long offset = 0;
        int count = 0;

        Writer(int fileNumber, int expectedKeys) throws IOException {
            this.fileNumber = fileNumber;
            tmp = Utils.dbFolder.resolve("sstable_" + fileNumber + ".dat.tmp");
            file = new FileOutputStream(tmp.toFile());
            out = new BufferedOutputStream(file);
            bloom = new BloomFilter(expectedKeys, 0.01d);
        }

        void add(String key, String value) throws IOException {
            // every 16th key goes in the index, with the byte where its line starts
            if (count % INDEX_EVERY == 0) {
                index.put(key, offset);
            }

            // same line format as the log, so every line carries its own checksum
            byte[] line = Utils.makeLine(key, value).getBytes(StandardCharsets.UTF_8);
            out.write(line);
            offset += line.length;

            bloom.add(key);
            count++;
        }

        void finish() throws IOException {
            // force the data to disk before the rename below makes the file real
            out.flush();
            file.getFD().sync();
            out.close();

            // a compaction can end with nothing to keep. then there is no file to make
            if (count == 0) {
                Files.delete(tmp);
                return;
            }

            // the bloom and index files go first. they are only read when their .dat file exists,
            // so a crash here leaves nothing that a read would trust
            bloom.writeToFile(bloomFile(fileNumber));
            writeIndex(indexFile(fileNumber), index);

            // the rename is the commit point.
            // before it this SSTable does not exist, after it the whole file does
            Files.move(tmp, datFile(fileNumber), StandardCopyOption.ATOMIC_MOVE);
            Utils.syncFolder(Utils.dbFolder);

            // the new file is on disk, so reads may use it from now on
            files.add(fileNumber);
            blooms.put(fileNumber, bloom);
            indexes.put(fileNumber, index);
        }
    }

    // adds the keys of one file that fall in from..to (both ends included) to the map
    static void readRange(int i, String from, String to, TreeMap<String, String> result)
        throws IOException {
        // start at the nearest marked key at or before `from`
        long offset = 0;
        TreeMap<String, Long> index = indexes.get(i);
        if (index != null) {
            var entry = index.floorEntry(from);
            if (entry != null) offset = entry.getValue();
        }

        try (BufferedReader reader = Utils.openAt(datFile(i), offset)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] kv = Utils.parseLine(line);
                if (kv == null) continue;

                // the file is sorted, so nothing after this line is in the range
                if (kv[0].compareTo(to) > 0) break;

                if (kv[0].compareTo(from) >= 0) {
                    result.put(kv[0], kv[1]);
                }
            }
        }
    }

    // deletes one SSTable. the .dat file goes first:
    // once it is gone, nothing looks at the other two files
    static void remove(int i) throws IOException {
        Files.deleteIfExists(datFile(i));
        Files.deleteIfExists(bloomFile(i));
        Files.deleteIfExists(indexFile(i));

        files.remove(Integer.valueOf(i));
        blooms.remove(i);
        indexes.remove(i);
    }

    // file numbers only go up, so a bigger number always means newer data
    static int nextFileNumber() {
        if (files.isEmpty()) return 1;
        return files.get(files.size() - 1) + 1;
    }

    // looks in the newest file first, because the first file that has the key holds its latest value.
    // returns the stored value (a tombstone too), or null when no file has the key
    public static String readSSTable(String key) throws IOException {
        for (int n = files.size() - 1; n >= 0; n--) {
            int i = files.get(n);

            // a bloom filter can say "maybe" by mistake, but it never says a wrong "no"
            BloomFilter bloom = blooms.get(i);
            if (useBloom && bloom != null && !bloom.mightContain(key)) {
                continue;
            }

            // the index gives the nearest marked key at or before ours, and where its line starts.
            // with no index the search starts at the top of the file
            long offset = 0;
            TreeMap<String, Long> index = indexes.get(i);
            if (useIndex && index != null) {
                var entry = index.floorEntry(key);

                // our key sorts before the first key in the file, so it can't be in it
                if (entry == null) continue;

                offset = entry.getValue();
            }

            String val = Utils.searchKeyInSSTable(datFile(i), offset, key);

            if (val == null) continue;

            return val;
        }

        return null;
    }
}
