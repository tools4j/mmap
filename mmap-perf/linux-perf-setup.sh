#!/usr/bin/env bash
#
# Prepares the file systems for linux-perf.sh through etc/linux-checks/huge-pages.sh, with the sizes its runs need:
# huge pages for hugetlbfs, and tmpfs mounts with huge=always, huge=advise and huge=within_size; teardown undoes it.
# Needs root; without it, linux-perf.sh skips the runs needing these file systems.
#
set -euo pipefail

HUGE_PAGES_SH="$(cd "$(dirname "$0")/.." && pwd)/etc/linux-checks/huge-pages.sh"
PAGES=${PAGES:-2048}
TMPFS_SIZE=${TMPFS_SIZE:-6g}

usage() {
    cat <<EOF
Usage:
  sudo $0 setup
      reserves $PAGES huge pages and mounts under /mnt/mmap-*, owned by the user calling sudo: hugetlbfs, and tmpfs
      of $TMPFS_SIZE with huge=always, huge=advise and huge=within_size (resizing them if mounted already), plus xfs
      on a loop device if mkfs.xfs is installed
  sudo $0 teardown
      unmounts them and releases the huge pages
  $0 -h | --help
      prints this help

Environment (defaults in brackets):
  PAGES [2048]        huge pages to reserve, 4 GB of 2 MB pages; the hugetlbfs run needs about 1600
  TMPFS_SIZE [6g]     size limit of the tmpfs mounts, taken only as the files of a run fill them; a run needs 5 GB

The machine needs memory for the huge pages plus about 6 GB, for the tmpfs runs and the JVMs.
EOF
}

setup() {
    [[ "$(uname -s)" == Linux ]] || { echo "Linux only" >&2; exit 1; }
    [[ "$(id -u)" -eq 0 ]] || { echo "Needs root, run it with sudo" >&2; exit 1; }
    local page_kb total_kb
    page_kb="$(awk '/^Hugepagesize:/ { print $2 }' /proc/meminfo)"
    total_kb="$(awk '/^MemTotal:/ { print $2 }' /proc/meminfo)"
    if [[ "$page_kb" != 2048 ]]; then
        echo "Warning: the default huge page size is $page_kb kB, the hugetlbfs run needs 2 MB pages and is skipped"
    fi
    if [[ $((PAGES * page_kb + 6 * 1024 * 1024)) -gt "$total_kb" ]]; then
        echo "Not enough memory for $PAGES huge pages of $page_kb kB plus 6 GB: $((total_kb / 1024)) MB in total;" \
             "set PAGES lower, or 0 to skip the hugetlbfs run" >&2
        exit 1
    fi
    bash "$HUGE_PAGES_SH" setup "$PAGES" "$TMPFS_SIZE"
}

case "${1:-}" in
    setup) setup ;;
    teardown) bash "$HUGE_PAGES_SH" teardown ;;
    -h | --help) usage ;;
    *) usage >&2; exit 1 ;;
esac
