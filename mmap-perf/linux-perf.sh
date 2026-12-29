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
ALL_TOPICS=("${DEFAULT_TOPICS[@]}" touch-ahead touch-shm touch-distance touch-thread sync-rounds sync-rounds-2 stalls
    jmh-matrix chronicle)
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
  $0 run [--quick] [--dry-run] [--out <dir>] [<topic or run>...]
      runs the topics, or single runs of them such as ta-adaptive, by default:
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
  touch-ahead    perf-baseline.sh runs of latency, throughput, length-1000 and length-10000 at 30k msg/s on disk
                 touching ahead adaptively (the default there) and whole regions, each through madvise and by
                 touching (as without madvise), and nothing, both modes syncing every 1 ms, and of length-10000 at
                 100k msg/s instead on /dev/shm touching whole regions (the default there) through madvise and by
                 touching, and adaptively, with the distances chosen (10 runs of 8 min)
  touch-shm      the runs on /dev/shm of touch-ahead touching whole regions and adaptively, the latter also by
                 touching instead of madvise (3 runs of 8 min)
  touch-distance the runs on disk of touch-ahead touching ahead adaptively, with a max distance of 256 KB and 512 KB
                 instead of 1 MB, a lead time of 2 ms instead of 1 ms, and syncing every 1 ms with 256 KB, compared
                 with the default (6 runs of 8 min)
  touch-thread   the runs on disk of touch-ahead touching ahead adaptively, without and with syncing every 1 ms,
                 with the mapping runtime busy spinning instead of backing off, and pinned with the sender and
                 receiver to CPUs 1-3, compared with the default (6 runs of 8 min)
  sync-rounds    the runs on disk of touch-ahead touching ahead adaptively, without and with syncing every 1 ms,
                 the windows still being written synced in every round, every 2nd and every 8th instead of every
                 4th, and windows of 128 KB and 512 KB instead of 2 MB (7 runs of 8 min)
  sync-rounds-2  the runs on disk of touch-ahead syncing every 1 ms, the windows still being written synced in
                 every 4th, 8th and 16th round with windows of 2 MB, and in every 8th, 16th, 32nd and 64th round
                 with windows of 512 KB (7 runs of 8 min)
  stalls         the runs on disk of touch-ahead touching ahead adaptively, without and with syncing every 1 ms,
                 traced: the times the sender and receiver threads were off the CPU for 1 ms or more, with the
                 kernel stack where they blocked, the dirty throttling pauses and the JVM safepoints; syncing
                 also with files zero-filled by writing instead of fallocate, and with the disk remounted with
                 lazytime (4 runs of 8 min; kernel tracing and remounting need sudo without a password, else only
                 the safepoints are traced and the lazytime run fails)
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
            touch-ahead) echo ta-adaptive ta-region ta-region-touch ta-adaptive-touch ta-off \
                ta-adaptive-sync ta-region-sync ta-region-shm ta-region-touch-shm ta-adaptive-shm ;;
            touch-shm) echo ta-region-shm ta-adaptive-shm ta-adaptive-touch-shm ;;
            touch-distance) echo ta-adaptive ta-max-256k ta-max-512k ta-lead-2ms ta-adaptive-sync \
                ta-sync-max-256k ;;
            touch-thread) echo ta-adaptive ta-adaptive-spin ta-adaptive-pin ta-adaptive-sync ta-sync-spin \
                ta-sync-pin ;;
            sync-rounds) echo ta-adaptive ta-adaptive-sync ta-sync-rounds-1 ta-sync-rounds-2 ta-sync-rounds-8 \
                ta-sync-window-128k ta-sync-window-512k ;;
            sync-rounds-2) echo ta-adaptive-sync ta-sync-rounds-8 ta-sync-rounds-16 ta-sync-512k-rounds-8 \
                ta-sync-512k-rounds-16 ta-sync-512k-rounds-32 ta-sync-512k-rounds-64 ;;
            stalls) echo ta-adaptive-trace ta-sync-trace ta-sync-write-trace ta-sync-lazytime-trace ;;
            jmh-matrix) echo jmh-matrix ;;
            chronicle) echo chronicle ;;
            *) if baseline "$topic" > /dev/null || other "$topic" > /dev/null; then
                   echo "$topic"
               else
                   echo "Unknown topic or run: $topic, topics: ${ALL_TOPICS[*]}" >&2; return 1
               fi ;;
        esac
    done | tr ' ' '\n' | awk '!seen[$0]++'
}

