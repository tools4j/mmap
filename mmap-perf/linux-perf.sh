#!/usr/bin/env bash
#
# Runs the outstanding measurements on Linux in one go: huge pages and pre-touching, the cost and the latency of
# syncing, zero fill, checksums, and when named the JMH buffer matrix and mmap against Chronicle Queue. Runs needing
# the file systems of linux-perf-setup.sh are skipped with a warning where they are missing, so that it also runs
# without root. Results, a summary and an archive of both go to one directory; a run given the same directory again
# skips what is done.
#
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PERF="$ROOT/mmap-perf"
DEFAULT_TOPICS=(check hugepages sync-cost sync-latency zerofill checksums)
ALL_TOPICS=("${DEFAULT_TOPICS[@]}" touch-ahead touch-adaptive touch-capped touch-rate touch-window \
    touch-max jmh-matrix chronicle)
GB_KB=$((1024 * 1024))

DISK_DIR="${DISK_DIR:-$ROOT/build/linux-perf-queues}"
SHM_DIR="${SHM_DIR:-/dev/shm}"
THP_ALWAYS_DIR="${THP_ALWAYS_DIR:-/mnt/mmap-thp-always}"
HUGETLBFS_DIR="${HUGETLBFS_DIR:-/mnt/mmap-huge}"
PIN_SET="${PIN+set}"
PIN="${PIN-2-}"
SETUP_HINT="run sudo mmap-perf/linux-perf-setup.sh setup"
#logs the run-ahead mappers' statistics when closed, with the touch-ahead distances
TOUCH_LOG="-Dorg.slf4j.simpleLogger.log.org.tools4j.mmap.mapping.unsafe.AsyncRunAheadRegionMapper=debug"

usage() {
    cat <<EOF
Usage:
  $0 run [--quick] [--dry-run] [--out <dir>] [<topic>...]
      runs the topics, by default:
        ${DEFAULT_TOPICS[*]}
      prints first what runs, what is skipped and why, and the estimated time; writes the results, summary.md and
      an archive of both to the output directory (default mmap-perf/results/linux-perf/<timestamp>); given an
      earlier output directory, it skips what is done there
  $0 summary <dir>
      writes summary.md of an earlier run anew, also of an interrupted one, prints it, and packs the directory
      into <dir>.tar.gz
  $0 -h | --help
      prints this help

Topics:
  check          etc/linux-checks/HugePageCheck.java: the kernel's behaviour on this machine (3 min)
  hugepages      perf-baseline.sh runs on disk (pre-touch through madvise and by touching), /dev/shm, tmpfs with
                 huge=always and hugetlbfs (5 runs of 8 min), with the CPU per thread from pidstat if installed
                 (package sysstat), the huge page, page fault and compaction counters of /proc/vmstat and the
                 shmem folios per size per run, and the page faults per thread of the perf JVMs
  sync-cost      perf-baseline.sh runs on disk syncing at 1 and 10 ms intervals, and with checksums on and off,
                 compared with the run on disk of hugepages, which runs too if not done (4 runs of 8 min)
  sync-latency   bin/mmap-perf-sync, the latency of durable messages (15 min), SyncLatencyPerf (3 min), and
                 SyncedPageTouchPerf, writes and reads after syncs with 0 to 8 pages touched (2 min)
  zerofill       FileExtensionBenchmark on disk and on /dev/shm (2 x 3 min)
  checksums      LongChecksumBenchmark and RangeChecksumBenchmark (6 min)
  touch-ahead    prototype: perf-baseline.sh runs touching 64 KB, 256 KB and 1 MB ahead of the position through
                 madvise, against pre-touching whole regions through madvise and by touching, on disk, /dev/shm and
                 on disk syncing every 1 ms (11 runs of 8 min)
  touch-adaptive prototype: perf-baseline.sh runs of latency, throughput, length-1000 and length-10000 touching
                 nothing, whole regions, 256 KB ahead, and ahead at adaptive distances with three settings, on disk,
                 and whole regions and adaptively on /dev/shm, with the distances chosen (8 runs of 8 min)
  touch-capped   prototype: like touch-adaptive, with 64 KB ahead and the lower adaptive setting touching 32, 64
                 or 128 KB per round or unlimited, the proposed one 64 KB per round, length-10000 at 30k msg/s on
                 disk, and whole regions and the lower setting at 64 KB per round on /dev/shm (10 runs of 8 min)
  touch-rate     prototype: like touch-capped, touching ahead at the requester's rate times a lead time of 250 us
                 or 1 ms, the rate a decaying peak or an average plus deviations, 32 KB per round, against whole
                 regions, nothing and the lower adaptive setting at 32 KB per round, on disk, and whole regions and
                 both rates with 1 ms on /dev/shm (10 runs of 8 min)
  touch-window   prototype: like touch-rate, the average rate sampled over at least 8 pages, 500 us, 1 ms and 2 ms
                 ahead up to the mapping size, against whole regions and the lower adaptive setting at 32 KB per
                 round, on disk, and 1 ms ahead against both on /dev/shm (8 runs of 8 min)
  touch-max      prototype: like touch-window, the average rate 1 ms ahead up to 256 KB or 512 KB, against whole
                 regions and the lower adaptive setting at 32 KB per round, on disk, and 1 ms ahead up to the
                 mapping size against whole regions on /dev/shm (6 runs of 8 min)
  jmh-matrix     jmh-matrix.sh run --with all, all buffer benchmarks of all implementations (about 3 h)
  chronicle      mmap and Chronicle Queue alternately at mmap-perf's defaults, RUNS times each (5 min)

Options:
  --quick        2 runs per perf-baseline.sh scenario instead of 5, one fork per JMH benchmark: about half the time
  --dry-run      prints what would run, what is skipped and why, and the estimated time, then exits
  --out <dir>    the output directory

Environment (defaults in brackets):
  JAVA_HOME       the JDK, Java 25 or later [java on the path]
  DISK_DIR        a directory on a local disk for the queue files, 5 GB free [build/linux-perf-queues]
  SHM_DIR         tmpfs as the system mounts it, 5 GB free [/dev/shm]
  THP_ALWAYS_DIR  tmpfs effectively mounted huge=always, 5 GB free [/mnt/mmap-thp-always]
  HUGETLBFS_DIR   hugetlbfs with 2 MB pages, 1600 of them free [/mnt/mmap-huge]
  PIN             CPUs for mmap-perf's --pin, empty for none; needs 6 CPUs, whole cores with simultaneous
                  multithreading off, which linux-perf-setup.sh does [2-, on hybrid CPUs the performance cores
                  but the first two]
  RUNS            runs per perf-baseline.sh scenario and of chronicle [5, 2 with --quick]

The /mnt directories are mounted by linux-perf-setup.sh, which needs root; without them, the runs needing them are
skipped, or point the variables to other mounts. Keep the machine otherwise idle while it runs.
EOF
}

