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
ALL_TOPICS=("${DEFAULT_TOPICS[@]}" touch-ahead touch-back windows jmh-matrix chronicle)
GB_KB=$((1024 * 1024))

DISK_DIR="${DISK_DIR:-$ROOT/build/linux-perf-queues}"
SHM_DIR="${SHM_DIR:-/dev/shm}"
THP_ALWAYS_DIR="${THP_ALWAYS_DIR:-/mnt/mmap-thp-always}"
HUGETLBFS_DIR="${HUGETLBFS_DIR:-/mnt/mmap-huge}"
BEFORE_REF="${BEFORE_REF:-760d3868}"
PIN_SET="${PIN+set}"
PIN="${PIN-2-}"
SETUP_HINT="run sudo mmap-perf/linux-perf-setup.sh setup"
#logs the async region mappers' statistics when closed, with the touch-ahead distances
TOUCH_LOG="-Dorg.slf4j.simpleLogger.log.org.tools4j.mmap.mapping.unsafe.AsyncRegionMapper=debug"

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
  hugepages      perf-baseline.sh runs on disk without background syncing (pre-touch through madvise and by
                 touching), /dev/shm, tmpfs with
                 huge=always and hugetlbfs (5 runs of 8 min), with the CPU per thread from pidstat if installed
                 (package sysstat), the huge page, page fault and compaction counters of /proc/vmstat and the
                 shmem folios per size per run, and the page faults per thread of the perf JVMs
  sync-cost      perf-baseline.sh runs on disk syncing at 1 ms (the default) and 10 ms intervals, and with
                 checksums on and off without sync, compared with the run on disk of hugepages, which runs too if
                 not done (4 runs of 8 min)
  sync-latency   bin/mmap-perf-sync, the latency of durable messages (15 min), SyncLatencyPerf (3 min), and
                 SyncedPageTouchPerf, writes and reads after syncs with 0 to 8 pages touched (2 min)
  zerofill       FileExtensionBenchmark on disk and on /dev/shm (2 x 3 min)
  checksums      LongChecksumBenchmark and RangeChecksumBenchmark (6 min)
  touch-ahead    perf-baseline.sh runs of latency, throughput, length-1000 and length-10000 at 30k msg/s on disk
                 touching ahead adaptively (the default there) and whole regions, each through madvise and by
                 touching (as without madvise), and nothing, without background syncing, adaptively and whole
                 regions also syncing every 1 ms, and of length-10000 at 100k msg/s instead on /dev/shm touching
                 whole regions (the default there) through madvise and by touching, and adaptively, with the
                 distances chosen (10 runs of 8 min)
  touch-back     IteratorTouchAheadBenchmark on disk and on /dev/shm: an entry iterator reading forward and
                 backward, 10M entries of 100 bytes and 3M of 1000 bytes, touching ahead OFF, ADAPTIVE and REGION,
                 with the reading thread's page faults per 1000 entries (2 x 10 min)
  windows        perf-baseline.sh runs of latency, throughput, senders-2, length-1000 and length-10000 (at 30k msg/s
                 on disk) on disk without background syncing, /dev/shm and hugetlbfs, comparing the windows of
                 regions mapped with the next one and mirror windows at file ends with those of BEFORE_REF (a
                 region plus a 64 KB tail, on hugetlbfs a 2 MB one), with 2 GB and 8 MB payload files, the latter
                 also with mirror mapping OFF, without overlap and with sync mapping; the variants of a location
                 run round by round (3 runs of 64 min)
  jmh-matrix     jmh-matrix.sh run --with all, all buffer benchmarks of all implementations (about 3 h)
  chronicle      mmap and Chronicle Queue alternately at mmap-perf's defaults, mmap without background syncing,
                 RUNS times each (5 min)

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
  BEFORE_REF      the commit the windows topic compares with, built in a git worktree under build [760d3868]
  WINDOWS_VARIANTS  the variants of the windows topic to run, e.g. "before after reach-64k reach-2r" [all but
                  the reach ones]
  WINDOWS_SCENARIOS the perf-baseline.sh scenarios of the windows topic, e.g. "length-1000 length-10000" [see the
                  topic]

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
            touch-back) echo touch-back-disk touch-back-shm ;;
            windows) echo windows-disk windows-shm windows-hugetlbfs ;;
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
    local sync="--sync on --sync-interval 1ms" nosync="--sync-interval 0"
    case "$1" in
        ta-adaptive) echo "disk|$TOUCH_LOG|$nosync|local disk, touching ahead adaptively, the default|$disk" ;;
        ta-region) echo "disk|$mode=REGION $TOUCH_LOG|$nosync|local disk, touching whole regions|$disk" ;;
        ta-region-touch) echo "disk|$mode=REGION $touch $TOUCH_LOG|$nosync|local disk, touching whole regions $(
            )by touching, not madvise|$disk" ;;
        ta-adaptive-touch) echo "disk|$touch $TOUCH_LOG|$nosync|local disk, touching ahead adaptively by $(
            )touching, not madvise|$disk" ;;
        ta-off) echo "disk|$mode=OFF $TOUCH_LOG|$nosync|local disk, touching nothing|$disk" ;;
        ta-adaptive-sync) echo "disk|$TOUCH_LOG|$sync|local disk, touching ahead adaptively, syncing every 1 ms|$(
            )$disk" ;;
        ta-region-sync) echo "disk|$mode=REGION $TOUCH_LOG|$sync|local disk, touching whole regions and again $(
            )after syncs, syncing every 1 ms|$disk" ;;
        ta-region-shm) echo "shm|$TOUCH_LOG||/dev/shm, touching whole regions, the default|$shm" ;;
        ta-region-touch-shm) echo "shm|$touch $TOUCH_LOG||/dev/shm, touching whole regions by touching, $(
            )not madvise|$shm" ;;
        ta-adaptive-shm) echo "shm|$mode=ADAPTIVE $TOUCH_LOG||/dev/shm, touching ahead adaptively|$shm" ;;
        disk) echo "disk||$nosync|local disk" ;;
        disk-touch) echo "disk|$touch|$nosync|local disk, pre-touching by touching, not madvise" ;;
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
        touch-back-disk) echo "disk|IteratorTouchAheadBenchmark on disk, forward and backward|10" ;;
        touch-back-shm) echo "shm|IteratorTouchAheadBenchmark on /dev/shm, forward and backward|10" ;;
        windows-disk) echo "disk|windows against $BEFORE_REF's, on disk|64" ;;
        windows-shm) echo "shm|windows against $BEFORE_REF's, on /dev/shm|64" ;;
        windows-hugetlbfs) echo "hugetlbfs|windows against $BEFORE_REF's, on hugetlbfs|64" ;;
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
        touch-back-disk | touch-back-shm)
            jmh "$dir" "IteratorTouchAheadBenchmark -jvmArgsPrepend -Djava.io.tmpdir=$target" ;;
        long-checksum) jmh "$dir" LongChecksumBenchmark ;;
        range-checksum) jmh "$dir" RangeChecksumBenchmark ;;
        jmh-matrix)
            FORKS="${QUICK:+1}" "$PERF/jmh-matrix.sh" run --with all -o "$dir/results" > "$dir/console.log" 2>&1 ;;
        chronicle) chronicle "$dir" "$target" ;;
        windows-*) windows "$dir" "$target" "$location" ;;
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

