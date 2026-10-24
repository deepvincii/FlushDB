# A LSM Tree Database - from scratch
![](./assets/wal.webp)

FlushDB is a small key-value store built as a log-structured merge tree. It is about 1,000 lines of plain Java with no libraries. It has a write-ahead log, a memtable, SSTables, bloom filters, a sparse index, compaction and range scans. It keeps every confirmed write when the process is killed.

## What is LSM or Log Structured Merge tree database?
A Log-Structured Merge Tree is a write-optimized data structure commonly used in modern databases such as Apache Cassandra and LevelDB.

It never changes a file in place. A write is appended to a log and kept in memory. When memory fills up, it is written out as one sorted file. Sorted files are merged later. Appending is the cheapest thing a disk can do, so writes are fast. Reads pay for it: a key may be in memory or in any file. Most of the design is about making reads cheap again.

### Layers
- **Write-ahead Logger (WAL)**: Every write is appended to `data/wal.log` and synced before it is confirmed. If the system crashes, the memtable is rebuilt from the log.
- **Memtable**: An in-memory sorted map (`TreeMap`) that holds the newest key-value pairs.
- **Sorted String Table (SSTable)**: Once the memtable passes 64 KB it is flushed to an SSTable, a sorted file on disk that is never changed again.
- **Bloom Filters**: One per SSTable, kept in memory. It answers "is this key definitely not in this file?", so a read can skip the file without touching the disk.
- **Sparse Index**: One per SSTable, kept in memory. It holds every 16th key and the byte where its line starts. A read seeks close to the key and scans at most 16 lines.
- **Compaction**: When 4 SSTables pile up, they are merged into one. Old values and deleted keys are dropped in the merge.

## Run it
Needs Java 17 or newer. No build tool, no libraries.

```
./run.sh          # start the prompt
./run.sh test     # run the tests
./run.sh bench    # run the benchmark
```

## Commands

| Command | What it does |
|---|---|
| `set <key> <value>` | Store a value. The value can have spaces and colons. The key can't. |
| `get <key>` | Print the value, or `(nil)` |
| `del <key>` | Delete a key |
| `scan <from> <to>` | Print every key in the range, both ends included, in sorted order |
| `flush` | Write the memtable to an SSTable now |
| `compact` | Merge all SSTables into one now |
| `stats` | Show what is in memory and on disk |
| `exit` | Quit |

A sample session:

```
> set name ada
OK
> set lang java
OK
> set note hello big world
OK
> del lang
OK
> get lang
(nil)
> flush
Flushed MemTable to: data/db/sstable_1.dat
> set name grace
OK
> set year 1952
OK
> flush
Flushed MemTable to: data/db/sstable_2.dat
> get name
grace
> scan a z
name = grace
note = hello big world
year = 1952
(3 keys)
> compact
Compacted 2 SSTables into: data/db/sstable_3.dat (3 keys)
> stats
memtable: 0 keys, 0 bytes (flushes at 65536)
sstables: 1 files [3] (merges at 4)
```

## Flow

Write:
```
Client Write
     ↓
Append to WAL and sync (durable)
     ↓
Insert into MemTable (fast access)
     ↓
MemTable passes 64 KB
     ↓
Flush to SSTable (immutable on disk), then clear the WAL
     ↓
4 SSTables on disk
     ↓
Compact: merge them into one, drop old values and tombstones
```

Read:
```
Client Read
     ↓
MemTable                              → found: done
     ↓
SSTables, newest first. For each file:
     bloom filter says "not here"     → skip the file, no disk read
     sparse index                     → seek to the nearest marked key
     scan up to 16 lines              → found: done
     ↓
(nil)
```

The newest file is checked first because the first hit is the latest value. A delete is a write of the marker value `__tomb__` (a tombstone). Files are never edited, so the marker in a newer file is what hides the value in an older one.

## Files on disk

```
data/
  wal.log             writes that are not flushed yet
  db/
    sstable_3.dat     sorted key-value lines
    sstable_3.bloom   bloom filter for that file
    sstable_3.index   every 16th key and its byte offset
```

Every line in `wal.log`, `.dat` and `.index` has the same shape, `key:value:checksum`:

```
name:grace:2147808351
note:hello big world:3916096405
year:1952:2876462766
```

The checksum is a CRC32 of `key:value`. The key ends at the first colon and the checksum starts after the last one, so a value can hold colons. A line whose checksum does not match is never used.

The files are plain text on purpose. You can `cat` them and see what the database did.

## What happens on a crash

| The crash hits | What is on disk | What the next start does |
|---|---|---|
| in the middle of a `set` | a half-written last line in the log | The checksum fails. The line is dropped and the log is cut back to the good records. The write was never confirmed. |
| after a `set` was confirmed | the full line in the log | Replays it into the memtable. |
| during a flush, before the rename | `sstable_N.dat.tmp` and the full log | Deletes the temp file and replays the log. |
| during a flush, after the rename | the new SSTable and the full log | Loads the SSTable and replays the log. The same data is flushed a second time later, which is harmless. |
| during a compaction, before the rename | a temp file and all the old SSTables | Deletes the temp file. The old files still hold everything. |
| during a compaction, while old files are deleted | the merged file and some old files | Reads stay right, and the next compaction cleans up. |

Two rules make this work:

1. A file gets its real name only when it is complete and synced: write to a temp name, fsync, rename. The log is cleared only after that.
2. Compaction deletes old files oldest first. A tombstone always sits in a newer file than the value it hides, so the tombstone is never deleted before that value.

`./run.sh test` acts out each row. One test starts the database as its own process, writes 300 keys, kills it with `kill -9`, and checks that every confirmed write is still there.

## Benchmark

`./run.sh bench` writes 20,000 keys of about 110 bytes each in random order. Then it reads 2,000 keys that exist and 2,000 that don't, with the bloom filter and the index turned off in turn. One run on an Apple M5 laptop:

Writes: about 21,000 per second, each one synced to the log.

Reads, in microseconds per `get`:

| | 8 SSTables, key exists | 8 SSTables, key missing | 1 SSTable, key exists | 1 SSTable, key missing |
|---|---:|---:|---:|---:|
| bloom + index | 23.5 | 2.3 | 12.7 | 0.3 |
| index only | 73.0 | 107.7 | 16.7 | 14.0 |
| bloom only | 152.8 | 13.0 | 952.6 | 10.6 |
| neither (full scan) | 599.1 | 1216.4 | 948.6 | 1040.7 |

What the numbers say:

- **The bloom filter matters most for missing keys.** With 8 files, a miss costs 2.3 µs with it and 107.7 µs without. Without it, a miss has to open every file.
- **The index matters most for keys that exist.** With 1 file, a hit costs 12.7 µs with it and 952.6 µs without. It turns a scan of half the file into one seek and at most 16 lines.
- **Compaction helps on top of both.** With both on, going from 8 files to 1 takes a hit from 23.5 µs to 12.7 µs and a miss from 2.3 µs to 0.3 µs.

Numbers move a little between runs.

## Limits

- One thread, one process. Nothing stops two copies from running on the same folder.
- Compaction merges every file into one, every time. That is simple, and it lets tombstones go at once, but it rewrites all the data again and again. Real stores merge in levels or size tiers.
- Compaction runs inside the write that started it, so that write waits.
- Files are text, one line per record. No blocks and no compression. A key can't hold a colon or a space, and nothing can hold a newline.
- A scan builds its result in memory.
- Log replay stops at the first bad line. That is right for a write cut short by a crash. Damage in the middle of the log would also drop the good records after it.
- On macOS a sync does not force the drive's own write cache (see `man fsync`). A crash or kill of the process can't lose a confirmed write, but a power cut still can.

## Code map

| File | What is in it |
|---|---|
| `LogManager.java` | The prompt, `set` / `get` / `del` / `scan`, the memtable, log replay |
| `MemTableLimit.java` | When to flush, and the flush |
| `SSTable.java` | Reading SSTables, the SSTable writer, bloom filters and indexes in memory |
| `Compaction.java` | The k-way merge |
| `BloomFilter.java` | The bloom filter and its file format |
| `Utils.java` | The line format, safe file writes, small helpers |
| `ChecksumCR32.java` | CRC32 |
| `FlushDBTest.java`, `Benchmark.java` | Tests and benchmark, under `src/test` |