# the perf-baseline.sh runs: location|JAVA_OPTS|mmap-perf options|description|scenarios if not the default ones
baseline() {
    local shm="latency throughput length-1000 length-10000" mode="-Dmmap.mapping.touchAhead"
    local disk="latency throughput length-1000 length-10000-30k" touch="-Dmmap.mapping.preTouch=TOUCH"
    local sync="--sync on --sync-interval 1ms"
    local max="-Dmmap.mapping.touchAheadMax" lead="-Dmmap.mapping.touchAheadLeadMicros"
    local spin="--mapping-idler BUSY_SPIN" pin="--pin 1-3" rounds="-Dmmap.queue.activePagesSyncRounds"
    local window="-Dmmap.queue.activeWindowSize"
    case "$1" in
        ta-adaptive) echo "disk|$TOUCH_LOG||local disk, touching ahead adaptively, the default|$disk" ;;
        ta-region) echo "disk|$mode=REGION $TOUCH_LOG||local disk, touching whole regions|$disk" ;;
        ta-region-touch) echo "disk|$mode=REGION $touch $TOUCH_LOG||local disk, touching whole regions $(
            )by touching, not madvise|$disk" ;;
        ta-adaptive-touch) echo "disk|$touch $TOUCH_LOG||local disk, touching ahead adaptively by touching, $(
            )not madvise|$disk" ;;
        ta-off) echo "disk|$mode=OFF $TOUCH_LOG||local disk, touching nothing|$disk" ;;
        ta-adaptive-sync) echo "disk|$TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing every 1 ms|$(
            )$disk" ;;
        ta-region-sync) echo "disk|$mode=REGION $TOUCH_LOG|$sync|local disk, touching whole regions and again $(
            )after syncs, syncing every 1 ms|$disk" ;;
        ta-max-256k) echo "disk|$max=262144 $TOUCH_LOG||local disk, touching ahead adaptively up to 256 KB|$disk" ;;
        ta-max-512k) echo "disk|$max=524288 $TOUCH_LOG||local disk, touching ahead adaptively up to 512 KB|$disk" ;;
        ta-lead-2ms) echo "disk|$lead=2000 $TOUCH_LOG||local disk, touching ahead adaptively 2 ms ahead|$disk" ;;
        ta-sync-max-256k) echo "disk|$max=262144 $TOUCH_LOG|$sync|local disk, touching ahead adaptively up to $(
            )256 KB, syncing every 1 ms|$disk" ;;
        ta-adaptive-spin) echo "disk|$TOUCH_LOG|$spin|local disk, touching ahead adaptively, the mapping $(
            )runtime busy spinning|$disk" ;;
        ta-adaptive-pin) echo "disk|$TOUCH_LOG|$pin|local disk, touching ahead adaptively, pinned to CPUs 1-3|$disk" ;;
        ta-sync-spin) echo "disk|$TOUCH_LOG|$sync $spin|local disk, touching ahead adaptively, syncing every 1 ms, $(
            )the mapping runtime busy spinning|$disk" ;;
        ta-sync-pin) echo "disk|$TOUCH_LOG|$sync $pin|local disk, touching ahead adaptively, syncing every 1 ms, $(
            )pinned to CPUs 1-3|$disk" ;;
        ta-sync-rounds-1) echo "disk|$rounds=1 $TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing $(
            )every 1 ms, the windows still being written in every round|$disk" ;;
        ta-sync-rounds-2) echo "disk|$rounds=2 $TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing $(
            )every 1 ms, the windows still being written in every 2nd round|$disk" ;;
        ta-sync-rounds-8) echo "disk|$rounds=8 $TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing $(
            )every 1 ms, the windows still being written in every 8th round|$disk" ;;
        ta-sync-rounds-16) echo "disk|$rounds=16 $TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing $(
            )every 1 ms, the windows still being written in every 16th round|$disk" ;;
        ta-sync-512k-rounds-*) echo "disk|$window=524288 $rounds=${1##*-} $TOUCH_LOG|$sync|local disk, touching $(
            )ahead adaptively, syncing every 1 ms, windows of 512 KB still being written once in ${1##*-} $(
            )rounds|$disk" ;;
        ta-sync-window-128k) echo "disk|$window=131072 $TOUCH_LOG|$sync|local disk, touching ahead adaptively, $(
            )syncing every 1 ms, windows of 128 KB still being written deferred|$disk" ;;
        ta-sync-window-512k) echo "disk|$window=524288 $TOUCH_LOG|$sync|local disk, touching ahead adaptively, $(
            )syncing every 1 ms, windows of 512 KB still being written deferred|$disk" ;;
        ta-adaptive-trace) echo "disk|$TOUCH_LOG||local disk, touching ahead adaptively, traced|$disk" ;;
        ta-sync-trace) echo "disk|$TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing every 1 ms, $(
            )traced|$disk" ;;
        ta-sync-write-trace) echo "disk|-Dmmap.mapping.zeroFill=WRITE $TOUCH_LOG|$sync|local disk, touching ahead $(
            )adaptively, syncing every 1 ms, files zero-filled by writing, traced|$disk" ;;
        ta-sync-lazytime-trace) echo "disk|$TOUCH_LOG|$sync|local disk remounted with lazytime, touching ahead $(
            )adaptively, syncing every 1 ms, traced|$disk" ;;
        ta-region-shm) echo "shm|$TOUCH_LOG||/dev/shm, touching whole regions, the default|$shm" ;;
        ta-region-touch-shm) echo "shm|$touch $TOUCH_LOG||/dev/shm, touching whole regions by touching, $(
            )not madvise|$shm" ;;
        ta-adaptive-shm) echo "shm|$mode=ADAPTIVE $TOUCH_LOG||/dev/shm, touching ahead adaptively|$shm" ;;
        ta-adaptive-touch-shm) echo "shm|$mode=ADAPTIVE $touch $TOUCH_LOG||/dev/shm, touching ahead adaptively $(
            )by touching|$shm" ;;
        disk) echo "disk|||local disk" ;;
        disk-touch) echo "disk|-Dmmap.mapping.preTouch=TOUCH||local disk, pre-touching by touching, not madvise" ;;
        shm) echo "shm|||/dev/shm as mounted" ;;
        thp-always) echo "always|||tmpfs huge=always" ;;
        hugetlbfs) echo "hugetlbfs|||hugetlbfs" ;;
        sync-1ms) echo "disk||--sync on --sync-interval 1ms|local disk, syncing every 1 ms" ;;
        sync-10ms) echo "disk||--sync on --sync-interval 10ms|local disk, syncing every 10 ms" ;;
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
        TRACE_DIR=""
        if traced "$item"; then
            mkdir -p "$dir/safepoints"
            java_opts+=" -Xlog:safepoint:file=$dir/safepoints/%p.log:uptime"
            kernel_trace_start "$dir"
        fi
        local remounted=""
        if [[ "$item" == *-lazytime-* ]]; then
            remounted="$(remount_lazytime "$target" "$dir")" || {
                if [[ -n "$TRACE_DIR" ]]; then kernel_trace_stop "$TRACE_DIR"; fi
                kill "$sampler" 2>/dev/null || true
                if [[ -n "$pidstat" ]]; then kill "$pidstat" 2>/dev/null || true; fi
                return 1
            }
        fi
        vmstat_counters > "$dir/vmstat-before.txt"
        RUNS="$RUNS" QUEUE_DIR="$target" JAVA_OPTS="$java_opts" PERF_OPTS="$(pin_opts) $perf_opts" \
            SELECTED="$selected" "$PERF/perf-baseline.sh" run "$dir/results" > "$dir/console.log" 2>&1 || status=$?
        if [[ -n "$TRACE_DIR" ]]; then kernel_trace_stop "$TRACE_DIR"; fi
        if [[ -n "$remounted" ]]; then sudo -n mount -o remount,nolazytime "$remounted" || status=1; fi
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
# counts per thread, as the counts vanish with the thread, and the command line of each into <dir>/<pid>.cmdline
fault_sampler() {
    local dir=$1 pid
    mkdir -p "$dir"
    while true; do
        for pid in $(pgrep -f mmap-perf.jar || true); do
            local file="$dir/$pid"
            [[ -e "$file.cmdline" ]] || tr '\0' ' ' < /proc/"$pid"/cmdline > "$file.cmdline" 2>/dev/null || true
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
        if [[ -f "$file" && "$file" != *.tmp && "$file" != *.cmdline ]]; then cat "$file"; fi
    done | awk '{ minflt[$4] += $2; majflt[$4] += $3 }
        END { for (name in minflt) print minflt[name], majflt[name], name }' | sort -k1,1nr || true
}