jmh() {
    local dir=$1
    shift
    ./gradlew -q :mmap-perf:jmh -Pjmh="$* $(jmh_forks)" > "$dir/console.log" 2>&1
}

# mmap and Chronicle alternately, named like perf-baseline.sh's results so that its table summarises them; mmap
# without background syncing, as Chronicle Queue doesn't sync either
chronicle() {
    local dir=$1 target=$2 run queue position options
    mkdir -p "$dir/results"
    for ((run = 1; run <= RUNS; run++)); do
        position=0
        for queue in mmap chronicle; do
            position=$((position + 1))
            if [[ "$run" -gt 1 || "$position" -gt 1 ]]; then sleep 10; fi
            options="$(pin_opts)"
            if [[ "$queue" == mmap ]]; then options+=" --sync-interval 0"; fi
            # shellcheck disable=SC2086 #the options are split into words on purpose
            "$(java_cmd)" -jar "$PERF/build/install/mmap-perf/lib/mmap-perf.jar" --queue "$queue" --dir "$target" \
                $options > "$dir/results/$position-$queue-run$run.txt" 2>&1 || return 1
        done
    done
    "$PERF/perf-baseline.sh" table "$dir/results" > "$dir/table.txt"
}

# the variants of the windows topic: name|build (before or after)|JAVA_OPTS|mmap-perf options
WINDOW_FILES="-Dmmap.queue.minPayloadFileSize=8388608 -Dmmap.queue.maxPayloadFileSize=8388608"
WINDOW_VARIANTS=(
    "before|before||"
    "after|after||"
    "small-before|before|$WINDOW_FILES|"
    "small-after|after|$WINDOW_FILES|"
    "small-mirror-off|after|$WINDOW_FILES -Dmmap.mapping.mirrorMapping=OFF|"
    "small-no-overlap|after|$WINDOW_FILES -Dmmap.queue.payloadOverlapSize=0|"
    "small-sync-before|before|$WINDOW_FILES|--strategy SyncMappingStrategyWithAsyncUnmapping"
    "small-sync-after|after|$WINDOW_FILES|--strategy SyncMappingStrategyWithAsyncUnmapping"
    "reach-64k|after|-Dmmap.experiment.touchReach=65536|"
    "reach-2r|after|-Dmmap.experiment.touchReach=2097152|"
)
#EXPERIMENT: the reach variants touch past the region end, into the overlap; run only if named in WINDOWS_VARIANTS
WINDOWS_DEFAULT_VARIANTS="before after small-before small-after small-mirror-off small-no-overlap small-sync-before \
small-sync-after"
window_selected() { [[ " ${WINDOWS_VARIANTS:-$WINDOWS_DEFAULT_VARIANTS} " == *" $1 "* ]]; }