#--- the runs ---

# all runs of the topics, in order, each once
runs_of() {
    local topic
    for topic in "$@"; do
        case "$topic" in
            check) echo check ;;
            hugepages) echo disk disk-touch shm thp-always hugetlbfs ;;
            sync-cost) echo disk sync-1ms sync-10ms checksums-on checksums-off ;;
            sync-latency) echo sync-matrix sync-latency-perf synced-page-touch ;;
            zerofill) echo zerofill-disk zerofill-shm ;;
            checksums) echo long-checksum range-checksum ;;
            touch-ahead) echo disk disk-touch disk-ahead-64k disk-ahead-256k disk-ahead-1m \
                shm shm-touch shm-ahead-256k sync-1ms sync-1ms-touch sync-1ms-ahead-256k ;;
            touch-adaptive) echo ad-none ad-whole ad-fixed ad-auto ad-low ad-high ad-whole-shm ad-auto-shm ;;
            touch-capped) echo cap-whole cap-none cap-fixed-64k cap-low cap-low-32k cap-low-64k cap-low-128k \
                cap-auto-64k cap-whole-shm cap-low-64k-shm ;;
            touch-rate) echo rt-whole rt-none rt-low-32k rt-peak-250 rt-peak-1000 rt-ema-250 rt-ema-1000 \
                rt-whole-shm rt-peak-1000-shm rt-ema-1000-shm ;;
            touch-window) echo wn-whole wn-low-32k wn-ema-500 wn-ema-1000 wn-ema-2000 \
                wn-whole-shm wn-low-32k-shm wn-ema-1000-shm ;;
            touch-max) echo mx-whole mx-low-32k mx-ema-256k mx-ema-512k mx-whole-shm mx-ema-1000-shm ;;
            jmh-matrix) echo jmh-matrix ;;
            chronicle) echo chronicle ;;
            *) echo "Unknown topic: $topic, must be one of: ${ALL_TOPICS[*]}" >&2; return 1 ;;
        esac
    done | tr ' ' '\n' | awk '!seen[$0]++'
}