#--- tracing stalls ---

# remounts the file system of a directory with lazytime, so that timestamp updates are not journaled, and prints its
# mount point to remount it with nolazytime afterwards, or prints nothing if it has lazytime already; fails with the
# reason in <dir>/console.log
remount_lazytime() {
    local target=$1 dir=$2 mount options
    mount="$(findmnt -n -o TARGET -T "$target")"
    options="$(findmnt -n -o OPTIONS -T "$target")"
    if [[ ",$options," == *,lazytime,* ]]; then return; fi
    sudo -n mount -o remount,lazytime "$mount" 2> "$dir/console.log" ||
        { echo "remounting $mount with lazytime failed" >> "$dir/console.log"; return 1; }
    echo "$mount: $(findmnt -n -o OPTIONS -T "$target")" > "$dir/mount.txt"
    echo "$mount"
}

# the threads whose stalls the runs named *-trace trace, by their names in the kernel
TRACE_THREADS="sender-0 receiver-0"

traced() { [[ "$1" == *-trace ]]; }

# writes a value to a tracefs file as root
trace_set() { echo "$2" | sudo -n tee "$1" > /dev/null; }

# the condition that a sched_switch field names one of the traced threads
trace_condition() {
    local field=$1 thread condition=""
    for thread in $TRACE_THREADS; do condition+="${condition:+ || }$field == \"$thread\""; done
    echo "$condition"
}