# the comparisons of the windows variants: before|after|title
WINDOW_COMPARISONS=(
    "before|after|$BEFORE_REF (before) and now (after), 2 GB payload files"
    "small-before|small-after|$BEFORE_REF (before) and now (after), 8 MB payload files"
    "small-sync-before|small-sync-after|$BEFORE_REF (before) and now (after), 8 MB payload files, sync mapping"
    "small-mirror-off|small-after|Mirror mapping OFF (before) and AUTO (after), 8 MB payload files"
    "small-no-overlap|small-after|No overlap (before) and overlap (after), 8 MB payload files"
    "after|small-after|2 GB (before) and 8 MB (after) payload files, now"
    "after|reach-64k|Touching up to the region end (before) and 64 KB past it (after)"
    "after|reach-2r|Touching up to the region end (before) and the whole window (after)"
    "before|reach-64k|$BEFORE_REF (before) and now touching 64 KB past the region end (after)"
)

# the jar of BEFORE_REF, built once in a git worktree
before_jar() {
    local tree="$ROOT/build/linux-perf-before/$BEFORE_REF"
    local jar="$tree/mmap-perf/build/install/mmap-perf/lib/mmap-perf.jar"
    if [[ ! -e "$jar" ]]; then
        git rev-parse --verify -q "$BEFORE_REF^{commit}" > /dev/null ||
            { echo "No commit $BEFORE_REF: git fetch it, or set BEFORE_REF" >&2; return 1; }
        [[ -d "$tree" ]] || git worktree add -q --detach "$tree" "$BEFORE_REF" >&2 || return 1
        (cd "$tree" && JAVA_OPTS="" ./gradlew -q :mmap-perf:installDist) >&2 || return 1
    fi
    echo "$jar"
}