# the perf-baseline.sh runs: location|JAVA_OPTS|mmap-perf options|description|scenarios if not the default ones
baseline() {
    local ad="latency throughput length-1000 length-10000" auto="-Dmmap.mapping.touchAhead=AUTO $TOUCH_LOG"
    local cap="latency throughput length-1000 length-10000-30k" chunk="-Dmmap.mapping.touchAheadChunk"
    local low="$auto -Dmmap.mapping.touchAheadFactor=2 -Dmmap.mapping.touchAheadMin=8192 $(
        )-Dmmap.mapping.touchAheadMax=524288 -Dmmap.mapping.touchAheadDecayShift=4"
    local lowtext="adaptive: factor 2, 8 KB to 512 KB, decay 1/16"
    local rate="$TOUCH_LOG $chunk=32768 -Dmmap.mapping.touchAheadMax=1048576 -Dmmap.mapping.touchAhead"
    local peak="$rate=RATE_PEAK" ema="$rate=RATE_EMA" lead="-Dmmap.mapping.touchAheadLeadMicros"
    local ratetext="16 KB to 1 MB, 32 KB per round"
    local wema="$TOUCH_LOG $chunk=32768 -Dmmap.mapping.touchAhead=RATE_EMA $lead"
    local wtext="average + 4 deviations, half-life 1 ms, 16 KB to the mapping size, 32 KB per round"
    local max="-Dmmap.mapping.touchAheadMax" mtext="average + 4 deviations, half-life 1 ms, 1 ms ahead, 16 KB"
    case "$1" in
        mx-whole) echo "disk|$TOUCH_LOG||local disk, whole regions|$cap" ;;
        mx-low-32k) echo "disk|$low $chunk=32768||local disk, $lowtext, 32 KB per round|$cap" ;;
        mx-ema-256k) echo "disk|$wema=1000 $max=262144||local disk, $mtext to 256 KB, 32 KB per round|$cap" ;;
        mx-ema-512k) echo "disk|$wema=1000 $max=524288||local disk, $mtext to 512 KB, 32 KB per round|$cap" ;;
        mx-whole-shm) echo "shm|$TOUCH_LOG||/dev/shm, whole regions|$ad" ;;
        mx-ema-1000-shm) echo "shm|$wema=1000||/dev/shm, 1 ms ahead, $wtext|$ad" ;;
        wn-whole) echo "disk|$TOUCH_LOG||local disk, whole regions|$cap" ;;
        wn-low-32k) echo "disk|$low $chunk=32768||local disk, $lowtext, 32 KB per round|$cap" ;;
        wn-ema-500) echo "disk|$wema=500||local disk, 500 us ahead, $wtext|$cap" ;;
        wn-ema-1000) echo "disk|$wema=1000||local disk, 1 ms ahead, $wtext|$cap" ;;
        wn-ema-2000) echo "disk|$wema=2000||local disk, 2 ms ahead, $wtext|$cap" ;;
        wn-whole-shm) echo "shm|$TOUCH_LOG||/dev/shm, whole regions|$ad" ;;
        wn-low-32k-shm) echo "shm|$low $chunk=32768||/dev/shm, $lowtext, 32 KB per round|$ad" ;;
        wn-ema-1000-shm) echo "shm|$wema=1000||/dev/shm, 1 ms ahead, $wtext|$ad" ;;
        rt-whole) echo "disk|$TOUCH_LOG||local disk, whole regions|$cap" ;;
        rt-none) echo "disk|-Dmmap.mapping.touchAhead=NONE||local disk, touching nothing|$cap" ;;
        rt-low-32k) echo "disk|$low $chunk=32768||local disk, $lowtext, 32 KB per round|$cap" ;;
        rt-peak-250) echo "disk|$peak $lead=250||local disk, peak rate, half-life 1 ms, 250 us ahead, $ratetext|$cap" ;;
        rt-peak-1000) echo "disk|$peak $lead=1000||local disk, peak rate, half-life 1 ms, 1 ms ahead, $ratetext|$cap" ;;
        rt-ema-250) echo "disk|$ema $lead=250||local disk, average + 4 deviations, half-life 1 ms, 250 us ahead, $(
            )$ratetext|$cap" ;;
        rt-ema-1000) echo "disk|$ema $lead=1000||local disk, average + 4 deviations, half-life 1 ms, 1 ms ahead, $(
            )$ratetext|$cap" ;;
        rt-whole-shm) echo "shm|$TOUCH_LOG||/dev/shm, whole regions|$ad" ;;
        rt-peak-1000-shm) echo "shm|$peak $lead=1000||/dev/shm, peak rate, half-life 1 ms, 1 ms ahead, $ratetext|$ad" ;;
        rt-ema-1000-shm) echo "shm|$ema $lead=1000||/dev/shm, average + 4 deviations, half-life 1 ms, 1 ms ahead, $(
            )$ratetext|$ad" ;;
        cap-whole) echo "disk|$TOUCH_LOG||local disk, whole regions|$cap" ;;
        cap-none) echo "disk|-Dmmap.mapping.touchAhead=NONE||local disk, touching nothing|$cap" ;;
        cap-fixed-64k) echo "disk|-Dmmap.mapping.touchAhead=65536 $TOUCH_LOG||local disk, 64 KB ahead|$cap" ;;
        cap-low) echo "disk|$low||local disk, $lowtext, unlimited per round|$cap" ;;
        cap-low-32k) echo "disk|$low $chunk=32768||local disk, $lowtext, 32 KB per round|$cap" ;;
        cap-low-64k) echo "disk|$low $chunk=65536||local disk, $lowtext, 64 KB per round|$cap" ;;
        cap-low-128k) echo "disk|$low $chunk=131072||local disk, $lowtext, 128 KB per round|$cap" ;;
        cap-auto-64k) echo "disk|$auto $chunk=65536||local disk, adaptive: factor 4, 16 KB to the mapping size, $(
            )decay 1/64, 64 KB per round|$cap" ;;
        cap-whole-shm) echo "shm|$TOUCH_LOG||/dev/shm, whole regions|$ad" ;;
        cap-low-64k-shm) echo "shm|$low $chunk=65536||/dev/shm, $lowtext, 64 KB per round|$ad" ;;
        ad-none) echo "disk|-Dmmap.mapping.touchAhead=NONE||local disk, touching nothing|$ad" ;;
        ad-whole) echo "disk|$TOUCH_LOG||local disk, whole regions|$ad" ;;
        ad-fixed) echo "disk|-Dmmap.mapping.touchAhead=262144 $TOUCH_LOG||local disk, 256 KB ahead|$ad" ;;
        ad-auto) echo "disk|$auto||local disk, adaptive: factor 4, 16 KB to the mapping size, decay 1/64|$ad" ;;
        ad-low) echo "disk|$auto -Dmmap.mapping.touchAheadFactor=2 -Dmmap.mapping.touchAheadMin=8192 $(
            )-Dmmap.mapping.touchAheadMax=524288 -Dmmap.mapping.touchAheadDecayShift=4||$(
            )local disk, adaptive: factor 2, 8 KB to 512 KB, decay 1/16|$ad" ;;
        ad-high) echo "disk|$auto -Dmmap.mapping.touchAheadFactor=8 -Dmmap.mapping.touchAheadMin=65536 $(
            )-Dmmap.mapping.touchAheadDecayShift=8||local disk, adaptive: factor 8, 64 KB to the mapping size, $(
            )decay 1/256|$ad" ;;
        ad-whole-shm) echo "shm|$TOUCH_LOG||/dev/shm, whole regions|$ad" ;;
        ad-auto-shm) echo "shm|$auto||/dev/shm, adaptive: factor 4, 16 KB to the mapping size, decay 1/64|$ad" ;;
        disk) echo "disk|||local disk" ;;
        disk-touch) echo "disk|-Dmmap.mapping.preTouch=TOUCH||local disk, pre-touching by touching, not madvise" ;;
        disk-ahead-64k) echo "disk|-Dmmap.mapping.touchAhead=65536||local disk, touching 64 KB ahead" ;;
        disk-ahead-256k) echo "disk|-Dmmap.mapping.touchAhead=262144||local disk, touching 256 KB ahead" ;;
        disk-ahead-1m) echo "disk|-Dmmap.mapping.touchAhead=1048576||local disk, touching 1 MB ahead" ;;
        shm) echo "shm|||/dev/shm as mounted" ;;
        shm-touch) echo "shm|-Dmmap.mapping.preTouch=TOUCH||/dev/shm, pre-touching by touching, not madvise" ;;
        shm-ahead-256k) echo "shm|-Dmmap.mapping.touchAhead=262144||/dev/shm, touching 256 KB ahead" ;;
        thp-always) echo "always|||tmpfs huge=always" ;;
        hugetlbfs) echo "hugetlbfs|||hugetlbfs" ;;
        sync-1ms) echo "disk||--sync on --sync-interval 1ms|local disk, syncing every 1 ms" ;;
        sync-10ms) echo "disk||--sync on --sync-interval 10ms|local disk, syncing every 10 ms" ;;
        sync-1ms-touch) echo "disk|-Dmmap.mapping.preTouch=TOUCH|--sync on --sync-interval 1ms|$(
            )local disk, syncing every 1 ms, pre-touching by touching" ;;
        sync-1ms-ahead-256k) echo "disk|-Dmmap.mapping.touchAhead=262144|--sync on --sync-interval 1ms|$(
            )local disk, syncing every 1 ms, touching 256 KB ahead" ;;
        checksums-on) echo "disk||--sync off --checksums on|local disk, no sync, checksums" ;;
        checksums-off) echo "disk||--sync off --checksums off|local disk, no sync, no checksums" ;;
        *) return 1 ;;
    esac
}

# location|description|minutes of the other runs
other() {
    case "$1" in
        check) echo "none|HugePageCheck|3" ;;
        sync-matrix) echo "disk|mmap-perf-sync matrix|15" ;;
        sync-latency-perf) echo "repo|SyncLatencyPerf, queue in mmap-queue/build|3" ;;
        synced-page-touch) echo "repo|SyncedPageTouchPerf, 0 to 8 pages touched after syncs, in mmap-mapping/build|2" ;;
        zerofill-disk) echo "disk|FileExtensionBenchmark on disk|3" ;;
        zerofill-shm) echo "shm|FileExtensionBenchmark on /dev/shm|3" ;;
        long-checksum) echo "none|LongChecksumBenchmark|2" ;;
        range-checksum) echo "none|RangeChecksumBenchmark|4" ;;
        jmh-matrix) echo "none|jmh-matrix.sh run --with all|180" ;;
        chronicle) echo "disk|mmap and Chronicle Queue alternately|5" ;;
        *) return 1 ;;
    esac
}

field() {
    local spec=$1 index=$2
    echo "$spec" | cut -d'|' -f"$index"
}

location_of() {
    if baseline "$1" > /dev/null; then field "$(baseline "$1")" 1; else field "$(other "$1")" 1; fi
}

description_of() {
    if baseline "$1" > /dev/null; then field "$(baseline "$1")" 4; else field "$(other "$1")" 2; fi
}

minutes_of() {
    local minutes
    if baseline "$1" > /dev/null; then minutes=8; else minutes="$(field "$(other "$1")" 3)"; fi
    if [[ -n "$QUICK" ]]; then minutes=$(((minutes + 1) / 2)); fi
    echo "$minutes"
}

#--- the locations ---