# the stack trace trigger of a traced thread going to sleep, interruptibly or not
trace_trigger() { echo "stacktrace if ($(trace_condition prev_comm)) && prev_state & 3"; }

# traces the switches of the traced threads with the kernel stack where they sleep, and the dirty throttling pauses,
# in a tracefs instance of its own, which TRACE_DIR names, filtered by PYTHON_STALLS into <dir>/stalls.txt as they
# come; without sudo or tracefs, TRACE_DIR stays empty and stalls.txt tells why
kernel_trace_start() {
    local dir=$1 tracing instance
    if ! sudo -n true 2>/dev/null; then
        echo "kernel tracing skipped: sudo needs a password" > "$dir/stalls.txt"
        return
    fi
    tracing="$(sudo -n sh -c 'for d in /sys/kernel/tracing /sys/kernel/debug/tracing; do
        if [ -d "$d/instances" ]; then echo "$d"; exit; fi; done')"
    if [[ -z "$tracing" ]]; then
        echo "kernel tracing skipped: no tracefs" > "$dir/stalls.txt"
        return
    fi
    instance="$tracing/instances/mmap-perf"
    sudo -n rmdir "$instance" 2>/dev/null || true
    local events="$instance/events"
    if ! { sudo -n mkdir "$instance" &&
           trace_set "$instance/buffer_size_kb" 16384 &&
           trace_set "$events/sched/sched_switch/filter" \
               "$(trace_condition prev_comm) || $(trace_condition next_comm)" &&
           trace_set "$events/sched/sched_switch/enable" 1 &&
           trace_set "$events/writeback/balance_dirty_pages/enable" 1; } 2> "$dir/trace-error.txt"; then
        echo "kernel tracing skipped: $(head -1 "$dir/trace-error.txt")" > "$dir/stalls.txt"
        kernel_trace_stop "$instance"
        return
    fi
    : > "$dir/stalls.txt"
    if ! trace_set "$events/sched/sched_switch/trigger" "$(trace_trigger)" 2> "$dir/trace-error.txt"; then
        echo "kernel stacks skipped: $(head -1 "$dir/trace-error.txt")" > "$dir/stalls.txt"
    fi
    rm -f "$dir/trace-error.txt"
    # shellcheck disable=SC2086 #the thread names are split into words on purpose
    sudo -n cat "$instance/trace_pipe" | python3 -I -c "$PYTHON_STALLS" $TRACE_THREADS >> "$dir/stalls.txt" &
    TRACE_READER=$!
    TRACE_DIR="$instance"
}

