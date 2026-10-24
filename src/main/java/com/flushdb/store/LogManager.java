package com.flushdb.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Scanner;
import java.util.TreeMap;

class LogManager {

    public static TreeMap<String, String> memTable = new TreeMap<>();

    // bytes of keys and values held in the memtable. this decides when to flush
    static long memTableBytes = 0;

    // every change to the memtable goes through here so the byte count stays right
    static void put(String key, String value) {
        String old = memTable.put(key, value);

        memTableBytes += Utils.byteSize(value);
        if (old == null) {
            memTableBytes += Utils.byteSize(key);
        } else {
            memTableBytes -= Utils.byteSize(old);
        }
    }

    // rebuilds the memtable from the log after a restart
    public static void readLog() throws IOException {
        // first run: there is no log yet
        if (Files.notExists(Utils.walPath)) return;

        // decoded by hand, because a crash can cut a character in half
        // and Files.readAllLines throws on that
        String content = new String(
            Files.readAllBytes(Utils.walPath),
            StandardCharsets.UTF_8
        );
        if (content.isEmpty()) return;

        String[] lines = content.split("\n");
        StringBuilder good = new StringBuilder();
        int recovered = 0;

        for (String line : lines) {
            String[] kv = Utils.parseLine(line);

            // a bad checksum means a crash cut this write short.
            // nothing after it can be trusted, so replay stops here
            if (kv == null) break;

            put(kv[0], kv[1]);
            good.append(line).append("\n");
            recovered++;
        }

        int dropped = lines.length - recovered;
        System.out.println("Recovered " + recovered + " records from the log");

        // keep only the good records in the log. if the broken line stayed, new writes
        // would land after it, and the next replay would stop before reaching them
        if (dropped > 0 || !content.endsWith("\n")) {
            Utils.writeFileSafely(
                Utils.walPath,
                good.toString().getBytes(StandardCharsets.UTF_8)
            );
        }
        if (dropped > 0) {
            System.out.println("Dropped " + dropped + " broken lines from the end of the log");
        }
    }

    // the log is written first. if that write fails, memory is not touched,
    // so memory never holds something a restart would lose
    static void set(String key, String value) throws IOException {
        Utils.writeToLog(Utils.walPath, Utils.makeLine(key, value));
        put(key, value);

        MemTableLimit.limitReached(memTable);
    }

    static void delete(String key) throws IOException {
        set(key, Utils.TOMBSTONE);
    }

    // memtable first, then the SSTables. a tombstone means the key was deleted
    static String get(String key) throws IOException {
        String value = memTable.get(key);

        if (value == null) {
            value = SSTable.readSSTable(key);
        }

        if (value == null || value.equals(Utils.TOMBSTONE)) {
            return null;
        }
        return value;
    }

    // every key in from..to (both ends included), in sorted order.
    // this is what keeping the files sorted buys: a range is one seek
    // and one short read per file, not a search for each key
    static TreeMap<String, String> scan(String from, String to) throws IOException {
        TreeMap<String, String> result = new TreeMap<>();
        if (from.compareTo(to) > 0) return result;

        // oldest file first, so a newer value overwrites an older one
        for (int i : SSTable.files) {
            SSTable.readRange(i, from, to, result);
        }

        // the memtable is newer than every file
        result.putAll(memTable.subMap(from, true, to, true));

        // the tombstones have hidden the old values by now, so they can go
        result.values().removeIf(value -> value.equals(Utils.TOMBSTONE));
        return result;
    }

    // runs once at startup. the order matters: clean up after a crash,
    // load the SSTables, then replay the log on top of them.
    // the tests call this again to act out a restart, so it starts from an empty memtable
    static void start() throws IOException {
        memTable.clear();
        memTableBytes = 0;

        // a fresh clone has no data folder, so make it before anything reads or writes
        Files.createDirectories(Utils.dbFolder);
        Files.createDirectories(Utils.walPath.toAbsolutePath().getParent());

        Utils.removeLeftovers();
        SSTable.load();
        readLog();
        MemTableLimit.limitReached(memTable);
    }