dir_of() {
    case "$1" in
        disk) echo "$DISK_DIR" ;;
        shm) echo "$SHM_DIR" ;;
        always) echo "$THP_ALWAYS_DIR" ;;
        hugetlbfs) echo "$HUGETLBFS_DIR" ;;
        repo) echo "$ROOT" ;;
        *) echo "" ;;
    esac
}

fs_type() {
    stat -f -c %T "$1"
}

free_kb() {
    df -Pk "$1" | awk 'NR == 2 { print $4 }'
}

meminfo_kb() {
    awk -v key="$1:" '$1 == key { print $2 }' /proc/meminfo
}

# the huge option in effect for a tmpfs: the mount's, unless shmem_enabled denies or forces huge pages
effective_huge() {
    local shmem
    shmem="$(sed -n 's/.*\[\(.*\)\].*/\1/p' /sys/kernel/mm/transparent_hugepage/shmem_enabled 2>/dev/null || true)"
    case "$shmem" in
        deny) echo never; return ;;
        force) echo always; return ;;
    esac
    findmnt -n -o FS-OPTIONS -T "$1" | tr ',' '\n' | sed -n 's/^huge=//p' | grep . || echo never
}

memory_fs() {
    [[ "$1" == tmpfs || "$1" == ramfs || "$1" == hugetlbfs ]]
}

# prints why a location cannot be used, nothing if it can
unusable() {
    local location=$1 dir type
    dir="$(dir_of "$location")"
    case "$location" in
        none) return ;;
        disk | repo)
            [[ "$location" == repo ]] || mkdir -p "$dir" 2>/dev/null || { echo "cannot create $dir"; return; }
            type="$(fs_type "$dir")"
            if memory_fs "$type"; then echo "$dir is on $type, not on a disk: set DISK_DIR"; return; fi
            if [[ "$location" == disk && "$(free_kb "$dir")" -lt $((5 * GB_KB)) ]]; then
                echo "less than 5 GB free in $dir"
            fi
            return ;;
        hugetlbfs)
            [[ -d "$dir" && "$(fs_type "$dir")" == hugetlbfs ]] || {
                echo "no hugetlbfs at $dir: $SETUP_HINT, or set HUGETLBFS_DIR"; return; }
            [[ "$(stat -f -c %S "$dir")" == 2097152 ]] || { echo "the huge pages of $dir are not 2 MB"; return; }
            [[ -w "$dir" ]] || { echo "$dir is not writable"; return; }
            local free=$(($(meminfo_kb HugePages_Free) * $(meminfo_kb Hugepagesize)))
            if [[ "$free" -lt $((3200 * 1024)) ]]; then
                echo "only $((free / 1024)) MB of free huge pages, about 3200 MB needed: $SETUP_HINT"
            fi
            return ;;
    esac
    local wanted=""
    case "$location" in
        always) wanted=always ;;
    esac
    local hint="set SHM_DIR"
    if [[ -n "$wanted" ]]; then hint="$SETUP_HINT, or set THP_${location^^}_DIR"; fi
    [[ -d "$dir" && "$(fs_type "$dir")" == tmpfs ]] || { echo "no tmpfs at $dir: $hint"; return; }
    [[ -w "$dir" ]] || { echo "$dir is not writable"; return; }
    if [[ -n "$wanted" ]]; then
        [[ -e /sys/kernel/mm/transparent_hugepage ]] || { echo "the kernel has no transparent huge pages"; return; }
        local huge
        huge="$(effective_huge "$dir")"
        [[ "$huge" == "$wanted" ]] || { echo "$dir is effectively huge=$huge, not huge=$wanted: $hint"; return; }
    fi
    if [[ "$(free_kb "$dir")" -lt $((5 * GB_KB)) ]]; then
        echo "less than 5 GB free in $dir: $hint"
    elif [[ "$(meminfo_kb MemAvailable)" -lt $((5 * GB_KB)) ]]; then
        echo "less than 5 GB of memory available for a run in $dir"
    fi
}

#--- running ---

java_cmd() {
    echo "${JAVA_HOME:+$JAVA_HOME/bin/}java"
}

pin_opts() {
    if [[ -n "$PIN" ]]; then echo "--pin $PIN"; fi
}

jmh_forks() {
    if [[ -n "$QUICK" ]]; then echo "-f 1"; fi
}

# runs one item into its directory, its output into console.log
run_item() {
    local item=$1 dir=$2 location
    location="$(location_of "$item")"
    local target
    target="$(dir_of "$location")"
    if baseline "$item" > /dev/null; then
        local spec java_opts perf_opts
        spec="$(baseline "$item")"
        java_opts="$(field "$spec" 2)"
        perf_opts="$(field "$spec" 3)"
        local selected
        selected="$(field "$spec" 5)"
        local pidstat=""
        if command -v pidstat > /dev/null; then
            pidstat -t -u -C java 10 > "$dir/pidstat.txt" 2>&1 &
            pidstat=$!
        fi
        local status=0 sampler
        fault_sampler "$dir/faults" &
        sampler=$!
        vmstat_counters > "$dir/vmstat-before.txt"
        RUNS="$RUNS" QUEUE_DIR="$target" JAVA_OPTS="$java_opts" PERF_OPTS="$(pin_opts) $perf_opts" \
            SELECTED="$selected" "$PERF/perf-baseline.sh" run "$dir/results" > "$dir/console.log" 2>&1 || status=$?
        vmstat_counters > "$dir/vmstat-after.txt"
        vmstat_delta "$dir/vmstat-before.txt" "$dir/vmstat-after.txt" > "$dir/vmstat.txt"
        kill "$sampler" 2>/dev/null || true
        wait "$sampler" 2>/dev/null || true
        thread_fault_totals "$dir/faults" > "$dir/faults.txt"
        if [[ -n "$pidstat" ]]; then kill "$pidstat" 2>/dev/null || true; fi
        return "$status"
    fi
    case "$item" in
        check)
            "$(java_cmd)" --enable-native-access=ALL-UNNAMED etc/linux-checks/HugePageCheck.java run \
                > "$dir/report.md" 2> "$dir/console.log" ;;
        sync-matrix)
            PERF_OPTS="$(pin_opts)" "$PERF/build/install/mmap-perf/bin/mmap-perf-sync" run --dir "$target" \
                --out "$dir/logs" > "$dir/table.md" 2> "$dir/console.log" ;;
        sync-latency-perf)
            ./gradlew :mmap-queue:perfTest --rerun --tests "org.tools4j.mmap.queue.perf.SyncLatencyPerf" \
                > "$dir/console.log" 2>&1 ;;
        synced-page-touch)
            ./gradlew :mmap-mapping:perfTest --rerun --tests "org.tools4j.mmap.mapping.perf.SyncedPageTouchPerf" \
                -Pperf.touchPages=0,1,2,4,8 > "$dir/console.log" 2>&1 ;;
        zerofill-disk | zerofill-shm)
            jmh "$dir" "FileExtensionBenchmark -jvmArgsPrepend -Djava.io.tmpdir=$target" ;;
        long-checksum) jmh "$dir" LongChecksumBenchmark ;;
        range-checksum) jmh "$dir" RangeChecksumBenchmark ;;
        jmh-matrix)
            FORKS="${QUICK:+1}" "$PERF/jmh-matrix.sh" run --with all -o "$dir/results" > "$dir/console.log" 2>&1 ;;
        chronicle) chronicle "$dir" "$target" ;;
    esac
}

