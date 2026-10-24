package com.flushdb.store;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

public class Compaction {

    // merge once this many SSTables have piled up.
    // every extra file is one more place a read may have to look
    static int MAX_SSTABLES = 4;

    static void compactIfNeeded() throws IOException {
        if (SSTable.files.size() >= MAX_SSTABLES) {
            compact();
        }
    }

    // merges every SSTable into one new file.
    // each file is already sorted, so this is a k-way merge: keep one reader open per file,
    // and always take the smallest key among the lines the readers are on.
    // only one line per file is in memory at a time
    static void compact() throws IOException {
        List<Integer> old = new ArrayList<>(SSTable.files);
        if (old.isEmpty()) return;

        // smallest key first. for the same key, the newest file first
        PriorityQueue<Cursor> heap = new PriorityQueue<>((a, b) -> {
            int cmp = a.key.compareTo(b.key);
            if (cmp != 0) return cmp;
            return Integer.compare(b.fileNumber, a.fileNumber);
        });

        List<Cursor> cursors = new ArrayList<>();
        int newNumber = SSTable.nextFileNumber();
        int kept = 0;

        try {
            int totalLines = 0;
            for (int i : old) {
                totalLines += Utils.countLines(SSTable.datFile(i));

                Cursor cursor = new Cursor(i);
                cursors.add(cursor);
                if (cursor.next()) heap.add(cursor);
            }

            // totalLines sizes the bloom filter. it is an upper bound,
            // because repeated and deleted keys drop out of the merge
            SSTable.Writer writer = new SSTable.Writer(newNumber, totalLines);

            String lastKey = null;
            while (!heap.isEmpty()) {
                Cursor cursor = heap.poll();

                // the heap hands out the newest copy of a key first,
                // so any later copy of the same key is old and is skipped
                if (!cursor.key.equals(lastKey)) {
                    lastKey = cursor.key;

                    // every file is part of this merge, so no older file is left
                    // that a tombstone would have to hide. it can be dropped here
                    if (!cursor.value.equals(Utils.TOMBSTONE)) {
                        writer.add(cursor.key, cursor.value);
                    }
                }

                if (cursor.next()) heap.add(cursor);
            }

            kept = writer.count;
            writer.finish();
        } finally {
            for (Cursor cursor : cursors) {
                cursor.reader.close();
            }
        }

        // delete the old files, oldest first. if a crash stops this halfway, the files
        // left are the newest ones, so a tombstone is never removed before the old value it hides
        for (int i : old) {
            SSTable.remove(i);
        }

        if (kept == 0) {
            System.out.println("Compacted " + old.size() + " SSTables, no live keys were left");
        } else {
            System.out.println(
                "Compacted " + old.size() + " SSTables into: " +
                SSTable.datFile(newNumber) + " (" + kept + " keys)"
            );
        }
    }

    // one open SSTable, and the line it is on right now
    static class Cursor {

        int fileNumber;
        BufferedReader reader;
        String key;
        String value;

        Cursor(int fileNumber) throws IOException {
            this.fileNumber = fileNumber;
            reader = Utils.openAt(SSTable.datFile(fileNumber), 0);
        }

        // moves to the next good line. returns false at the end of the file
        boolean next() throws IOException {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] kv = Utils.parseLine(line);

                // a line with a bad checksum is left out of the new file
                if (kv == null) continue;

                key = kv[0];
                value = kv[1];
                return true;
            }
            return false;
        }
    }
}