# the windows variants of a location in turn, RUNS rounds, each round of a variant in its own results directory
windows() {
    local dir=$1 target=$2 location=$3 before after round
    before="$(before_jar 2> "$dir/build-before.log")" ||
        { echo "Building $BEFORE_REF failed, see $dir/build-before.log" >&2; return 1; }
    after="$PERF/build/install/mmap-perf/lib/mmap-perf.jar"
    local scenarios="latency throughput senders-2 length-1000 length-10000" perf_opts="$(pin_opts)"
    if [[ "$location" == disk ]]; then
        scenarios="latency throughput senders-2 length-1000 length-10000-30k"
        perf_opts+=" --sync-interval 0"
    fi
    scenarios="${WINDOWS_SCENARIOS:-$scenarios}"
    for ((round = 1; round <= RUNS; round++)); do
        local variant
        for variant in "${WINDOW_VARIANTS[@]}"; do
            local name jar sampler status=0
            name="$(field "$variant" 1)"
            window_selected "$name" || continue
            jar="$before"
            if [[ "$(field "$variant" 2)" == after ]]; then jar="$after"; fi
            mkdir -p "$dir/$name"
            fault_sampler "$dir/$name/faults" &
            sampler=$!
            echo "$(date +%T) round $round: $name" >> "$dir/console.log"
            RUNS=1 JAR="$jar" QUEUE_DIR="$target" JAVA_OPTS="$(field "$variant" 3)" \
                PERF_OPTS="$perf_opts $(field "$variant" 4)" SELECTED="$scenarios" \
                "$PERF/perf-baseline.sh" run "$dir/$name/round-$round" >> "$dir/console.log" 2>&1 || status=$?
            kill "$sampler" 2>/dev/null || true
            wait "$sampler" 2>/dev/null || true
            [[ "$status" == 0 ]] || return "$status"
        done
    done
    local variant
    for variant in "${WINDOW_VARIANTS[@]}"; do
        window_selected "$(field "$variant" 1)" || continue
        thread_fault_totals "$dir/$(field "$variant" 1)/faults" > "$dir/$(field "$variant" 1)/faults.txt"
    done
}

# the comparisons of the windows variants of a location, and the page faults of the threads faulting most
windows_summary() {
    local dir=$1 comparison variant
    for comparison in "${WINDOW_COMPARISONS[@]}"; do
        [[ -d "$dir/$(field "$comparison" 1)" && -d "$dir/$(field "$comparison" 2)" ]] || continue
        printf '\n### %s\n\n```\n' "$(field "$comparison" 3)"
        "$PERF/perf-baseline.sh" compare "$dir/$(field "$comparison" 1)"/round-* -- \
            "$dir/$(field "$comparison" 2)"/round-* || true
        echo '```'
    done
    printf '\n### Page faults per thread\n\nMinor and major page faults over all rounds, the 4 threads with the most'
    printf ' minor faults per variant.\n\n```\n'
    printf '%-18s %-16s %10s %8s\n' variant thread minflt majflt
    for variant in "${WINDOW_VARIANTS[@]}"; do
        local name
        name="$(field "$variant" 1)"
        [[ -s "$dir/$name/faults.txt" ]] || continue
        head -4 "$dir/$name/faults.txt" | awk -v variant="$name" \
            '{ printf "%-18s %-16s %10s %8s\n", (NR == 1 ? variant : ""), $3, $1, $2 }'
    done
    echo '```'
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
    summary "$out" "$items" || echo "The summary failed, the results are in the archive anyway" >&2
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
    "ta-adaptive|ta-adaptive-sync|Touch-ahead adaptively: without (before) and with syncing every 1 ms (after), $(
        )on disk"
    "ta-region-shm|ta-adaptive-shm|Touch-ahead: whole regions (before) and adaptively (after), on /dev/shm"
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

# the touch-ahead distances of the async region mappers closed, per run, scenario and mapping: max of maxUsed,
# mean avgUsed
distance_table() {
    local out=$1 items=$2 item header=0
    for item in $items; do
        compgen -G "$out/$item/results/*-run*.txt" > /dev/null || continue
        grep -h -l "touchAhead=ADAPTIVE(" "$out/$item"/results/*-run*.txt > /dev/null 2>&1 || continue
        if [[ "$header" == 0 ]]; then
            printf '\n## Touch-ahead distances\n\n'
            printf 'Distances in KB the async region mappers touched ahead at, over all runs: the largest used, and'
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
            grep -o 'Closed AsyncRegionMapper.*' "$file" | grep 'touchAhead=ADAPTIVE(' | awk -v s="$scenario" '{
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
                touch-back-*)
                    printf '\n## %s\n\n```\n' "$(description_of "$item")"
                    sed -n '/^Benchmark /,$p' "$out/$item/console.log"
                    grep '^faults per 1000 entries' "$out/$item/console.log" || true
                    echo '```' ;;
                jmh-matrix) printf '\n## JMH matrix\n\nSee jmh-matrix/console.log and jmh-matrix/results.\n' ;;
                chronicle) printf '\n## mmap and Chronicle Queue\n\n```\n'; cat "$out/$item/table.txt"; echo '```' ;;
                windows-*) printf '\n## Windows: %s\n' "$(description_of "$item")"; windows_summary "$out/$item" ;;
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
