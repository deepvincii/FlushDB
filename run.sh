#!/bin/sh
# builds FlushDB with plain javac and runs it. needs Java 17 or newer.
#
#   ./run.sh         start the prompt
#   ./run.sh test    run the tests
#   ./run.sh bench   run the benchmark
set -e
cd "$(dirname "$0")"

mkdir -p out
javac -d out src/main/java/com/flushdb/store/*.java

case "$1" in
  test)
    javac -cp out -d out src/test/java/com/flushdb/store/FlushDBTest.java
    java -cp out com.flushdb.store.FlushDBTest
    ;;
  bench)
    javac -cp out -d out src/test/java/com/flushdb/store/Benchmark.java
    java -cp out com.flushdb.store.Benchmark
    ;;
  *)
    java -cp out com.flushdb.store.LogManager
    ;;
esac