    // simple cmd prompt
    public static void main(String[] args) {
        try {
            start();
        } catch (IOException e) {
            // don't take writes on top of a state we could not load
            System.out.println("Could not start: " + e);
            return;
        }

        Scanner sc = new Scanner(System.in);
        while (true) {
            System.out.print("> ");
            // no more input (Ctrl-D, or a piped file that ended)
            if (!sc.hasNextLine()) break;
            String input = sc.nextLine().trim();

            if (input.isEmpty()) continue;
            // at most 3 parts, so a value can have spaces in it: set msg hello world
            String[] parts = input.split("\\s+", 3);

            String cmd = parts[0].toLowerCase();
            if (
                !List.of("get", "set", "del", "delete", "scan", "flush", "compact", "stats", "exit").contains(cmd)
            ) {
                System.out.println("Unknown command");
                continue;
            }

            if (cmd.equals("stats")) {
                System.out.println(
                    "memtable: " + memTable.size() + " keys, " + memTableBytes +
                    " bytes (flushes at " + MemTableLimit.MAX_BYTES + ")"
                );
                System.out.println(
                    "sstables: " + SSTable.files.size() + " files " + SSTable.files +
                    " (merges at " + Compaction.MAX_SSTABLES + ")"
                );
                continue;
            }

            if (cmd.equals("scan") && (parts.length != 3 || parts[2].contains(" "))) {
                System.out.println("Invalid SCAN command, use: scan <from> <to>");
                continue;
            }

            if (cmd.equals("flush") && parts.length != 1) {
                System.out.println("Invalid FLUSH command");
                continue;
            }

            if (cmd.equals("compact") && parts.length != 1) {
                System.out.println("Invalid COMPACT command");
                continue;
            }

            if (cmd.equals("get") && parts.length != 2) {
                System.out.println("Invalid GET command");
                continue;
            }

            if (cmd.equals("set") && parts.length != 3) {
                System.out.println("Invalid SET command");
                continue;
            }

            if (
                (cmd.equals("delete") || cmd.equals("del")) && parts.length != 2
            ) {
                System.out.println("Invalid DELETE command");
                continue;
            }

            // a line on disk is key:value:checksum, and the key ends at the first ':',
            // so a key can't have one. a value can
            if (parts.length > 1 && parts[1].contains(":")) {
                System.out.println("A key can't contain ':'");
                continue;
            }

            if (cmd.equals("set") && parts[2].equals(Utils.TOMBSTONE)) {
                System.out.println("That value is reserved for deletes");
                continue;
            }

            if (cmd.equals("exit")) break;

            // a failed read or write is reported and the prompt carries on
            try {
                if (cmd.equals("get")) {
                    String value = get(parts[1]);
                    System.out.println(value == null ? "(nil)" : value);
                    continue;
                }

                if (cmd.equals("del") || cmd.equals("delete")) {
                    delete(parts[1]);
                    System.out.println("OK");
                    continue;
                }

                if (cmd.equals("scan")) {
                    TreeMap<String, String> found = scan(parts[1], parts[2]);
                    for (var entry : found.entrySet()) {
                        System.out.println(entry.getKey() + " = " + entry.getValue());
                    }
                    System.out.println("(" + found.size() + " keys)");
                    continue;
                }

                // flush now, without waiting for the size limit
                if (cmd.equals("flush")) {
                    if (memTable.isEmpty()) System.out.println("Nothing to flush");
                    MemTableLimit.flush(memTable);
                    continue;
                }

                // merge now, without waiting for enough SSTables to pile up
                if (cmd.equals("compact")) {
                    if (SSTable.files.isEmpty()) System.out.println("Nothing to compact");
                    Compaction.compact();
                    continue;
                }

                set(parts[1], parts[2]);
                System.out.println("OK");
            } catch (IOException e) {
                System.out.println("Error: " + e);
            }
        }

        System.out.println("Exiting...");
    }

    // called after a flush. this is not synced on purpose: if a crash brings the old
    // log back, replaying it only repeats writes that the new SSTable already has
    static void clean() throws IOException {
        Path walPath = Utils.walPath;

        if (Files.exists(walPath)) {
            Files.writeString(
                walPath,
                "",
                StandardOpenOption.TRUNCATE_EXISTING
            );
        }
    }
}