# the /proc/vmstat counters telling whether huge pages were faulted in, fell back to small pages or stalled
VMSTAT_COUNTERS="thp_fault_alloc thp_fault_fallback thp_file_alloc thp_file_fallback thp_file_mapped \
thp_split_page compact_stall pgfault pgmajfault"

vmstat_counters() {
    local counter
    for counter in $VMSTAT_COUNTERS; do
        awk -v c="$counter" '$1 == c { v = $2 } END { print c, (v == "" ? "-" : v) }' /proc/vmstat
    done
    shmem_folio_counters
}

# the shmem folios allocated and fallen back per size, as tmpfs may allocate folios smaller than huge pages
shmem_folio_counters() {
    local size_dir
    for size_dir in $(ls -d /sys/kernel/mm/transparent_hugepage/hugepages-*kB 2>/dev/null | sort -t- -k2 -n); do
        local size=${size_dir##*hugepages-} counter
        for counter in shmem_alloc shmem_fallback; do
            if [[ -r "$size_dir/stats/$counter" ]]; then
                echo "${counter}_$size $(cat "$size_dir/stats/$counter")"
            fi
        done
    done
}

# the counters of a run, as the differences between two snapshots, system-wide
vmstat_delta() {
    awk 'NR == FNR { before[$1] = $2; next }
         { print $1, (before[$1] == "-" || $2 == "-") ? "-" : $2 - before[$1] }' "$1" "$2"
}

# samples the page faults of each thread of the perf JVMs every second into <dir>/<pid>, keeping the highest
# counts per thread, as the counts vanish with the thread
fault_sampler() {
    local dir=$1 pid
    mkdir -p "$dir"
    while true; do
        for pid in $(pgrep -f mmap-perf.jar || true); do
            local file="$dir/$pid"
            { cat "$file" 2>/dev/null || true; thread_faults "$pid"; } |
                awk '$2 >= minflt[$1] { minflt[$1] = $2; majflt[$1] = $3; name[$1] = $4 }
                     END { for (tid in minflt) print tid, minflt[tid], majflt[tid], name[tid] }' \
                > "$file.tmp" && mv "$file.tmp" "$file" || true
        done
        sleep 1
    done
}

# the threads of a process: tid, minor and major page faults, name (spaces as _)
thread_faults() {
    cat /proc/"$1"/task/*/stat 2>/dev/null |
        awk '{ from = index($0, "("); to = length($0); while (substr($0, to, 1) != ")") to--
               name = substr($0, from + 1, to - from - 1); gsub(/ /, "_", name)
               split(substr($0, to + 2), field, " "); print $1, field[8], field[10], name }' || true
}

# the page faults per thread name over all processes sampled, most minor faults first: minflt majflt name
thread_fault_totals() {
    local file
    for file in "$1"/*; do
        if [[ -f "$file" && "$file" != *.tmp ]]; then cat "$file"; fi
    done | awk '{ minflt[$4] += $2; majflt[$4] += $3 }
        END { for (name in minflt) print minflt[name], majflt[name], name }' | sort -k1,1nr || true
}

jmh() {
    local dir=$1
    shift
    ./gradlew -q :mmap-perf:jmh -Pjmh="$* $(jmh_forks)" > "$dir/console.log" 2>&1
}

# mmap and Chronicle alternately, named like perf-baseline.sh's results so that its table summarises them
chronicle() {
    local dir=$1 target=$2 run queue position
    mkdir -p "$dir/results"
    for ((run = 1; run <= RUNS; run++)); do
        position=0
        for queue in mmap chronicle; do
            position=$((position + 1))
            if [[ "$run" -gt 1 || "$position" -gt 1 ]]; then sleep 10; fi
            # shellcheck disable=SC2046 #the options are split into words on purpose
            "$(java_cmd)" -jar "$PERF/build/install/mmap-perf/lib/mmap-perf.jar" --queue "$queue" --dir "$target" \
                $(pin_opts) > "$dir/results/$position-$queue-run$run.txt" 2>&1 || return 1
        done
    done
    "$PERF/perf-baseline.sh" table "$dir/results" > "$dir/table.txt"
}

# prints the facts of the machine the results depend on
system_info() {
    echo "date:      $(date '+%Y-%m-%d %H:%M')"
    echo "commit:    $(git rev-parse --short HEAD) ($(git rev-parse --abbrev-ref HEAD))"
    echo "kernel:    $(uname -r) $(uname -m)"
    echo "cpu:       $(lscpu 2>/dev/null | sed -n 's/^Model name: *//p' | head -1), $(nproc) CPUs"
    echo "memory:    $(($(meminfo_kb MemTotal) / 1024)) MB, $(meminfo_kb HugePages_Total) huge pages of" \
         "$(meminfo_kb Hugepagesize) kB"
    echo "thp:       enabled $(cat /sys/kernel/mm/transparent_hugepage/enabled 2>/dev/null || echo n/a)," \
         "shmem_enabled $(cat /sys/kernel/mm/transparent_hugepage/shmem_enabled 2>/dev/null || echo n/a)"
    echo "java:      $("$(java_cmd)" -version 2>&1 | tail -1)"
    echo "smt:       $(cat /sys/devices/system/cpu/smt/control 2>/dev/null || echo n/a), cpu0 siblings" \
         "$(cat /sys/devices/system/cpu/cpu0/topology/thread_siblings_list 2>/dev/null || echo n/a)"
    echo "runs:      $RUNS per scenario, PIN: ${PIN:-none}"
    local location
    for location in disk shm always hugetlbfs; do
        local dir
        dir="$(dir_of "$location")"
        if [[ -d "$dir" ]]; then
            printf '%-10s %s: %s, %s\n' "$location:" "$dir" "$(fs_type "$dir")" \
                "$(findmnt -n -o FS-OPTIONS -T "$dir" 2>/dev/null || true)"
        fi
    done
}

check_prerequisites() {
    [[ "$(uname -s)" == Linux ]] || { echo "Linux only" >&2; exit 1; }
    command -v python3 > /dev/null || { echo "python3 is needed for the summaries" >&2; exit 1; }
    local java version
    java="$(java_cmd)"
    command -v "$java" > /dev/null || { echo "No java: set JAVA_HOME" >&2; exit 1; }
    version="$("$java" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')"
    [[ "${version%%.*}" -ge 25 ]] || { echo "Java 25 or later needed, $java is $version: set JAVA_HOME" >&2; exit 1; }
    if [[ "$(cat /sys/devices/system/cpu/smt/active 2>/dev/null || echo 0)" == 1 ]]; then
        echo "Warning: simultaneous multithreading is on, pinned threads may share a core:" \
             "$SETUP_HINT, or turn it off yourself"
    fi
    if [[ -z "$PIN_SET" && -s /sys/devices/cpu_atom/cpus ]]; then
        pin_performance_cores
    elif [[ -n "$PIN" && "$(nproc)" -lt 6 ]]; then
        echo "Warning: only $(nproc) CPUs, running without pinning"
        PIN=""
    fi
}

# the CPUs of the cpulists, comma separated: those in all of them
PYTHON_CPUS='
import sys
def cpus(path):
    result = set()
    for part in open(path).read().strip().split(","):
        first, _, last = part.partition("-")
        result.update(range(int(first), int(last or first) + 1))
    return result
print(",".join(map(str, sorted(set.intersection(*map(cpus, sys.argv[1:]))))))
'

# on a hybrid CPU, pins to the online performance cores but the first two, as efficiency cores are slower
pin_performance_cores() {
    local cores count
    cores="$(python3 -c "$PYTHON_CPUS" /sys/devices/cpu_core/cpus /sys/devices/system/cpu/online)"
    count="$(echo "$cores" | tr ',' '\n' | grep -c .)"
    if [[ "$count" -lt 6 ]]; then
        echo "Warning: hybrid CPU with only $count performance cores online, running without pinning"
        PIN=""
        return
    fi
    PIN="${cores#*,}"
    PIN="${PIN#*,}"
    echo "Hybrid CPU: pinning to performance cores only, PIN=$PIN (the first two left to the OS)"
}

# prints the status of an item: done, failed, run, or skip with the reason
status_of() {
    local item=$1 dir=$2 reason
    if [[ -e "$dir/.done" ]]; then echo done; return; fi
    reason="$(unusable "$(location_of "$item")")"
    if [[ -n "$reason" ]]; then echo "skip: $reason"; else echo run; fi
}

run() {
    local out="" topics=() dry_run=""
    QUICK=""
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --quick) QUICK=1; shift ;;
            --dry-run) dry_run=1; shift ;;
            --out) out="$2"; shift 2 ;;
            -*) echo "Unknown option: $1" >&2; usage >&2; exit 1 ;;
            *) topics+=("$1"); shift ;;
        esac
    done
    [[ ${#topics[@]} -gt 0 ]] || topics=("${DEFAULT_TOPICS[@]}")
    RUNS=${RUNS:-$([[ -n "$QUICK" ]] && echo 2 || echo 5)}
    check_prerequisites
    local items
    items="$(runs_of "${topics[@]}")"
    out="${out:-$PERF/results/linux-perf/$(date +%Y%m%d-%H%M%S)}"
    mkdir -p "$out"
    out="$(cd "$out" && pwd)"
    cd "$ROOT"
    export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.daemon=false" #no daemon left running between the runs
    trap 'kill $(jobs -p) 2>/dev/null || true' EXIT

    local item total=0 status
    echo "Output: $out"
    echo
    for item in $items; do
        status="$(status_of "$item" "$out/$item")"
        printf '  %-24s %-4s  %s\n' "$item" "${status%%:*}" "$(description_of "$item")"
        case "$status" in
            run) total=$((total + $(minutes_of "$item"))) ;;
            skip:*) printf '  %-24s        %s\n' "" "${status#skip: }" ;;
        esac
    done
    echo
    if [[ -n "$dry_run" ]]; then
        echo "About $((total / 60)) h $((total % 60)) min"
        rmdir "$out" 2>/dev/null || true
        return
    fi
    echo "About $((total / 60)) h $((total % 60)) min; starting in 10 s, Ctrl-C to stop"
    sleep 10
    system_info > "$out/system.txt"

    echo "$(date +%T) building mmap-perf"
    ./gradlew -q :mmap-perf:installDist > "$out/build.log" 2>&1 ||
        { echo "Build failed, see $out/build.log" >&2; exit 1; }
    for item in $items; do
        [[ "$(status_of "$item" "$out/$item")" == run ]] || continue
        local minutes
        minutes="$(minutes_of "$item")"
        echo "$(date +%T) $item: about $minutes min, then about $((total - minutes)) min left"
        total=$((total - minutes))
        rm -rf "${out:?}/$item"
        mkdir -p "$out/$item"
        if run_item "$item" "$out/$item"; then
            touch "$out/$item/.done"
        else
            touch "$out/$item/.failed"
            echo "$(date +%T) $item failed, see $out/$item"
        fi
    done
    echo "$(date +%T) done"
    summary "$out" "$items"
    archive "$out"
}

