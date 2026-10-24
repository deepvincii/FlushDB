package com.flushdb.store;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

public class Utils {

    // every file the database owns lives under these two paths
    static Path walPath = Path.of("data/wal.log");
    static Path dbFolder = Path.of("data/db");

    // a delete is stored as a write of this value. files on disk are never edited,
    // so this marker is how a newer file hides a key that an older file still has
    static final String TOMBSTONE = "__tomb__";

    static int byteSize(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    // one record on disk: key:value:checksum
    static String makeLine(String key, String value) {
        String kv = key + ":" + value;
        return kv + ":" + ChecksumCR32.calculateChecksum(kv) + "\n";
    }

    // returns {key, value}, or null when the line is broken.
    // the key ends at the first ':' and the checksum starts after the last one,
    // so the value in between can have colons of its own
    static String[] parseLine(String line) {
        int first = line.indexOf(':');
        int last = line.lastIndexOf(':');
        if (first <= 0 || last <= first) return null;

        String kv = line.substring(0, last);
        String checksum = line.substring(last + 1);
        if (!String.valueOf(ChecksumCR32.calculateChecksum(kv)).equals(checksum)) {
            return null;
        }

        return new String[] {
            line.substring(0, first),
            line.substring(first + 1, last),
        };
    }

    // SYNC makes the write wait until the bytes are on disk.
    // that is the whole promise of a write-ahead log
    static void writeToLog(Path path, String data) throws IOException {
        Files.writeString(
            path,
            data,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
            StandardOpenOption.SYNC
        );
    }

    // writes a whole file so that a crash leaves either the old file or the new one, never half:
    // write to a temp name, force the bytes to disk, then rename over the real name
    static void writeFileSafely(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");

        try (
            FileChannel channel = FileChannel.open(
                tmp,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
            )
        ) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }

        Files.move(
            tmp,
            target,
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING
        );
        syncFolder(target.toAbsolutePath().getParent());
    }

    // a rename lives in the folder, not in the file, so the folder needs its own sync
    static void syncFolder(Path folder) {
        try (FileChannel channel = FileChannel.open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // some systems (Windows) can't open a folder like this. skip it there
        }
    }

    // cleans up what a crash can leave behind in the db folder
    static void removeLeftovers() throws IOException {
        try (Stream<Path> files = Files.list(dbFolder)) {
            for (Path file : files.toList()) {
                String fileName = file.getFileName().toString();

                // a .tmp file is a write that was cut short. it was never renamed, so nothing uses it
                if (fileName.endsWith(".tmp")) {
                    Files.delete(file);
                }

                // a bloom or index file whose .dat file is gone: a compaction was deleting this SSTable
                if (fileName.endsWith(".bloom") || fileName.endsWith(".index")) {
                    String base = fileName.substring(0, fileName.lastIndexOf('.'));
                    if (Files.notExists(dbFolder.resolve(base + ".dat"))) {
                        Files.delete(file);
                    }
                }
            }
        }
    }

    static int countLines(Path path) throws IOException {
        int count = 0;
        try (BufferedReader reader = openAt(path, 0)) {
            while (reader.readLine() != null) {
                count++;
            }
        }
        return count;
    }

    // opens a file to read lines from a byte offset, not from the top
    static BufferedReader openAt(Path path, long offset) throws IOException {
        FileInputStream in = new FileInputStream(path.toFile());
        in.getChannel().position(offset);
        return new BufferedReader(
            new InputStreamReader(in, StandardCharsets.UTF_8)
        );
    }

    // returns the value as it is stored (a tombstone too), or null when the key is not in this file.
    // the file is sorted, so the search stops at the first key bigger than the one it wants
    static String searchKeyInSSTable(Path path, long offset, String key)
        throws IOException {
        try (BufferedReader reader = openAt(path, offset)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] kv = parseLine(line);

                // the checksum did not match, so this line can't be trusted
                if (kv == null) {
                    System.out.println("Skipping a broken line in " + path);
                    continue;
                }

                int cmp = kv[0].compareTo(key);
                if (cmp == 0) return kv[1];
                if (cmp > 0) return null;
            }
        }

        return null;
    }

    // numbers of the SSTable files in the folder, oldest first
    static List<Integer> sstableNumbers(Path path) throws IOException {
        List<Integer> numbers = new ArrayList<>();

        try (Stream<Path> files = Files.list(path)) {
            for (Path file : files.toList()) {
                String fileName = file.getFileName().toString();

                if (
                    fileName.startsWith("sstable_") && fileName.endsWith(".dat")
                ) {
                    String indexPart = fileName
                        .replace("sstable_", "")
                        .replace(".dat", "");

                    try {
                        numbers.add(Integer.parseInt(indexPart));
                    } catch (NumberFormatException e) {
                        // not one of ours, for example sstable_copy.dat. leave it alone
                    }
                }
            }
        }

        Collections.sort(numbers);
        return numbers;
    }
}