# stops tracing, lets the filter write its totals and removes the instance
kernel_trace_stop() {
    local instance=$1 events="$1/events"
    trace_set "$events/sched/sched_switch/enable" 0 2>/dev/null || true
    trace_set "$events/writeback/balance_dirty_pages/enable" 0 2>/dev/null || true
    trace_set "$events/sched/sched_switch/trigger" "!$(trace_trigger)" 2>/dev/null || true
    sudo -n pkill -f "cat $instance/trace_pipe" 2>/dev/null || true
    if [[ -n "${TRACE_READER:-}" ]]; then wait "$TRACE_READER" 2>/dev/null || true; fi
    TRACE_READER=""
    sudo -n rmdir "$instance" 2>/dev/null || true
}

# reads the trace and writes the stalls of 1 ms or more of the threads named as arguments, as they end:
#   offcpu <thread> <tid> <start s> <ms> <state> <kernel frames where it slept, comma separated>
#   throttle <thread> <tid> <time s> <pause ms>
# and at the end, per thread throttled: throttles <thread> <events> <pause ms in all>
PYTHON_STALLS='
import re, sys
threads = set(sys.argv[1:])
line = re.compile(r"^\s*(.*?)-(\d+)\s+\[\d+\](?:\s+\S{4,5})?\s+([\d.]+):\s+([^:]+?)(?::\s?(.*))?$")
internal = ("__schedule", "schedule", "io_schedule", "preempt_schedule", "trace", "__trace", "do_trace",
            "event_trigger", "stack_trace", "ftrace", "perf_", "__bpf")
off, stacks, throttles = {}, {}, {}
stack = None

def frames(lines):
    names = [l.split("+")[0] for l in lines]
    return ",".join([n for n in names if not n.startswith(internal)][:12]) or "-"

for raw in sys.stdin:
    if raw.startswith(" => "):
        if stack is not None:
            stack.append(raw[4:].strip())
        continue
    match = line.match(raw)
    if not match:
        continue
    stack = None
    task, tid, ts, event, rest = match.group(1).replace(" ", "_"), int(match.group(2)), float(match.group(3)), \
        match.group(4).strip(), match.group(5) or ""
    if event == "<stack trace>":
        stack = stacks[tid] = []
    elif event == "sched_switch":
        fields = dict(re.findall(r"(\w+)=(\S+)", rest))
        prev, following = int(fields["prev_pid"]), int(fields["next_pid"])
        if fields["prev_comm"] in threads:
            off[prev] = (ts, fields["prev_state"], fields["prev_comm"])
            stacks.pop(prev, None)
        if following in off:
            start, state, name = off.pop(following)
            ms = (ts - start) * 1000
            if ms >= 1:
                print("offcpu", name, following, f"{start:.6f}", f"{ms:.3f}", state,
                      frames(stacks.pop(following, [])), flush=True)
    elif event == "balance_dirty_pages":
        pause = re.search(r"\bpause=(-?\d+)", rest)
        pause = int(pause.group(1)) if pause else 0
        count, total = throttles.get(task, (0, 0))
        throttles[task] = (count + 1, total + max(pause, 0))
        if pause >= 1:
            print("throttle", task, tid, f"{ts:.6f}", pause, flush=True)
for task, (count, total) in sorted(throttles.items()):
    print("throttles", task, count, total)