# packs the output directory into one file to send, next to it
archive() {
    local out=$1
    tar -czf "$out.tar.gz" -C "$(dirname "$out")" "$(basename "$out")"
    echo
    echo "Summary: $out/summary.md"
    echo "Archive: $out.tar.gz"
}

#--- summary ---

# the comparisons of perf-baseline.sh runs: before|after|title
COMPARISONS=(
    "mx-whole|mx-low-32k|Touch-ahead: whole regions (before) and adaptive lower, 32 KB per round (after), on disk"
    "mx-whole|mx-ema-256k|Touch-ahead: whole regions (before) and average rate, 1 ms ahead up to 256 KB (after), $(
        )on disk"
    "mx-whole|mx-ema-512k|Touch-ahead: whole regions (before) and average rate, 1 ms ahead up to 512 KB (after), $(
        )on disk"
    "mx-low-32k|mx-ema-256k|Touch-ahead: adaptive lower (before) and average rate, 1 ms ahead up to 256 KB $(
        )(after), on disk"
    "mx-ema-512k|mx-ema-256k|Touch-ahead, average rate 1 ms ahead: up to 512 KB (before) and 256 KB (after), on disk"
    "mx-whole-shm|mx-ema-1000-shm|Touch-ahead: whole regions (before) and average rate, 1 ms ahead (after), $(
        )on /dev/shm"
    "shm|thp-always|Small and huge pages: /dev/shm (before) and tmpfs huge=always (after)"
    "shm|hugetlbfs|Small and huge pages: /dev/shm (before) and hugetlbfs (after)"
    "disk|disk-touch|Pre-touch: madvise (before) and touching (after), on disk"
    "wn-whole|wn-low-32k|Touch-ahead: whole regions (before) and adaptive lower, 32 KB per round (after), on disk"
    "wn-whole|wn-ema-500|Touch-ahead: whole regions (before) and average rate, 500 us ahead (after), on disk"
    "wn-whole|wn-ema-1000|Touch-ahead: whole regions (before) and average rate, 1 ms ahead (after), on disk"
    "wn-whole|wn-ema-2000|Touch-ahead: whole regions (before) and average rate, 2 ms ahead (after), on disk"
    "wn-low-32k|wn-ema-1000|Touch-ahead: adaptive lower (before) and average rate, 1 ms ahead (after), on disk"
    "wn-ema-1000|wn-ema-500|Touch-ahead, average rate: 1 ms (before) and 500 us ahead (after), on disk"
    "wn-ema-1000|wn-ema-2000|Touch-ahead, average rate: 1 ms (before) and 2 ms ahead (after), on disk"
    "wn-whole-shm|wn-ema-1000-shm|Touch-ahead: whole regions (before) and average rate, 1 ms ahead (after), $(
        )on /dev/shm"
    "wn-low-32k-shm|wn-ema-1000-shm|Touch-ahead: adaptive lower (before) and average rate, 1 ms ahead $(
        )(after), on /dev/shm"
    "rt-whole|rt-none|Touching: whole regions (before) and nothing (after), on disk"
    "rt-whole|rt-low-32k|Touch-ahead: whole regions (before) and adaptive lower, 32 KB per round (after), on disk"
    "rt-whole|rt-peak-250|Touch-ahead: whole regions (before) and peak rate, 250 us ahead (after), on disk"
    "rt-whole|rt-peak-1000|Touch-ahead: whole regions (before) and peak rate, 1 ms ahead (after), on disk"
    "rt-whole|rt-ema-250|Touch-ahead: whole regions (before) and average rate, 250 us ahead (after), on disk"
    "rt-whole|rt-ema-1000|Touch-ahead: whole regions (before) and average rate, 1 ms ahead (after), on disk"
    "rt-low-32k|rt-peak-1000|Touch-ahead: adaptive lower (before) and peak rate, 1 ms ahead (after), on disk"
    "rt-low-32k|rt-ema-1000|Touch-ahead: adaptive lower (before) and average rate, 1 ms ahead (after), on disk"
    "rt-peak-250|rt-ema-250|Touch-ahead 250 us ahead: peak rate (before) and average rate (after), on disk"
    "rt-peak-1000|rt-ema-1000|Touch-ahead 1 ms ahead: peak rate (before) and average rate (after), on disk"
    "rt-whole-shm|rt-peak-1000-shm|Touch-ahead: whole regions (before) and peak rate, 1 ms ahead (after), $(
        )on /dev/shm"
    "rt-whole-shm|rt-ema-1000-shm|Touch-ahead: whole regions (before) and average rate, 1 ms ahead (after), $(
        )on /dev/shm"
    "cap-whole|cap-none|Touching: whole regions (before) and nothing (after), on disk"
    "cap-whole|cap-fixed-64k|Touch-ahead: whole regions (before) and 64 KB ahead (after), on disk"
    "cap-whole|cap-low|Touch-ahead: whole regions (before) and adaptive lower, unlimited (after), on disk"
    "cap-whole|cap-low-64k|Touch-ahead: whole regions (before) and adaptive lower, 64 KB per round (after), on disk"
    "cap-low|cap-low-32k|Touch-ahead adaptive lower: unlimited (before) and 32 KB per round (after), on disk"
    "cap-low|cap-low-64k|Touch-ahead adaptive lower: unlimited (before) and 64 KB per round (after), on disk"
    "cap-low|cap-low-128k|Touch-ahead adaptive lower: unlimited (before) and 128 KB per round (after), on disk"
    "cap-fixed-64k|cap-low-64k|Touch-ahead: 64 KB (before) and adaptive lower, 64 KB per round (after), on disk"
    "cap-low-64k|cap-auto-64k|Touch-ahead, 64 KB per round: adaptive lower (before) and proposed (after), on disk"
    "cap-whole-shm|cap-low-64k-shm|Touch-ahead: whole regions (before) and adaptive lower, 64 KB per round $(
        )(after), on /dev/shm"
    "ad-whole|ad-none|Touching: whole regions (before) and nothing (after), on disk"
    "ad-whole|ad-fixed|Touch-ahead: whole regions (before) and 256 KB ahead (after), on disk"
    "ad-whole|ad-auto|Touch-ahead: whole regions (before) and adaptive (after), on disk"
    "ad-fixed|ad-auto|Touch-ahead: 256 KB (before) and adaptive (after), on disk"
    "ad-auto|ad-low|Touch-ahead adaptive: proposed (before) and lower (after), on disk"
    "ad-auto|ad-high|Touch-ahead adaptive: proposed (before) and higher (after), on disk"
    "ad-whole-shm|ad-auto-shm|Touch-ahead: whole regions (before) and adaptive (after), on /dev/shm"
    "disk|disk-ahead-64k|Touch-ahead: whole regions (before) and 64 KB ahead (after), on disk"
    "disk|disk-ahead-256k|Touch-ahead: whole regions (before) and 256 KB ahead (after), on disk"
    "disk|disk-ahead-1m|Touch-ahead: whole regions (before) and 1 MB ahead (after), on disk"
    "disk-touch|disk-ahead-256k|Touch-ahead: whole regions by touching (before) and 256 KB ahead (after), on disk"
    "shm|shm-touch|Pre-touch: madvise (before) and touching (after), on /dev/shm"
    "shm|shm-ahead-256k|Touch-ahead: whole regions (before) and 256 KB ahead (after), on /dev/shm"
    "sync-1ms|sync-1ms-touch|Pre-touch syncing every 1 ms: madvise (before) and touching (after), on disk"
    "sync-1ms|sync-1ms-ahead-256k|Touch-ahead syncing every 1 ms: whole regions (before) and 256 KB ahead (after)"
    "disk|sync-1ms|Sync cost: no sync rounds (before) and every 1 ms (after), on disk"
    "disk|sync-10ms|Sync cost: no sync rounds (before) and every 10 ms (after), on disk"
    "checksums-off|checksums-on|Checksums: off (before) and on (after), on disk without sync"
)

