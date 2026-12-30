# Benchmarks
Contents:
* [Queue latency](#queue-latency)
* [Durability](#durability)
* [Before and after a change](#before-and-after-a-change)
* [Microbenchmarks](#microbenchmarks)
* [Touching ahead](#touching-ahead)
* [All Linux measurements in one go](#all-linux-measurements-in-one-go)


## Queue latency
The `mmap-perf` module is a command line benchmark measuring the latency from appending an entry to polling it, with
concurrent senders and receivers. It runs the mmap queue or
[Chronicle Queue](https://github.com/OpenHFT/Chronicle-Queue) through the same harness, so you can compare them on your
own machine.

Download the distribution `mmap-perf-<version>.zip` from Maven Central (next to the jar of `org.tools4j:mmap-perf`,
e.g. `mvn dependency:copy -Dartifact=org.tools4j:mmap-perf:<version>:zip -DoutputDirectory=.`) and unzip it, or build
it (from the project root):
```
./gradlew :mmap-perf:installDist
```
This puts `mmap-perf.jar` and its dependencies into `mmap-perf/build/install/mmap-perf/lib` (`lib` in the unzipped
distribution); the directory can be copied to another machine. Chronicle Queue is included in the distribution, but
optional when using `mmap-perf` as a dependency. Run it with Java 17 or later:
```
java -jar mmap-perf/build/install/mmap-perf/lib/mmap-perf.jar --help
java -jar mmap-perf/build/install/mmap-perf/lib/mmap-perf.jar --queue mmap
java -jar mmap-perf/build/install/mmap-perf/lib/mmap-perf.jar --queue chronicle
```
Alternatively use the start script `mmap-perf/build/install/mmap-perf/bin/mmap-perf` (`mmap-perf.bat` on Windows), or
`./gradlew :mmap-perf:run --args='--queue mmap'`. Without options, `mmap-perf` prints its usage; `--queue mmap` runs it
with all defaults.

By default, one sender sends 11 million messages of 100 bytes at 1 million messages per second to two receivers, and
the latency percentiles of each receiver are printed after the first million (warmup) messages. Main options:

| Option                          | Description                                                  | Default            |
|---------------------------------|--------------------------------------------------------------|--------------------|
| `--queue mmap\|chronicle`       | queue implementation                                         | `mmap`             |
| `--messages <n>`                | messages per sender, including warmup                        | `11m`              |
| `--warmup <n>`                  | warmup messages per sender, not measured                     | `1m`               |
| `--rate <n>`                    | messages per second per sender, `0` for max speed            | `1m`               |
| `--length <n>`                  | message length in bytes                                      | `100`              |
| `--senders <n>`                 | sender threads                                               | `1`                |
| `--receivers <n>`               | receiver threads, each receiving all messages                | `2`                |
| `--dir <path>`                  | parent directory of the temporary queue files                | `java.io.tmpdir`   |
| `--pin [<cpus>]`                | pin senders, receivers, then mapper threads to CPUs, one each | unpinned; `2-`    |
| `--strategy <name>`             | mmap mapping strategy, e.g. `AsyncMappingStrategy`           | per accessor kind  |
| `--map-ahead <n>`               | mmap regions to map ahead (async mapping strategies only)    | `4`                |
| `--touch-ahead <mode>`          | mmap only: touch-ahead mode, `ADAPTIVE`, `REGION` or `OFF`   | `AUTO`             |
| `--mapping-idler <mode>`        | mmap only: how the mapping runtimes idle, e.g. `BUSY_SPIN`   | `BACKOFF`          |
| `--reader poller\|iterator`     | mmap only: receivers use a poller or continuous iterator     | `poller`           |
| `--prefill <mode>`              | mmap only: prefill `none`, `header`, `payload` or `both`     | `none`             |
| `--checksums <mode>`            | mmap only: store a checksum per message, `on`, `off`, `auto` | `auto`, on on disk |
| `--sync <mode>`                 | mmap only: sync messages to disk, `on`, `off`, `auto`        | `auto`, on on disk |
| `--sync-interval <time>`        | mmap only: background sync interval, e.g. `10ms`; `0` syncs only when senders close | `1ms` |
| `--sync-request <n>`            | mmap only: senders request a sync after every n messages, `0` for none | `0` |
| `--durable-only`                | mmap only: receivers read durable messages only, so the latency includes syncing | off |
| `--syncer-idler <mode>`         | mmap only: how the syncer runtime idles, e.g. `BUSY_SPIN`    | `BACKOFF`          |

Run `--help` for all options. Other mmap settings can be passed as system properties (see `QueueConfigurations`), e.g.
`java -Dmmap.queue.pollerHeaderRegionCacheSize=4 -jar mmap-perf/build/install/mmap-perf/lib/mmap-perf.jar --queue mmap`.

Notes:
* Results depend heavily on the machine: for stable numbers use a quiet machine (or isolated cores), a fast local disk
  or `--dir /dev/shm` on Linux, and enough messages for the JIT to warm up.
* Durability: with `--sync on --durable-only` and `--sync-request <n>` or a `--sync-interval`, the latency runs from
  claiming a message to reading it once it is synced to disk, as an application acting on durable messages only sees
  it. The default syncer idler `BACKOFF` parks up to 1 ms between rounds, which adds up to that much to each sync
  requested while it parks; for syncing on the hot path try `--syncer-idler BUSY_SPIN`, which costs a CPU. Syncing is
  meaningless on a memory file system such as tmpfs, where `--sync auto` turns it off: use a `--dir` on disk.
* `--pin` assigns one CPU per thread from the given CPU list (e.g. `2-7` or `2,4,6,8`; without a list from CPU 2 up to
  the highest online CPU, leaving CPUs 0 and 1 to the OS and other processes), first to the senders, then to the
  receivers, and the remaining CPUs to the mmap mapping runtime threads. Pinning is supported on Linux only, through FFM
  on Java 22 or later, otherwise Agrona if on the class path, otherwise the `taskset` command (choose one with
  `-Dmmap.core.threadAffinity=FFM|AGRONA|TASKSET`, and see [JVM options](jvm-options.md)); elsewhere a warning is logged
  and threads run unpinned. Pin to isolated cores for the most stable latencies.

## Durability
`bin/mmap-perf-sync` in the distribution (or in `mmap-perf/build/install/mmap-perf/bin` after
`./gradlew :mmap-perf:installDist`) runs a fixed matrix of 66 scenarios measuring the latency of durable messages, in
about 15 minutes: from claiming a message to reading it once it is synced to disk, with the syncer idling with back-off
or busy spinning, senders requesting a sync after every message or batch, or the syncer syncing at an interval; one
sender at 10k, 100k and 1m messages per second or two at 5k, 50k and 500k each; 100-byte messages and some with 1000
bytes; plus a baseline without syncing. It prints the results as a Markdown table with a column per setting.
`--bytes 100|1000` and `--speed slow|medium|fast` (comma separated lists) run only part of it, e.g. the fast rates of
100-byte messages:
```
mmap-perf-sync run --dir /data --bytes 100 --speed fast
```
Pass a `--dir` on a disk, not on tmpfs. Without arguments it prints its usage and the scenarios. See
[Queues](queues.md#syncer-runtime-and-latency) for results on a MacBook.

From source, the JUnit performance test `SyncLatencyPerf`
(`./gradlew :mmap-queue:perfTest --tests "org.tools4j.mmap.queue.perf.SyncLatencyPerf"`) measures the time an appender
waits until its entries are durable, through `Appender.sync(..)` or by spinning on `isSynced()`. `SyncedPageTouchPerf`
(`./gradlew :mmap-mapping:perfTest --tests "org.tools4j.mmap.mapping.perf.SyncedPageTouchPerf"`, optionally with
`-Pperf.touchPages=0,1,2,4`) measures writes and reads next to pages just synced, which Linux write-protects when
writing them back, with the given numbers of pages nearest to the appender touched after each sync, through the
appender's mapping or the syncer's.

## Before and after a change
To compare the mmap queue before and after a change, `mmap-perf/perf-baseline.sh run` (from source) runs a fixed set of
scenarios several times and summarises them (one receiver each, so that the busy-spinning threads leave CPUs to the
mapping runtime, JIT and GC; two senders and two receivers only with 6 CPUs or more);
`mmap-perf/perf-baseline.sh compare <before> <after>` prints two runs side by side, and
`compare <before>... -- <after>...` pools several runs per side, so that the spread between runs shows how large a
change must be to be real. Without arguments it prints its usage.

## Microbenchmarks
`mmap-perf` also contains [JMH](https://github.com/openjdk/jmh) microbenchmarks of the library's internals, e.g. the
memory buffers compared with Agrona's `UnsafeBuffer`, Chronicle Bytes, Netty's `ByteBuf` and the JDK's `ByteBuffer`.
They are not published; run them from source, with Gradle on Java 22 or later (for the memory access through FFM):
```
./gradlew :mmap-perf:jmh -Pjmh='BufferLoopBenchmark -f 1 -p implementation=MEMORY_BUFFER_UNSAFE,AGRONA'
mmap-perf/jmh-matrix.sh run --with all
mmap-perf/jmh-matrix.sh run --with agrona readLongsAcquire writeLongsRelease
```
`-Pjmh` takes the JMH command line arguments (`-Pjmh='-h'` lists them). `jmh-matrix.sh run` runs all buffer
benchmarks, or only those named, and prints one table. It measures the memory buffers with Unsafe, and adds other
implementations with `--with`: the memory buffers without the alignment check of ordered accesses or with FFM,
Agrona, Chronicle, Netty with and without Unsafe, the fastest prototype of the earlier benchmarks, the JDK's
`ByteBuffer`, or all. Without arguments it prints its usage.

`FileExtensionBenchmark` compares the file initialiser `ZERO` allocating new file space with `fallocate` against
writing zeros, with `LAZY` for reference: each operation extends a file by one 2 MB region and writes to each new page
through a mapping, single shots of 64 regions, so the score divided by 64 is the time per region. It needs Linux with
Java 22 or later, where `ZERO_FALLOCATE` calls `fallocate` (see [Zero fill](jvm-options.md#zero-fill)); elsewhere it
writes zeros as well:
```
./gradlew :mmap-perf:jmh -Pjmh='FileExtensionBenchmark'
```

## Touching ahead
The defaults of [touching ahead](mappings.md#touching-ahead) come from `linux-perf.sh` runs (topic `touch-ahead`, see
below) on GitHub's runners with four CPUs, x86-64 (two cores with two threads each) and ARM (Neoverse-N2, four cores),
Java 25, five runs per scenario of `perf-baseline.sh`; their disk is ext4 mounted with `nobarrier` and `data=writeback`,
so syncs do not wait for the storage to persist the data, and durable latencies there are lower than on a disk that
does. Latency in microseconds, medians over all receivers of all runs, ARM:

| Scenario | Touching | p50 | p99 | p99.9 | p99.99 |
|---|---|---|---|---|---|
| on disk, 1000-byte messages near the disk's limit | whole regions | 0.42 | 103 | 10953 | 12198 |
| | adaptively | 0.42 | 7.9 | 84 | 501 |
| on disk, 10000-byte messages at 30k msg/s | whole regions | 0.97 | 3.2 | 18 | 51 |
| | adaptively | 1.03 | 1.3 | 13 | 55 |
| on `/dev/shm`, 10000-byte messages at 100k msg/s | whole regions | 0.64 | 1.1 | 14 | 101 |
| | adaptively | 0.66 | 4.0 | 17 | 355 |

On disk, touching whole regions touches pages long before they are written, which holds up writeback once the disk is
near its limit; touching adaptively avoids it, with medians up to 7 % higher. In memory there is no writeback: medians
were the same, and the tails lower with whole regions on ARM, mixed on x86-64, where adaptively was lower with longer
messages. Populating through `madvise` had lower tails than touching page by page on ARM, e.g. on `/dev/shm` at p99.9
2.5 rather than 5.5 µs in the latency scenario, but not on x86-64 with longer messages on `/dev/shm`, where populating
whole regions had tails at p99.9 of about 1 ms with 1000- and 10000-byte messages, touching page by page about 12 µs, in
repeated runs. Without populating, touching whole regions page by page had higher tails than touching adaptively on ARM,
e.g. on `/dev/shm` at p99.9 7946 rather than 306 µs in the throughput scenario and 11.7 rather than 7.1 µs with
1000-byte messages, hence `AUTO` touches adaptively in memory where pages are not populated. On x86-64 it had the lowest
tails of all, but there the mapping runtime shares a core with the sender or receiver, and touching adaptively keeps it
busier. Letting the mapping runtime busy spin, or pinning it with the sender and receiver, raised the tails on these
four CPUs.

Readers gain from touching ahead too: without it, the receivers had 6 to 9 times as many page faults on disk (about
460k rather than 50k to 70k over all runs) and 1.5 to 4 times as many on `/dev/shm`, and higher tails at p99.9 in
most scenarios (e.g. +86 to +126 % on `/dev/shm` in the latency scenario), while medians changed by less than 20 %
either way.

Touching ahead works backward as well, e.g. for an entry iterator reading backward: `IteratorTouchAheadBenchmark`
(topic `touch-back`) reads 10M entries of 100 bytes and 3M of 1000 bytes forward and backward, the queue in the page
cache, with some work between entries. The reading thread's page faults per 1000 entries, on disk and on `/dev/shm`,
x86-64 and ARM:

| Entries | Touching nothing | Touching adaptively or whole regions |
|---|---|---|
| 100 bytes, forward or backward | 1.3 to 1.9 | 0.00 to 0.02 |
| 1000 bytes, forward or backward | 13 to 16 | 0.02 to 0.08 |

Without touching, only every 16th page faults, as the kernel maps 16 pages around a read fault. With 1000-byte
entries, touching lowered p99 per entry from 3.0 to 4.0 µs to 0.8 to 1.0 µs on x86-64, and from 1.6 to 2.1 µs to
0.41 to 0.43 µs on ARM, backward as forward; medians changed little, and the tails beyond p99 were the same with and
without touching.

## All Linux measurements in one go
`mmap-perf/linux-perf.sh run` (from source, Linux, Java 25) runs the measurements above that depend on Linux in one go:
queue latency on disk, `/dev/shm`, `tmpfs` with `huge=always`, and `hugetlbfs` (huge pages, pre-touching), the cost of
syncing and checksums, the latency of durable messages, zero fill and checksums; touching ahead (`touch-ahead`, and
reading backward `touch-back`), the JMH matrix and mmap against Chronicle Queue only when named. It writes the results,
a `summary.md` comparing the runs, and an archive of both to `mmap-perf/results/linux-perf/<timestamp>`:
```
sudo mmap-perf/linux-perf-setup.sh setup        # huge pages, the tmpfs mounts and SMT off, needs root
mmap-perf/linux-perf.sh run                     # about 2.5 hours, --quick about half
mmap-perf/linux-perf.sh run --dry-run           # only prints what would run, and the estimated time
sudo mmap-perf/linux-perf-setup.sh teardown
```
Without the setup, the runs needing its file systems are skipped with a warning naming the reason, or run on other
mounts given by environment variables. It first prints what runs and what is skipped; given the output directory of
an interrupted run with `--out`, it continues where that stopped, and `summary <dir>` writes the summary and the
archive of what an interrupted run has done so far. Without arguments it prints its usage.