'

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
    echo "dirty:     ratio $(cat /proc/sys/vm/dirty_ratio 2>/dev/null || echo n/a), background ratio" \
         "$(cat /proc/sys/vm/dirty_background_ratio 2>/dev/null || echo n/a), expire" \
         "$(cat /proc/sys/vm/dirty_expire_centisecs 2>/dev/null || echo n/a) cs, writeback every" \
         "$(cat /proc/sys/vm/dirty_writeback_centisecs 2>/dev/null || echo n/a) cs"
    local location
    for location in disk shm always hugetlbfs; do
        local dir
        dir="$(dir_of "$location")"
        if [[ -d "$dir" ]]; then
            printf '%-10s %s: %s, %s\n' "$location:" "$dir" "$(fs_type "$dir")" \
                "$(findmnt -n -o FS-OPTIONS -T "$dir" 2>/dev/null || true)"
        fi
    done
    echo "disk queue: $(disk_queue "$(dir_of disk)")"
}

# the block device of a directory with its stable writes flag, as writes to pages under writeback then wait, and
# its readahead, which sizes the page cache folios of mapped files
disk_queue() {
    local source name sys
    source="$(findmnt -n -o SOURCE -T "$1" 2>/dev/null || true)"
    name="$(basename "$(readlink -f "$source" 2>/dev/null || echo "$source")")"
    sys="/sys/class/block/$name"
    if [[ -e "$sys/partition" ]]; then sys="$(readlink -f "$sys/..")"; fi
    if [[ -r "$sys/queue/stable_writes" ]]; then
        echo "$name: stable_writes $(cat "$sys/queue/stable_writes"), read_ahead_kb" \
             "$(cat "$sys/queue/read_ahead_kb" 2>/dev/null || echo n/a)"
    else
        echo "${name:-unknown}: no queue settings found"
    fi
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
    "ta-region|ta-adaptive|Touch-ahead: whole regions (before) and adaptively (after), on disk"
    "ta-region|ta-region-touch|Touch-ahead whole regions: madvise (before) and touching (after), on disk"
    "ta-region-touch|ta-adaptive|Touch-ahead: whole regions by touching (before) and adaptively (after), on disk"
    "ta-adaptive|ta-adaptive-touch|Touch-ahead adaptively: madvise (before) and touching (after), on disk"
    "ta-off|ta-adaptive|Touch-ahead: nothing (before) and adaptively (after), on disk"
    "ta-region-sync|ta-adaptive-sync|Touch-ahead syncing every 1 ms: whole regions (before) and adaptively $(
        )(after), on disk"
    "ta-max-256k|ta-adaptive|Touch-ahead adaptively: max distance 256 KB (before) and 1 MB (after), on disk"
    "ta-max-512k|ta-adaptive|Touch-ahead adaptively: max distance 512 KB (before) and 1 MB (after), on disk"
    "ta-adaptive|ta-lead-2ms|Touch-ahead adaptively: lead time 1 ms (before) and 2 ms (after), on disk"
    "ta-sync-max-256k|ta-adaptive-sync|Touch-ahead adaptively syncing every 1 ms: max distance 256 KB (before) and $(
        )1 MB (after), on disk"
    "ta-adaptive|ta-adaptive-spin|Touch-ahead adaptively: mapping runtime backing off (before) and busy spinning $(
        )(after), on disk"
    "ta-adaptive|ta-adaptive-pin|Touch-ahead adaptively: unpinned (before) and pinned (after), on disk"
    "ta-adaptive-sync|ta-sync-spin|Touch-ahead adaptively syncing every 1 ms: mapping runtime backing off $(
        )(before) and busy spinning (after), on disk"
    "ta-adaptive-sync|ta-sync-pin|Touch-ahead adaptively syncing every 1 ms: unpinned (before) and pinned $(
        )(after), on disk"
    "ta-adaptive|ta-adaptive-sync|Touch-ahead adaptively: without (before) and with syncing every 1 ms (after), $(
        )on disk"
    "ta-sync-rounds-1|ta-adaptive-sync|Syncing every 1 ms: the windows still being written in every round $(
        )(before) and every 4th (after), on disk"
    "ta-sync-rounds-2|ta-adaptive-sync|Syncing every 1 ms: the windows still being written in every 2nd round $(
        )(before) and every 4th (after), on disk"
    "ta-adaptive-sync|ta-sync-rounds-8|Syncing every 1 ms: the windows still being written in every 4th round $(
        )(before) and every 8th (after), on disk"
    "ta-sync-window-128k|ta-adaptive-sync|Syncing every 1 ms: windows of 128 KB (before) and 2 MB (after) $(
        )deferred, on disk"
    "ta-sync-window-512k|ta-adaptive-sync|Syncing every 1 ms: windows of 512 KB (before) and 2 MB (after) $(
        )deferred, on disk"
    "ta-sync-rounds-8|ta-sync-rounds-16|Syncing every 1 ms: the windows still being written in every 8th round $(
        )(before) and every 16th (after), on disk"
    "ta-sync-512k-rounds-8|ta-sync-rounds-8|Syncing every 1 ms, the windows still being written in every 8th $(
        )round: windows of 512 KB (before) and 2 MB (after), on disk"
    "ta-sync-512k-rounds-8|ta-sync-512k-rounds-16|Syncing every 1 ms, windows of 512 KB: the windows still being $(
        )written in every 8th round (before) and every 16th (after), on disk"
    "ta-sync-512k-rounds-16|ta-sync-512k-rounds-32|Syncing every 1 ms, windows of 512 KB: the windows still $(
        )being written in every 16th round (before) and every 32nd (after), on disk"
    "ta-sync-512k-rounds-32|ta-sync-512k-rounds-64|Syncing every 1 ms, windows of 512 KB: the windows still $(
        )being written in every 32nd round (before) and every 64th (after), on disk"
    "ta-adaptive-trace|ta-sync-trace|Touch-ahead adaptively, traced: without (before) and with syncing every $(
        )1 ms (after), on disk"
    "ta-sync-trace|ta-sync-write-trace|Syncing every 1 ms, traced: files zero-filled by fallocate (before) and $(
        )by writing (after), on disk"
    "ta-sync-trace|ta-sync-lazytime-trace|Syncing every 1 ms, traced: the disk as mounted (before) and remounted $(
        )with lazytime (after)"
    "ta-region-shm|ta-adaptive-shm|Touch-ahead: whole regions (before) and adaptively (after), on /dev/shm"
    "ta-adaptive-shm|ta-adaptive-touch-shm|Touch-ahead adaptively: madvise (before) and touching (after), $(
        )on /dev/shm"
    "ta-region-shm|ta-region-touch-shm|Touch-ahead whole regions: madvise (before) and touching (after), $(
        )on /dev/shm"
    "shm|thp-always|Small and huge pages: /dev/shm (before) and tmpfs huge=always (after)"
    "shm|hugetlbfs|Small and huge pages: /dev/shm (before) and hugetlbfs (after)"
    "disk|disk-touch|Pre-touch: madvise (before) and touching (after), on disk"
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
        grep -h -l "touchAhead=ADAPTIVE(" "$out/$item"/results/*-run*.txt > /dev/null 2>&1 || continue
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
            grep -o 'Closed AsyncRunAheadRegionMapper.*' "$file" | grep 'touchAhead=ADAPTIVE(' | awk -v s="$scenario" '{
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

# the stalls of the traced runs per scenario and thread, the longest with where they slept, and the safepoints
stall_table() {
    local out=$1 items=$2 item traced_items=""
    for item in $items; do
        if traced "$item" && [[ -e "$out/$item/.done" ]]; then traced_items+=" $item"; fi
    done
    [[ -n "$traced_items" ]] || return 0
    printf '\n## Stalls\n\n'
    printf 'The times the traced threads were off the CPU for 1 ms or more (state R preempted, S sleeping, D waiting'
    printf ' in the kernel), the dirty throttling pauses of all threads, and the JVM safepoints, per scenario.\n\n'
    # shellcheck disable=SC2086 #the runs are split into words on purpose
    python3 -I -c "$PYTHON_STALL_TABLE" "$out" $traced_items || true
}

PYTHON_STALL_TABLE='
import glob, os, re, sys
out, items = sys.argv[1], sys.argv[2:]
order = ["latency", "throughput", "senders-2", "length-1000", "length-10000", "length-10000-30k"]

def scenario(command):
    if "--length 10000" in command:
        return "length-10000-30k" if "--rate 30k" in command else "length-10000"
    if "--length 1000" in command:
        return "length-1000"
    if "--senders 2" in command:
        return "senders-2"
    return "throughput" if "--rate 0" in command else "latency"

for item in items:
    run = os.path.join(out, item)
    scenarios, of_thread = {}, {}
    for file in glob.glob(os.path.join(run, "faults", "*.cmdline")):
        pid = os.path.basename(file)[:-len(".cmdline")]
        scenarios[pid] = scenario(open(file).read())
        threads = os.path.join(run, "faults", pid)
        if os.path.exists(threads):
            for thread in open(threads):
                of_thread[thread.split()[0]] = scenarios[pid]
    print(f"### {item}\n\n```")
    stalls, longest, throttled, totals, notes = {}, [], {}, [], []
    path = os.path.join(run, "stalls.txt")
    for entry in open(path) if os.path.exists(path) else []:
        word = entry.split()
        if not word:
            continue
        if word[0] == "offcpu":
            key = (of_thread.get(word[2], "?"), word[1])
            ms, state = float(word[4]), word[5]
            count, over10, top, top_state = stalls.get(key, (0, 0, 0.0, "-"))
            stalls[key] = (count + 1, over10 + (ms >= 10), max(top, ms), state if ms > top else top_state)
            longest.append((ms, key[0], key[1], state, word[6]))
        elif word[0] == "throttle":
            key = (of_thread.get(word[2], "?"), word[1])
            count, top = throttled.get(key, (0, 0))
            throttled[key] = (count + 1, max(top, int(word[4])))
        elif word[0] == "throttles":
            totals.append(f"{word[1]}: {word[2]} events, {word[3]} ms paused")
        else:
            notes.append(entry.strip())
    for note in notes:
        print(note)
    rank = lambda key: (order.index(key[0]) if key[0] in order else len(order), key[1])
    print("{:18} {:16} {:>7} {:>8} {:>9} {:>6}".format("scenario", "thread", "stalls", ">=10 ms", "max ms", "state"))
    for key in sorted(stalls, key=rank):
        count, over10, top, state = stalls[key]
        print(f"{key[0]:18} {key[1]:16} {count:>7} {over10:>8} {top:>9.1f} {state:>6}")
    print("\nlongest, with the kernel frames where the thread slept:")
    for ms, name, thread, state, frames in sorted(longest, reverse=True)[:10]:
        print(f"  {ms:9.1f} ms {name:18} {thread:12} {state:3} {frames}")
    print("\ndirty throttling pauses of 1 ms or more:" + ("" if throttled else " none"))
    for key in sorted(throttled, key=rank):
        count, top = throttled[key]
        print(f"  {key[0]:18} {key[1]:16} {count:>6} pauses, max {top} ms")
    for total in totals:
        print("  in all, " + total)
    print("\nsafepoints: count, of 1 ms or more, longest in all (operation), longest to reach:")
    points = {}
    for file in glob.glob(os.path.join(run, "safepoints", "*.log")):
        name = scenarios.get(re.sub(r"\D", "", os.path.basename(file)), "?")
        for entry in open(file):
            match = re.search(r"Safepoint \"([^\"]+)\".*Reaching safepoint: (\d+) ns.*Total: (\d+) ns", entry)
            if match:
                count, over1, top, operation, reach = points.get(name, (0, 0, 0, "-", 0))
                total, reaching = int(match.group(3)), int(match.group(2))
                points[name] = (count + 1, over1 + (total >= 1000000), max(top, total),
                                match.group(1) if total > top else operation, max(reach, reaching))
    for name in sorted(points, key=lambda n: order.index(n) if n in order else len(order)):
        count, over1, top, operation, reach = points[name]
        print(f"  {name:18} {count:>7} {over1:>6} {top / 1e6:>9.1f} ms ({operation}) {reach / 1e6:>8.1f} ms")
    print("```\n")
'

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
        stall_table "$out" "$items"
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