# one row per queue run with counters, one column per counter
vmstat_table() {
    local out=$1 items=$2 item counter header=0
    for item in $items; do
        [[ -e "$out/$item/vmstat.txt" ]] || continue
        if [[ "$header" == 0 ]]; then
            printf '\n## Huge pages and page faults\n\n'
            printf 'Differences of /proc/vmstat over each run (all scenarios and runs, system-wide).\n\n```\n'
            printf '%-24s' run
            for counter in $VMSTAT_COUNTERS; do printf ' %14s' "${counter#thp_}"; done
            echo
            header=1
        fi
        printf '%-24s' "$item"
        for counter in $VMSTAT_COUNTERS; do
            printf ' %14s' "$(awk -v c="$counter" '$1 == c { print $2 }' "$out/$item/vmstat.txt")"
        done
        echo
    done
    if [[ "$header" == 1 ]]; then
        echo '```'
        printf '\nShmem folios allocated and fallen back per size, nonzero only.\n\n```\n'
        for item in $items; do
            [[ -e "$out/$item/vmstat.txt" ]] || continue
            printf '%-24s %s\n' "$item" "$(awk '/^shmem_/ && $2 != "-" && $2 != 0 {
                sub(/^shmem_/, "", $1); printf "%s%s=%s", sep, $1, $2; sep = " " }' "$out/$item/vmstat.txt")"
        done
        echo '```'
    fi
}

# the threads with the most page faults per queue run
fault_table() {
    local out=$1 items=$2 item header=0
    for item in $items; do
        [[ -s "$out/$item/faults.txt" ]] || continue
        if [[ "$header" == 0 ]]; then
            printf '\n## Page faults per thread\n\n'
            printf 'Minor and major page faults of the perf JVM threads over each run (all scenarios and runs,'
            printf ' sampled every second), the 8 threads with the most minor faults.\n\n```\n'
            printf '%-24s %-16s %10s %8s\n' run thread minflt majflt
            header=1
        fi
        head -8 "$out/$item/faults.txt" | awk -v run="$item" \
            '{ printf "%-24s %-16s %10s %8s\n", (NR == 1 ? run : ""), $3, $1, $2 }'
    done
    if [[ "$header" == 1 ]]; then echo '```'; fi
}

# the touch-ahead distances of the run-ahead mappers closed, per run, scenario and mapping: max of maxUsed, mean avgUsed
distance_table() {
    local out=$1 items=$2 item header=0
    for item in $items; do
        compgen -G "$out/$item/results/*-run*.txt" > /dev/null || continue
        grep -h -l "touchAhead=(" "$out/$item"/results/*-run*.txt > /dev/null 2>&1 || continue
        if [[ "$header" == 0 ]]; then
            printf '\n## Touch-ahead distances\n\n'
            printf 'Distances in KB the run-ahead mappers touched ahead at, over all runs: the largest used, and'
            printf ' the mean of their averages.\n\n```\n'
            printf '%-14s %-14s %-24s %8s %8s\n' run scenario mapping max avg
            header=1
        fi
        local file
        for file in "$out/$item"/results/*-run*.txt; do
            local scenario
            scenario="$(basename "$file" .txt)"
            scenario="${scenario#*-}"
            scenario="${scenario%-run*}"
            grep -o 'Closed AsyncRunAheadRegionMapper.*' "$file" | grep 'touchAhead=(' | awk -v s="$scenario" '{
                kind = $0 ~ /_head[_.]/ ? "header" : "payload"
                mode = $0 ~ /accessMode=READ_ONLY/ ? "read" : "write"
                match($0, /maxUsed=[0-9]+/); max = substr($0, RSTART + 8, RLENGTH - 8)
                match($0, /avgUsed=[0-9]+/); avg = substr($0, RSTART + 8, RLENGTH - 8)
                print s, kind "-" mode, max, avg
            }'
        done | awk -v run="$item" '{
            key = $1 " " $2
            if (!(key in n)) order[++keys] = key
            n[key]++; sum[key] += $4; if ($3 > max[key]) max[key] = $3
        } END {
            for (i = 1; i <= keys; i++) {
                split(order[i], k, " ")
                printf "%-14s %-14s %-24s %8d %8d\n", (i == 1 ? run : ""), k[1], k[2], max[order[i]] / 1024,
                    sum[order[i]] / n[order[i]] / 1024
            }
        }'
    done
    if [[ "$header" == 1 ]]; then echo '```'; fi
}

summary() {
    local out=$1 items=${2:-}
    if [[ -z "$items" ]]; then
        items="$(cd "$out" && for dir in */; do echo "${dir%/}"; done)"
    fi
    {
        echo "# Linux perf runs"
        echo
        echo '```'
        cat "$out/system.txt" 2>/dev/null || true
        echo '```'
        echo
        echo "## Runs"
        echo
        local item
        for item in $items; do
            local state=skipped
            [[ -e "$out/$item/.done" ]] && state=done
            [[ -e "$out/$item/.failed" ]] && state="failed, see $item/console.log"
            echo "- $item ($(description_of "$item" 2>/dev/null || true)): $state"
        done
        local comparison
        for comparison in "${COMPARISONS[@]}"; do
            local before after
            before="$(field "$comparison" 1)"
            after="$(field "$comparison" 2)"
            [[ -e "$out/$before/.done" && -e "$out/$after/.done" ]] || continue
            echo
            echo "## $(field "$comparison" 3)"
            echo
            echo '```'
            "$PERF/perf-baseline.sh" compare "$out/$before/results" "$out/$after/results" || true
            echo '```'
        done
        for item in $items; do
            [[ -e "$out/$item/.done" ]] || continue
            case "$item" in
                check) printf '\n## HugePageCheck\n\nSee check/report.md.\n' ;;
                sync-matrix) printf '\n## Durable message latency\n\n'; cat "$out/$item/table.md" ;;
                sync-latency-perf)
                    printf '\n## SyncLatencyPerf\n\n```\n'
                    sed -n '/Sync latency of/,/^ *$/p' "$out/$item/console.log"
                    echo '```' ;;
                synced-page-touch)
                    printf '\n## SyncedPageTouchPerf\n\n```\n'
                    sed -n '/Synced page touch on/,/^ *$/p' "$out/$item/console.log"
                    echo '```' ;;
                zerofill-* | long-checksum | range-checksum)
                    printf '\n## %s\n\n```\n' "$(description_of "$item")"
                    sed -n '/^Benchmark /,$p' "$out/$item/console.log"
                    echo '```' ;;
                jmh-matrix) printf '\n## JMH matrix\n\nSee jmh-matrix/console.log and jmh-matrix/results.\n' ;;
                chronicle) printf '\n## mmap and Chronicle Queue\n\n```\n'; cat "$out/$item/table.txt"; echo '```' ;;
            esac
        done
        vmstat_table "$out" "$items"
        fault_table "$out" "$items"
        distance_table "$out" "$items"
        if [[ -e "$out/disk/pidstat.txt" ]]; then
            printf '\n## CPU per thread\n\nSee <run>/pidstat.txt (pidstat -t, every 10 s).\n'
        fi
    } > "$out/summary.md"
}

case "${1:-}" in
    run) shift; run "$@" ;;
    summary)
        [[ -n "${2:-}" && -d "$2" ]] || { usage >&2; exit 1; }
        QUICK=""
        summary "$(cd "$2" && pwd)"
        cat "$2/summary.md"
        archive "$(cd "$2" && pwd)"
        ;;
    -h | --help) usage ;;
    *) usage >&2; exit 1 ;;
esac
